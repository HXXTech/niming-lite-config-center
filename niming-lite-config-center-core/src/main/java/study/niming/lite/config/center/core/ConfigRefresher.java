package study.niming.lite.config.center.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 配置刷新器。
 * <p>
 * 负责在配置变更时（Keyspace 监听或定时同步触发）热更新 Bean 字段值。
 * <p>
 * <b>索引驱动</b>：依赖 {@link BeanConfigIndex} 在启动时预建的 configKey → 字段/回调 映射表，
 * 运行时直接查表定位目标字段，O(1) 复杂度，彻底消除每次变更时对全量 Bean 的反射扫描。
 * <p>
 * <b>回调顺序保证</b>：{@link study.niming.lite.config.center.annotation.OnConfigChanged}
 * 回调在所有字段刷新任务全部完成后才触发，确保回调执行时字段已是最新值。
 * <p>
 * <b>刷新失败重试策略</b>：最多重试 {@value #MAX_RETRY} 次，采用指数退避（1s/2s/4s），
 * 重试逻辑在独立的后台线程池中异步执行，不阻塞 Keyspace 监听线程。
 *
 * @author sanyecao
 */
public class ConfigRefresher {

    private static final Logger log = LoggerFactory.getLogger(ConfigRefresher.class);

    private static final int MAX_RETRY = 3;
    /** 初始重试间隔（ms），后续按指数退避：1s → 2s → 4s */
    private static final long INITIAL_RETRY_INTERVAL_MS = 1000L;

    private final ConfigContextImpl configContext;
    private final ConfigInjector configInjector;
    private final ConfigCenterProperties properties;
    private final BeanConfigIndex beanConfigIndex;
    private final StaticConfigIndex staticConfigIndex;
    private final ObjectMapper objectMapper;

    /**
     * Keyspace 触发的字段刷新与重试线程池（守护线程，不阻塞 JVM 退出）。
     * 专用于 {@link #refreshByKey} 触发的字段刷新与失败重试，与全量同步线程池完全隔离。
     * 线程数固定为 2：Keyspace 变更通常是少量字段的局部刷新，不需要大并发。
     */
    private final ScheduledExecutorService retryScheduler;

    /**
     * 全量同步线程池（守护线程，不阻塞 JVM 退出）。
     * 专用于 {@link #refreshAll} 的全量字段并发刷新，与 Keyspace 重试线程池完全隔离。
     * 线程数默认为 4，可通过 {@code niming.lite.config.center.sync-threads} 调整。
     * <p>
     * 使用有界队列（{@code ArrayBlockingQueue}）：当全量字段数远超过线程处理能力时，
     * 队列满后新任务会被 {@code CallerRunsPolicy} 在调用方线程执行，
     * 实现自然背压，避免 OOM。
     */
    private final java.util.concurrent.ThreadPoolExecutor syncExecutor;

    /** 全量同步线程池有界队列容量 */
    private static final int SYNC_QUEUE_CAPACITY = 500;

    public ConfigRefresher(ConfigContextImpl configContext,
                           ConfigInjector configInjector,
                           ConfigCenterProperties properties,
                           BeanConfigIndex beanConfigIndex,
                           StaticConfigIndex staticConfigIndex,
                           ObjectMapper objectMapper) {
        this.configContext = configContext;
        this.configInjector = configInjector;
        this.properties = properties;
        this.beanConfigIndex = beanConfigIndex;
        this.staticConfigIndex = staticConfigIndex;
        this.objectMapper = objectMapper;

        // 线程命名计数器：使用 AtomicInteger 保证多线程场景下线程名唯一，
        // 提取为具名局部变量以提升可读性。
        java.util.concurrent.atomic.AtomicInteger retryThreadIdx =
                new java.util.concurrent.atomic.AtomicInteger(0);
        this.retryScheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "config-center-retry-" + retryThreadIdx.incrementAndGet());
            t.setDaemon(true);
            return t;
        });

        java.util.concurrent.atomic.AtomicInteger syncThreadIdx =
                new java.util.concurrent.atomic.AtomicInteger(0);
        int syncThreads = properties.getSyncThreads();
        this.syncExecutor = new java.util.concurrent.ThreadPoolExecutor(
                syncThreads, syncThreads,
                0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(SYNC_QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, "config-center-sync-" + syncThreadIdx.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                // 队列满时在调用方线程执行，实现背压，避免 OOM
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    /**
     * 刷新指定 Key 对应的所有 Bean 字段（Keyspace {@code set} 事件触发）。
     * <p>
     * 直接查询 {@link BeanConfigIndex} 定位目标字段，无需遍历全量 Bean。
     * 所有字段刷新任务完成后，再触发该 key 对应的 {@link study.niming.lite.config.center.annotation.OnConfigChanged} 回调。
     * <p>
     * 内部调用 {@code getFromRedisOnly} 直接读 Redis，不走本地缓存降级链。
     * 若 Redis 中 key 不存在（极罕见的竞态），返回 {@code null}，字段保持当前内存值不变。
     *
     * @param configKey 变更的配置 Key（不含 namespace 前缀）
     */
    public void refreshByKey(String configKey) {
        log.debug("收到配置变更通知，key={}", configKey);
        // 清除该 key 的内存缓存（含负缓存哨兵），确保后续 configContext.get() 能读到最新值
        configContext.invalidateCache(configKey);
        List<BeanConfigIndex.FieldBinding> beanBindings = beanConfigIndex.getFieldBindings(configKey);
        List<BeanConfigIndex.FieldBinding> staticBindings = staticConfigIndex.getBindings(configKey);

        // 合并实例字段和 static 字段的绑定
        List<BeanConfigIndex.FieldBinding> allBindings = new java.util.ArrayList<>(beanBindings);
        allBindings.addAll(staticBindings);

        if (allBindings.isEmpty()) {
            log.debug("key={} 无绑定字段，跳过刷新", configKey);
            return;
        }

        // 提交所有字段刷新任务，收集 Future
        CompletableFuture<?>[] futures = allBindings.stream()
                .map(binding -> submitWithRetry(binding, AuditLogger.Source.KEYSPACE_NOTIFY, 1))
                .toArray(CompletableFuture[]::new);

        // 仅当所有字段刷新成功时才触发回调，避免在部分字段失败时执行 @OnConfigChanged
        List<BeanConfigIndex.MethodBinding> callbacks = beanConfigIndex.getCallbackBindings(configKey);
        if (!callbacks.isEmpty()) {
            CompletableFuture.allOf(futures)
                    .thenRunAsync(() -> invokeCallbacks(callbacks, configKey), retryScheduler)
                    .exceptionally(ex -> {
                        log.warn("key={} 存在字段刷新失败，跳过 @OnConfigChanged 回调: {}",
                                configKey, rootCauseMessage(ex));
                        return null;
                    });
        }
    }

    /**
     * 全量刷新所有 Bean 的所有配置字段（定时同步触发），异步执行。
     * <p>
     * 所有字段刷新任务并发提交到 {@link #syncExecutor}，立即返回聚合 Future，
     * 不阻塞调用方（定时调度线程）。调用方可通过返回的 Future 感知整批任务的完成时机。
     * <p>
     * 刷新时每个字段走 {@code getFromRedisOnly} 直接读 Redis，天然绕过内存缓存，
     * 无需提前清空缓存。内存缓存由 {@code loadRaw → putToCache} 在正常读取路径上自然维护：
     * Redis 可用时命中缓存直接返回，Redis 不可用时降级读本地 YAML（为重新部署场景兜底）。
     * <p>
     * 同时顺带清理索引中已被 GC 回收的 prototype Bean 死条目，
     * 防止 prototype 场景下索引集合无限膨胀。
     *
     * @return 代表本次全量刷新的聚合 Future，所有字段任务完成（含重试）后 complete
     */
    public CompletableFuture<Void> refreshAll() {
        log.debug("执行全量配置同步");
        // 清空全部内存缓存（含负缓存哨兵），确保全量同步时所有 key 都从 Redis 重新加载
        configContext.invalidateAllCache();
        // 顺带清理死条目：prototype Bean 被 GC 回收后，其对应的索引条目会永久残留，
        // 借助每次全量同步的时机清理，避免索引集合随 prototype Bean 的创建销毁无限膨胀。
        int purged = beanConfigIndex.purgeDeadEntries();
        // static 索引无需清理
        if (purged > 0) {
            log.debug("全量同步清理已回收 Bean 的索引死条目: {} 条", purged);
        }

        // 合并实例字段和 static 字段的绑定
        List<BeanConfigIndex.FieldBinding> beanBindings = beanConfigIndex.getAllFieldBindings();
        List<BeanConfigIndex.FieldBinding> staticBindings = staticConfigIndex.getAllBindings();
        List<BeanConfigIndex.FieldBinding> allBindings = new java.util.ArrayList<>(beanBindings);
        allBindings.addAll(staticBindings);

        if (allBindings.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // 全量字段并发提交到专用 syncExecutor，与 Keyspace 重试线程池完全隔离。
        // 队列满时 CallerRunsPolicy 在调用方线程执行，实现自然背压，避免 OOM。
        CompletableFuture<?>[] futures = allBindings.stream()
                .map(binding -> submitToSync(binding, AuditLogger.Source.SCHEDULED_SYNC))
                .toArray(CompletableFuture[]::new);

        return CompletableFuture.allOf(futures);
    }

    /**
     * 关闭所有后台线程池（Spring 容器销毁时调用）。
     */
    public void shutdown() {
        retryScheduler.shutdownNow();
        syncExecutor.shutdownNow();
    }

    // ── 内部实现 ──────────────────────────────────────────────────────────────

    /**
     * 将单个字段刷新任务提交到全量同步线程池（{@link #syncExecutor}）。
     * <p>
     * 失败时将重试任务转交给 {@link #retryScheduler}，
     * 保证重试不占用 syncExecutor 的线程，不阻塞后续全量同步批次。
     */
    private CompletableFuture<Void> submitToSync(BeanConfigIndex.FieldBinding binding,
                                                  AuditLogger.Source source) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        syncExecutor.submit(() -> {
            Object bean = binding.getBean();
            // static 字段 getBean() 返回 null，但不应跳过刷新
            if (bean == null && !binding.isStatic()) {
                log.debug("跳过已回收 Bean 的字段刷新: key={}", binding.configKey);
                future.complete(null);
                return;
            }
            String oldValue = readOldValue(bean, binding.field, binding.isEncrypted, binding.configKey);
            try {
                configInjector.refreshField(bean, binding.field, binding.configKey,
                        binding.isEncrypted, oldValue, properties.getNamespace(), source);
                future.complete(null);
            } catch (Exception e) {
                // 首次失败，转交 retryScheduler 做指数退避重试，不占用 syncExecutor 线程
                log.warn("全量同步刷新失败，转交重试调度器，key={}, 原因: {}", binding.configKey, e.getMessage());
                retryScheduler.schedule(
                        () -> submitWithRetry(binding, source, 2)
                                .whenComplete((v, ex) -> {
                                    if (ex != null) {
                                        future.completeExceptionally(ex);
                                    } else {
                                        future.complete(null);
                                    }
                                }),
                        INITIAL_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
            }
        });
        return future;
    }

    /**
     * 异步提交单个字段刷新任务到 {@link #retryScheduler}，失败时按指数退避重新调度。
     * <p>
     * 专用于 Keyspace 触发的刷新及失败重试，与全量同步线程池完全隔离。
     *
     * @param attempt 当前尝试次数（从 1 开始）
     * @return 代表本次任务的 {@link CompletableFuture}，供调用方等待完成
     */
    private CompletableFuture<Void> submitWithRetry(BeanConfigIndex.FieldBinding binding,
                                                     AuditLogger.Source source, int attempt) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        retryScheduler.submit(() -> {
            Object bean = binding.getBean();
            // static 字段 getBean() 返回 null，但不应跳过刷新
            if (bean == null && !binding.isStatic()) {
                // Bean 已被 GC 回收（prototype 场景），跳过刷新
                log.debug("跳过已回收 Bean 的字段刷新: key={}", binding.configKey);
                future.complete(null);
                return;
            }
            String oldValue = readOldValue(bean, binding.field, binding.isEncrypted, binding.configKey);
            try {
                configInjector.refreshField(bean, binding.field, binding.configKey,
                        binding.isEncrypted, oldValue, properties.getNamespace(), source);
                future.complete(null);
            } catch (Exception e) {
                if (attempt < MAX_RETRY) {
                    long delayMs = INITIAL_RETRY_INTERVAL_MS * (1L << (attempt - 1));
                    log.warn("刷新配置失败，将在 {}ms 后进行第 {}/{} 次重试，key={}, 原因: {}",
                            delayMs, attempt + 1, MAX_RETRY, binding.configKey, e.getMessage());
                    retryScheduler.schedule(
                            () -> submitWithRetry(binding, source, attempt + 1)
                                    .whenComplete((v, ex) -> {
                                        if (ex != null) {
                                            future.completeExceptionally(ex);
                                        } else {
                                            future.complete(null);
                                        }
                                    }),
                            delayMs, TimeUnit.MILLISECONDS);
                } else {
                    log.error("刷新配置失败，已达最大重试次数 {}，保留旧值，key={}",
                            MAX_RETRY, binding.configKey, e);
                    AuditLogger.logFailure(properties.getNamespace(), binding.configKey, source,
                            "重试 " + MAX_RETRY + " 次后仍失败: " + e.getMessage());
                    future.completeExceptionally(new ConfigRefreshException(
                            "刷新配置失败，已达最大重试次数: key=" + binding.configKey, e));
                }
            }
        });
        return future;
    }

    /**
     * 触发所有匹配的 {@link study.niming.lite.config.center.annotation.OnConfigChanged} 回调。
     * <p>
     * 此方法在所有字段刷新完成后调用，保证回调时字段已是最新值。
     */
    private void invokeCallbacks(List<BeanConfigIndex.MethodBinding> callbacks, String configKey) {
        for (BeanConfigIndex.MethodBinding binding : callbacks) {
            Object bean = binding.getBean();
            if (bean == null) {
                // Bean 已被 GC 回收（prototype 场景），跳过回调
                log.debug("跳过已回收 Bean 的回调: method={}, triggerKey={}",
                        binding.method.getName(), configKey);
                continue;
            }
            try {
                // method.setAccessible 已在索引构建时预先调用，此处无需重复
                binding.method.invoke(bean);
                log.info("@OnConfigChanged 回调成功: bean={}, method={}, triggerKey={}",
                        bean.getClass().getSimpleName(), binding.method.getName(), configKey);
            } catch (Exception e) {
                log.error("@OnConfigChanged 回调失败: bean={}, method={}, triggerKey={}",
                        bean.getClass().getSimpleName(), binding.method.getName(), configKey, e);
            }
        }
    }

    /**
     * 读取字段当前值（用于与新值比较，判断是否真正发生变化）。
     * <p>
     * 普通配置：将字段当前值序列化为 JSON 字符串，与 Redis 中存储的格式保持一致，
     *           支持 String/基础类型直接转字符串，复合对象（POJO、List、Map 等）用 Jackson 序列化。
     * <p>
     * 加密配置：通过 {@code configContext.get()}（而非 {@code getSecure()}）读取 Redis 中存储的
     *           <b>密文原文</b>，与 {@code refreshField} 中的 {@code compareNew}（同样是密文）
     *           保持同一维度，才能正确判断密文是否发生变化。
     *           若此处误用 {@code getSecure()} 返回明文，则明文与密文永远不等，
     *           导致加密配置每次刷新都被误判为"值已变化"，变化检测完全失效。
     * <p>
     * static 字段：{@code bean} 为 {@code null}，使用 {@code field.get(null)}（Java 反射规范）；
     *              实例字段：使用 {@code field.get(bean)}。
     */
    private String readOldValue(Object bean, Field field, boolean isSecure, String configKey) {
        if (isSecure) {
            // 取密文，与 refreshField 中 compareNew = rawValue（密文）保持同一维度
            try { return configContext.get(configKey, null); }
            catch (Exception ignored) { return null; }
        }
        try {
            // field.setAccessible 已在索引构建时预先调用。
            // static 字段 bean 为 null，field.get(null) 是 Java 反射规范的正确用法；
            // 实例字段 bean 为 Bean 实例，field.get(bean) 读取实例字段值。
            Object oldObj = field.get(bean);
            if (oldObj == null) {
                return null;
            }
            // 基础类型 / String 直接转字符串，与 Redis 存储格式一致
            if (oldObj instanceof String
                    || oldObj instanceof Number
                    || oldObj instanceof Boolean) {
                return String.valueOf(oldObj);
            }
            // 复合对象（POJO、List、Map 等）序列化为 JSON，与 Redis 中存储的 JSON 字符串对比
            return objectMapper.writeValueAsString(oldObj);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String rootCauseMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() != null ? current.getMessage() : current.getClass().getSimpleName();
    }

    static class ConfigRefreshException extends RuntimeException {
        ConfigRefreshException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
