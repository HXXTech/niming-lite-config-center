package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import study.niming.lite.config.center.api.ConfigContext;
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
 */
public class ConfigRefresher {

    private static final Logger log = LoggerFactory.getLogger(ConfigRefresher.class);

    private static final int MAX_RETRY = 3;
    /** 初始重试间隔（ms），后续按指数退避：1s → 2s → 4s */
    private static final long INITIAL_RETRY_INTERVAL_MS = 1000L;

    private final ConfigContext configContext;
    private final ConfigInjector configInjector;
    private final ConfigCenterProperties properties;
    private final BeanConfigIndex beanConfigIndex;

    /**
     * 异步重试线程池（守护线程，不阻塞 JVM 退出）。
     * 与 Keyspace 监听线程池完全隔离，避免重试阻塞新事件处理。
     */
    private final ScheduledExecutorService retryScheduler;

    public ConfigRefresher(ConfigContext configContext,
                           ConfigInjector configInjector,
                           ConfigCenterProperties properties,
                           BeanConfigIndex beanConfigIndex) {
        this.configContext = configContext;
        this.configInjector = configInjector;
        this.properties = properties;
        this.beanConfigIndex = beanConfigIndex;

        this.retryScheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "config-center-retry");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 刷新指定 Key 对应的所有 Bean 字段（Keyspace 监听触发）。
     * <p>
     * 直接查询 {@link BeanConfigIndex} 定位目标字段，无需遍历全量 Bean。
     * 所有字段刷新任务完成后，再触发该 key 对应的 {@link study.niming.lite.config.center.annotation.OnConfigChanged} 回调。
     *
     * @param configKey 变更的配置 Key（不含 namespace 前缀）
     */
    public void refreshByKey(String configKey) {
        log.debug("收到配置变更通知，key={}", configKey);
        // 先失效缓存，确保后续读取能穿透到配置源（包括感知删除操作）
        if (configContext instanceof ConfigContextImpl) {
            ((ConfigContextImpl) configContext).invalidateCache(configKey);
        }

        List<BeanConfigIndex.FieldBinding> fieldBindings = beanConfigIndex.getFieldBindings(configKey);
        if (fieldBindings.isEmpty()) {
            log.debug("key={} 无绑定字段，跳过刷新", configKey);
            return;
        }

        // 提交所有字段刷新任务，收集 Future
        CompletableFuture<?>[] futures = fieldBindings.stream()
                .map(binding -> submitWithRetry(binding, AuditLogger.Source.KEYSPACE_NOTIFY, 1))
                .toArray(CompletableFuture[]::new);

        // 所有字段刷新完成后，再触发回调——保证回调时字段已是最新值
        List<BeanConfigIndex.MethodBinding> callbacks = beanConfigIndex.getCallbackBindings(configKey);
        if (!callbacks.isEmpty()) {
            CompletableFuture.allOf(futures).thenRunAsync(
                    () -> invokeCallbacks(callbacks, configKey),
                    retryScheduler
            );
        }
    }

    /**
     * 全量刷新所有 Bean 的所有配置字段（定时同步触发）。
     * <p>
     * 执行前先清空全量内存缓存，确保每次定时同步都真正从 Redis 拉取最新值。
     */
    public void refreshAll() {
        log.debug("执行全量配置同步，先清空内存缓存");
        if (configContext instanceof ConfigContextImpl) {
            ((ConfigContextImpl) configContext).invalidateAllCache();
        }

        List<BeanConfigIndex.FieldBinding> allBindings = beanConfigIndex.getAllFieldBindings();
        for (BeanConfigIndex.FieldBinding binding : allBindings) {
            refreshWithRetrySync(binding, AuditLogger.Source.SCHEDULED_SYNC);
        }
    }

    /**
     * 关闭异步重试线程池（Spring 容器销毁时调用）。
     */
    public void shutdown() {
        retryScheduler.shutdownNow();
    }

    // ── 内部实现 ──────────────────────────────────────────────────────────────

    /**
     * 异步提交单个字段刷新任务，失败时按指数退避重新调度。
     *
     * @param attempt 当前尝试次数（从 1 开始）
     * @return 代表本次任务的 {@link CompletableFuture}，供调用方等待完成
     */
    private CompletableFuture<Void> submitWithRetry(BeanConfigIndex.FieldBinding binding,
                                                     AuditLogger.Source source, int attempt) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        retryScheduler.submit(() -> {
            String oldValue = readOldValue(binding.bean, binding.field, binding.isEncrypted);
            try {
                configInjector.refreshField(binding.bean, binding.field, binding.configKey,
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
                                        if (ex != null) future.completeExceptionally(ex);
                                        else future.complete(null);
                                    }),
                            delayMs, TimeUnit.MILLISECONDS);
                } else {
                    log.error("刷新配置失败，已达最大重试次数 {}，保留旧值，key={}",
                            MAX_RETRY, binding.configKey, e);
                    AuditLogger.logFailure(properties.getNamespace(), binding.configKey, source,
                            "重试 " + MAX_RETRY + " 次后仍失败: " + e.getMessage());
                    // 即使最终失败也 complete，不阻塞回调触发
                    future.complete(null);
                }
            }
        });
        return future;
    }

    /**
     * 同步刷新（用于定时全量同步），失败时仍走异步重试。
     */
    private void refreshWithRetrySync(BeanConfigIndex.FieldBinding binding, AuditLogger.Source source) {
        String oldValue = readOldValue(binding.bean, binding.field, binding.isEncrypted);
        try {
            configInjector.refreshField(binding.bean, binding.field, binding.configKey,
                    binding.isEncrypted, oldValue, properties.getNamespace(), source);
        } catch (Exception e) {
            log.warn("全量同步刷新失败，提交异步重试，key={}, 原因: {}", binding.configKey, e.getMessage());
            retryScheduler.schedule(
                    () -> submitWithRetry(binding, source, 2),
                    INITIAL_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 触发所有匹配的 {@link study.niming.lite.config.center.annotation.OnConfigChanged} 回调。
     * <p>
     * 此方法在所有字段刷新完成后调用，保证回调时字段已是最新值。
     */
    private void invokeCallbacks(List<BeanConfigIndex.MethodBinding> callbacks, String configKey) {
        for (BeanConfigIndex.MethodBinding binding : callbacks) {
            try {
                // method.setAccessible 已在索引构建时预先调用，此处无需重复
                binding.method.invoke(binding.bean);
                log.info("@OnConfigChanged 回调成功: bean={}, method={}, triggerKey={}",
                        binding.bean.getClass().getSimpleName(), binding.method.getName(), configKey);
            } catch (Exception e) {
                log.error("@OnConfigChanged 回调失败: bean={}, method={}, triggerKey={}",
                        binding.bean.getClass().getSimpleName(), binding.method.getName(), configKey, e);
            }
        }
    }

    /**
     * 读取字段当前值（用于审计日志记录旧值）。
     * 加密配置不读取旧值，避免解密开销。
     */
    private String readOldValue(Object bean, Field field, boolean isSecure) {
        if (isSecure) {
            return null;
        }
        try {
            // field.setAccessible 已在索引构建时预先调用
            Object oldObj = field.get(bean);
            return oldObj != null ? String.valueOf(oldObj) : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
