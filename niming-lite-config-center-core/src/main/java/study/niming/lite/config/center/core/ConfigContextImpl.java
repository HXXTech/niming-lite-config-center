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
 * 从 Redis 成功读取后自动同步到本地缓存。
 * <p>
 * <b>Value 格式</b>：Redis 中存储的 Value 为 {@link ConfigMeta} 序列化后的 JSON 字符串。
 * 读取时通过 {@link ConfigMeta#parse(String)} 反序列化，对上层调用方透明地返回 {@code ConfigMeta.value} 字段。
 * <p>
 * Redis 熔断策略：单次异常后标记不可用，后台探活线程每 {@value #PROBE_INTERVAL_SECONDS} 秒
 * 发起一次 PING 探测，成功后自动恢复，避免瞬时抖动导致永久降级。
 * <p>
 * 读缓存策略：Redis 成功读取后写入内存缓存，后续读取优先命中缓存，
 * 仅在 Keyspace 通知或定时同步触发时才主动刷新缓存，降低 Redis 读压力。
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
     * 内存读缓存：存储解析后的配置值（明文或密文字符串），作为一级缓存减少 Redis 请求。
     * 断网时同时作为兜底缓存保证可用性。
     */
    private final ConcurrentHashMap<String, String> memoryCache = new ConcurrentHashMap<>();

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
        return value != null ? value : (defaultValue != null && !defaultValue.isEmpty() ? defaultValue : null);
    }

    @Override
    public String getSecure(String key) {
        String rawValue = loadRaw(key);
        if (rawValue == null) return null;
        return secureConfigLoader.decrypt(rawValue, key);
    }

    @Override
    public String getSecure(String key, String defaultValue) {
        String rawValue = loadRaw(key);
        if (rawValue == null) {
            return (defaultValue != null && !defaultValue.isEmpty()) ? defaultValue : null;
        }
        return secureConfigLoader.decrypt(rawValue, key);
    }

    @Override
    public boolean exists(String key) {
        return loadRaw(key) != null;
    }

    /**
     * 按 loadOrder 顺序加载原始配置值（明文或密文）。
     * <p>
     * 优先命中内存读缓存；缓存未命中时才穿透到配置源，
     * 成功后回填缓存。
     */
    private String loadRaw(String key) {
        // 一级缓存：内存读缓存命中则直接返回
        String cached = memoryCache.get(key);
        if (cached != null) {
            return cached;
        }

        // 缓存未命中，按 loadOrder 穿透到配置源
        String[] sources = properties.getLoadOrder().split(",");
        for (String source : sources) {
            String value = loadFromSource(source.trim(), key);
            if (value != null) {
                // 回填内存缓存
                memoryCache.put(key, value);
                return value;
            }
        }
        // 所有配置源均无值，返回 null（断网时 memoryCache 已在上方命中，不会走到此处）
        return null;
    }

    /**
     * 主动刷新指定 key 的缓存（由 ConfigRefresher 在配置变更时调用）。
     * 直接穿透到配置源，忽略内存缓存，并将新值回填。
     *
     * @param key 配置 Key
     * @return 最新值，不存在时返回 null
     */
    public String refreshCache(String key) {
        String[] sources = properties.getLoadOrder().split(",");
        for (String source : sources) {
            String value = loadFromSource(source.trim(), key);
            if (value != null) {
                memoryCache.put(key, value);
                return value;
            }
        }
        // 配置已被删除，移除缓存
        memoryCache.remove(key);
        return null;
    }

    /**
     * 使内存缓存中指定 key 失效，下次读取时重新从配置源加载。
     *
     * @param key 配置 Key
     */
    public void invalidateCache(String key) {
        memoryCache.remove(key);
    }

    /**
     * 清空全部内存缓存（全量同步前调用）。
     */
    public void invalidateAllCache() {
        memoryCache.clear();
    }

    private String loadFromSource(String source, String key) {
        switch (source) {
            case "redis":
                return loadFromRedis(key);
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
     */
    private String loadFromRedis(String key) {
        if (!redisAvailable) return null;
        try {
            String redisKey = properties.buildRedisKey(key);
            String rawJson = redisTemplate.opsForValue().get(redisKey);
            if (rawJson == null) {
                return null;
            }
            ConfigMeta meta = ConfigMeta.parse(rawJson);
            String value = (meta != null) ? meta.getValue() : null;
            if (value != null) {
                // 同步到本地持久化缓存（存储解析后的 value 字符串）
                syncToLocal(key, value);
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
