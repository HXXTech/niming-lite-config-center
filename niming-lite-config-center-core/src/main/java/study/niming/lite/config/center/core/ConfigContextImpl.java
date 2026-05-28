package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.api.ConfigContext;
import study.niming.lite.config.center.api.ConfigPersistent;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;
import study.niming.lite.config.center.common.ConfigMeta;
import study.niming.lite.config.center.security.SecureConfigLoader;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link ConfigContext} 默认实现。
 * <p>
 * 按 loadOrder 顺序从各配置源加载，取到有效值即停止。
 * 从 Redis 成功读取后同时写入内存缓存和本地 YAML 持久化缓存。
 * <p>
 * <b>Value 格式</b>：Redis 中存储的 Value 为 {@link ConfigMeta} 序列化后的 JSON 字符串。
 * 读取时通过 {@link ConfigMeta#parse(String)} 反序列化，对上层调用方透明地返回 {@code ConfigMeta.value} 字段。
 * <p>
 * Redis 熔断策略：单次异常后标记不可用，后台探活线程每 {@value #PROBE_INTERVAL_SECONDS} 秒
 * 发起一次 PING 探测，成功后自动恢复，避免瞬时抖动导致永久降级。
 * <p>
 * 读缓存策略：Redis 成功读取后写入内存缓存，后续读取优先命中缓存，降低 Redis 读压力。
 * Redis 不可用时降级读本地 YAML，为业务系统重新部署场景提供配置兜底。
 * <p>
 * 配置刷新策略：Keyspace {@code set} 通知和定时同步均直接读 Redis（{@code getFromRedisOnly}），
 * 不走内存缓存和本地 YAML 降级链；Redis 不可用时跳过刷新，字段保持当前内存值不变。
 *
 * @author sanyecao
 */
public class ConfigContextImpl implements ConfigContext {

    private static final Logger log = LoggerFactory.getLogger(ConfigContextImpl.class);

    /** Redis 探活间隔（秒） */
    private static final long PROBE_INTERVAL_SECONDS = 30L;

    private final StringRedisTemplate redisTemplate;
    private final List<ConfigPersistent> persistentChain;
    private final SecureConfigLoader secureConfigLoader;
    private final ConfigCenterProperties properties;

    /**
     * 预解析的配置源加载顺序数组，在构造函数中一次性解析 {@code loadOrder} 字符串，
     * 避免高频调用路径 {@link #loadRaw} 每次都执行 {@code split(",")} 产生短命对象。
     */
    private final String[] loadOrderSources;

    /**
     * 内存读缓存：存储解析后的配置值（明文或密文字符串），作为一级缓存减少 Redis 请求。
     * 仅服务于 {@link #loadRaw} 的正常读取路径（{@code configContext.get()} 等），
     * 配置刷新路径（{@code getFromRedisOnly}）直接读 Redis，不经过此缓存。
     * <p>
     * 风险警示：若业务方将动态拼接的 key 传入 {@code configContext.get()}，
     * 缓存条目数会持续增长。当条目数超过 {@value #MEMORY_CACHE_WARN_THRESHOLD} 时
     * 会打印 WARN 日志提醒排查。
     */
    private final ConcurrentHashMap<String, String> memoryCache = new ConcurrentHashMap<>();

    /** memoryCache 条目数达到此阈值时开始拒绝缓存新 key，防止动态 key 导致无界增长 */
    private static final int MEMORY_CACHE_WARN_THRESHOLD = 1000;

    /** 已缓存 key 的精确计数，仅在新 key 成功写入 / 失效删除时更新，用于并发场景下的容量准入控制 */
    private final AtomicLong memoryCacheEntryCount = new AtomicLong(0L);

    /**
     * 负缓存哨兵值：标记"该 key 在所有配置源中均不存在"。
     * <p>
     * {@link ConcurrentHashMap} 不允许存 {@code null} value，因此无法直接区分
     * "key 未缓存"与"key 已查询但不存在"两种情况。
     * 当所有配置源均未找到某 key 时，将此哨兵写入 {@link #memoryCache}，
     * 后续读取命中哨兵时直接返回 {@code null}，避免每次都穿透到 Redis。
     * <p>
     * 哨兵值使用 {@code new String()} 而非字符串字面量，确保引用唯一，
     * 可通过 {@code ==} 而非 {@code .equals()} 安全判断。
     */
    private static final String NULL_SENTINEL = new String("__NULL__");

    /** Redis 是否可用 */
    private volatile boolean redisAvailable = true;

    /**
     * 上次 Redis 不可用时间戳（ms）。
     * 用于探活线程判断是否需要发起探测。
     */
    private final AtomicLong redisUnavailableSince = new AtomicLong(0L);

    /** 后台探活线程池（单线程，守护线程） */
    private final ScheduledExecutorService probeScheduler;

    public ConfigContextImpl(StringRedisTemplate redisTemplate,
                             List<ConfigPersistent> persistentChain,
                             SecureConfigLoader secureConfigLoader,
                             ConfigCenterProperties properties) {
        this.redisTemplate = redisTemplate;
        this.persistentChain = persistentChain;
        this.secureConfigLoader = secureConfigLoader;
        this.properties = properties;
        // 预解析 loadOrder，避免高频路径重复 split
        this.loadOrderSources = properties.getLoadOrder().split(",");

        // 启动后台探活线程
        this.probeScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "config-center-redis-probe");
            t.setDaemon(true);
            return t;
        });
        this.probeScheduler.scheduleWithFixedDelay(
                this::probeRedis, PROBE_INTERVAL_SECONDS, PROBE_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public String get(String key) {
        return loadRaw(key);
    }

    @Override
    public String get(String key, String defaultValue) {
        String value = loadRaw(key);
        // 只用 null 判断"无默认值"，空字符串是合法的业务默认值，不应被丢弃
        return value != null ? value : defaultValue;
    }

    @Override
    public String getSecure(String key) {
        String rawValue = loadRaw(key);
        if (rawValue == null) {
            return null;
        }
        return secureConfigLoader.decrypt(rawValue, key);
    }

    @Override
    public String getSecure(String key, String defaultValue) {
        String rawValue = loadRaw(key);
        if (rawValue == null) {
            // 只用 null 判断"无默认值"，空字符串是合法的业务默认值，不应被丢弃
            return defaultValue;
        }
        return secureConfigLoader.decrypt(rawValue, key);
    }

    @Override
    public boolean exists(String key) {
        return loadRaw(key) != null;
    }

    @Override
    public String getFromRedisOnly(String key) {
        return loadFromRedis(key, true);
    }

    /**
     * 按 loadOrder 顺序加载原始配置值（明文或密文）。
     * <p>
     * 优先命中内存读缓存；缓存未命中时才穿透到配置源，成功后回填缓存。
     * <p>
     * <b>负缓存</b>：若所有配置源均无值，将 {@link #NULL_SENTINEL} 写入缓存，
     * 后续对同一 key 的查询直接命中哨兵并返回 {@code null}，避免每次都穿透到 Redis。
     * 配置刷新时（{@link ConfigRefresher} 调用 {@code invalidateCache}）会主动清除哨兵，
     * 保证新写入的 key 能被正常读取。
     */
    private String loadRaw(String key) {
        // 一级缓存：内存读缓存命中则直接返回
        String cached = memoryCache.get(key);
        if (cached != null) {
            // 命中负缓存哨兵：该 key 已确认不存在，直接返回 null，无需穿透
            if (cached == NULL_SENTINEL) {
                return null;
            }
            return cached;
        }

        // 缓存未命中，按 loadOrder 穿透到配置源
        for (String source : loadOrderSources) {
            String value = loadFromSource(source.trim(), key);
            if (value != null) {
                // 回填内存缓存，回填前检查容量，防止动态 key 导致无界增长
                putToCache(key, value);
                return value;
            }
        }
        // 所有配置源均无值：写入负缓存哨兵，避免下次再穿透
        putToCache(key, NULL_SENTINEL);
        return null;
    }

    /**
     * 使指定 key 的内存缓存失效（包括负缓存哨兵）。
     * <p>
     * 由 {@link ConfigRefresher} 在配置变更时调用，确保下次读取能从 Redis 获取最新值。
     *
     * @param key 配置 key
     */
    public void invalidateCache(String key) {
        String removed = memoryCache.remove(key);
        if (removed != null) {
            memoryCacheEntryCount.decrementAndGet();
        }
    }

    /**
     * 清空全部内存缓存（包括负缓存哨兵）。
     * <p>
     * 由 {@link ConfigRefresher} 在全量同步时调用，确保所有 key 都能从 Redis 重新加载。
     */
    public void invalidateAllCache() {
        memoryCache.clear();
        memoryCacheEntryCount.set(0L);
    }

    /**
     * 向内存缓存写入一条记录，写入前检查容量上限。
     * <p>
     * 已存在的 key 始终允许覆盖；新增 key 通过独立计数器做容量准入控制，
     * 避免并发场景下“先判断 size 再 put”导致阈值被突破。
     */
    private void putToCache(String key, String value) {
        String existing = memoryCache.putIfAbsent(key, value);
        if (existing != null) {
            memoryCache.put(key, value);
            return;
        }

        long newCount = memoryCacheEntryCount.incrementAndGet();
        if (newCount > MEMORY_CACHE_WARN_THRESHOLD) {
            memoryCache.remove(key, value);
            memoryCacheEntryCount.decrementAndGet();
            log.warn("memoryCache 条目数已达上限 {}，拒绝缓存新 key: {}。"
                            + "建议检查是否有动态拼接的配置 key 被传入 configContext.get()",
                    MEMORY_CACHE_WARN_THRESHOLD, key);
            return;
        }
    }

    private String loadFromSource(String source, String key) {
        switch (source) {
            case "redis":
                return loadFromRedis(key, false);
            case "local":
                return loadFromLocal(key);
            case "custom":
                return loadFromCustom(key);
            default:
                log.warn("未知配置源: {}，跳过", source);
                return null;
        }
    }

    /**
     * 从 Redis 加载配置值。
     * <p>
     * Redis 中存储的 Value 为 {@link ConfigMeta} 序列化后的 JSON 字符串，
     * 通过 {@link ConfigMeta#parse(String)} 反序列化，返回 {@code ConfigMeta.value} 字段。
     * <p>
     * 根据调用场景选择不同的本地持久化策略：
     * <ul>
     *   <li>正常读取路径（{@code isRefreshPath=false}）：调用 {@link #syncToLocal}，
     *       触发 {@link ConfigPersistent#save}，将最新值写入本地降级缓存。</li>
     *   <li>配置刷新路径（{@code isRefreshPath=true}）：调用 {@link #syncToLocalOnRefresh}，
     *       只触发 {@link ConfigPersistent#saveOnRefresh}，避免自定义 {@link ConfigPersistent}
     *       实现的重量级写操作被刷新路径意外触发。</li>
     * </ul>
     *
     * @param key           配置 key
     * @param isRefreshPath 是否为配置刷新路径（{@code getFromRedisOnly} 调用时为 true）
     */
    private String loadFromRedis(String key, boolean isRefreshPath) {
        if (!redisAvailable) {
            return null;
        }
        try {
            String redisKey = properties.buildRedisKey(key);
            String rawJson = redisTemplate.opsForValue().get(redisKey);
            if (rawJson == null) {
                return null;
            }
            ConfigMeta meta = ConfigMeta.parse(rawJson);
            String value = (meta != null) ? meta.getValue() : null;
            if (value != null) {
                if (isRefreshPath) {
                    // 刷新路径：只触发 saveOnRefresh，不触发自定义 ConfigPersistent 的 save
                    syncToLocalOnRefresh(key, value);
                } else {
                    // 正常读取路径：触发 save，将最新值写入本地降级缓存
                    syncToLocal(key, value);
                }
            }
            return value;
        } catch (Exception e) {
            markRedisUnavailable(key, e.getMessage());
            return null;
        }
    }

    private String loadFromLocal(String key) {
        for (ConfigPersistent persistent : persistentChain) {
            try {
                String value = persistent.load(properties.getNamespace(), key);
                if (value != null) {
                    return value;
                }
            } catch (Exception e) {
                log.warn("从持久化源 {} 读取配置失败，key={}, 原因: {}",
                        persistent.getClass().getSimpleName(), key, e.getMessage());
            }
        }
        return null;
    }

    /**
     * custom 源：从 persistentChain 中 order &lt; 100 的自定义实现加载。
     * 业务方可通过实现 {@link ConfigPersistent}（order &lt; 100）注入自定义配置源。
     */
    private String loadFromCustom(String key) {
        for (ConfigPersistent persistent : persistentChain) {
            if (persistent.order() >= 100) {
                // order >= 100 为内置实现（如 LocalYamlPersistent），跳过
                continue;
            }
            try {
                String value = persistent.load(properties.getNamespace(), key);
                if (value != null) {
                    log.debug("从 custom 源 {} 读取配置成功，key={}", persistent.getClass().getSimpleName(), key);
                    return value;
                }
            } catch (Exception e) {
                log.warn("从 custom 源 {} 读取配置失败，key={}, 原因: {}",
                        persistent.getClass().getSimpleName(), key, e.getMessage());
            }
        }
        return null;
    }

    /**
     * 正常读取路径回填：将 Redis 读取到的值同步到所有持久化实现（调用 {@link ConfigPersistent#save}）。
     * 用于维护本地降级缓存，保证 Redis 不可用时业务系统仍可读到最近一次的有效值。
     */
    private void syncToLocal(String key, String value) {
        for (ConfigPersistent persistent : persistentChain) {
            try {
                persistent.save(properties.getNamespace(), key, value);
            } catch (Exception e) {
                log.warn("同步配置到本地缓存失败，key={}, 原因: {}", key, e.getMessage());
            }
        }
    }

    /**
     * 刷新路径回填：将 Redis 读取到的最新值同步到持久化实现（调用 {@link ConfigPersistent#saveOnRefresh}）。
     * <p>
     * 与 {@link #syncToLocal} 的区别：只触发 {@code saveOnRefresh}，
     * 自定义 {@link ConfigPersistent} 实现默认不覆写该方法（空实现），
     * 因此不会被刷新路径意外调用，彻底解耦刷新路径与自定义持久化逻辑。
     * 内置的 {@code LocalYamlPersistent} 覆写了 {@code saveOnRefresh}，
     * 保证刷新时本地 YAML 同步更新。
     */
    private void syncToLocalOnRefresh(String key, String value) {
        for (ConfigPersistent persistent : persistentChain) {
            try {
                persistent.saveOnRefresh(properties.getNamespace(), key, value);
            } catch (Exception e) {
                log.warn("刷新路径同步本地缓存失败，key={}, 原因: {}", key, e.getMessage());
            }
        }
    }

    /**
     * 标记 Redis 不可用，记录不可用时间戳，供探活线程使用。
     */
    private void markRedisUnavailable(String key, String reason) {
        if (redisAvailable) {
            redisAvailable = false;
            redisUnavailableSince.set(System.currentTimeMillis());
            log.warn("Redis 不可用，已降级至本地缓存，key={}, 原因: {}。探活线程将每 {}s 尝试恢复",
                    key, reason, PROBE_INTERVAL_SECONDS);
        }
    }

    /**
     * 后台探活：向 Redis 发送 PING，成功则恢复 redisAvailable。
     * 由守护线程定期调用，不影响主流程。
     * <p>
     * 使用 {@code redisTemplate.execute(RedisCallback)} 执行 PING，
     * 确保连接在使用后自动归还连接池，避免直接调用 {@code getConnection()} 造成连接泄漏。
     */
    private void probeRedis() {
        if (redisAvailable) {
            return; // Redis 正常，无需探活
        }
        try {
            redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<String>) connection ->
                    connection.ping());
            redisAvailable = true;
            long downMs = System.currentTimeMillis() - redisUnavailableSince.get();
            log.info("Redis 探活成功，已恢复可用状态，本次不可用时长: {}ms", downMs);
        } catch (Exception e) {
            log.debug("Redis 探活失败，继续保持降级状态，原因: {}", e.getMessage());
        }
    }

    public boolean isRedisAvailable() {
        return redisAvailable;
    }

    /** 强制标记 Redis 状态（供健康检查/测试使用） */
    public void setRedisAvailable(boolean available) {
        this.redisAvailable = available;
        if (available) {
            redisUnavailableSince.set(0L);
        }
    }

    /** 关闭探活线程（Spring 容器销毁时调用） */
    public void shutdown() {
        probeScheduler.shutdownNow();
    }
}
