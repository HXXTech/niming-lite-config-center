package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.EncryptedValue;
import study.niming.lite.config.center.api.ConfigContext;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 配置刷新器。
 * <p>
 * 负责在配置变更时（Keyspace 监听或定时同步触发）热更新 Bean 字段值。
 * <p>
 * 刷新失败重试策略：最多重试 {@value #MAX_RETRY} 次，采用指数退避（1s/2s/4s），
 * 重试逻辑在独立的后台线程池中异步执行，不阻塞 Keyspace 监听线程，
 * 保证监听线程始终可以处理新的变更事件。
 */
public class ConfigRefresher {

    private static final Logger log = LoggerFactory.getLogger(ConfigRefresher.class);

    private static final int MAX_RETRY = 3;
    /** 初始重试间隔（ms），后续按指数退避：1s → 2s → 4s */
    private static final long INITIAL_RETRY_INTERVAL_MS = 1000L;

    private final ApplicationContext applicationContext;
    private final ConfigContext configContext;
    private final ConfigInjector configInjector;
    private final ConfigCenterProperties properties;

    /**
     * 异步重试线程池（守护线程，不阻塞 JVM 退出）。
     * 与 Keyspace 监听线程池完全隔离，避免重试阻塞新事件处理。
     */
    private final ScheduledExecutorService retryScheduler;

    public ConfigRefresher(ApplicationContext applicationContext,
                           ConfigContext configContext,
                           ConfigInjector configInjector,
                           ConfigCenterProperties properties) {
        this.applicationContext = applicationContext;
        this.configContext = configContext;
        this.configInjector = configInjector;
        this.properties = properties;

        this.retryScheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "config-center-retry");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 刷新指定 Key 对应的所有 Bean 字段（Keyspace 监听触发）。
     * <p>
     * 刷新前先使该 key 的内存缓存失效，确保能感知到配置删除操作；
     * 本方法立即返回，刷新及重试均在后台线程池中异步执行，不阻塞 Keyspace 监听线程。
     *
     * @param configKey 变更的配置 Key（不含 namespace 前缀）
     */
    public void refreshByKey(String configKey) {
        log.debug("收到配置变更通知，key={}", configKey);
        // 先失效缓存，确保后续读取能穿透到配置源（包括感知删除操作）
        if (configContext instanceof ConfigContextImpl) {
            ((ConfigContextImpl) configContext).invalidateCache(configKey);
        }
        Map<String, Object> beans = applicationContext.getBeansOfType(Object.class);
        for (Object bean : beans.values()) {
            submitRefreshByKey(bean, configKey, AuditLogger.Source.KEYSPACE_NOTIFY);
        }
    }

    /**
     * 全量刷新所有 Bean 的所有配置字段（定时同步触发）。
     * <p>
     * 执行前先清空全量内存缓存，确保每次定时同步都真正从 Redis 拉取最新值，
     * 而不是命中缓存读到旧数据，保证兜底同步的有效性。
     */
    public void refreshAll() {
        log.debug("执行全量配置同步，先清空内存缓存");
        // 清空缓存，强制下次读取穿透到 Redis
        if (configContext instanceof ConfigContextImpl) {
            ((ConfigContextImpl) configContext).invalidateAllCache();
        }
        Map<String, Object> beans = applicationContext.getBeansOfType(Object.class);
        for (Object bean : beans.values()) {
            refreshAllBeanFields(bean, AuditLogger.Source.SCHEDULED_SYNC);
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
     * 将指定 Bean 的 key 匹配字段刷新任务提交到异步线程池（第 1 次立即执行）。
     */
    private void submitRefreshByKey(Object bean, String configKey, AuditLogger.Source source) {
        for (Field field : getAllFields(bean.getClass())) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            EncryptedValue ev = field.getAnnotation(EncryptedValue.class);

            if (cv != null && configKey.equals(cv.value())) {
                submitWithRetry(bean, field, cv.value(), false, source, 1);
            } else if (ev != null && configKey.equals(ev.value())) {
                submitWithRetry(bean, field, ev.value(), true, source, 1);
            }
        }
    }

    private void refreshAllBeanFields(Object bean, AuditLogger.Source source) {
        if (!hasConfigAnnotation(bean.getClass())) {
            return;
        }
        for (Field field : getAllFields(bean.getClass())) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            EncryptedValue ev = field.getAnnotation(EncryptedValue.class);

            if (cv != null) {
                refreshWithRetrySync(bean, field, cv.value(), false, source);
            } else if (ev != null) {
                refreshWithRetrySync(bean, field, ev.value(), true, source);
            }
        }
    }

    /**
     * 异步提交刷新任务，失败时按指数退避重新调度，不阻塞调用线程。
     *
     * @param attempt 当前尝试次数（从 1 开始）
     */
    private void submitWithRetry(Object bean, Field field, String key,
                                 boolean isSecure, AuditLogger.Source source, int attempt) {
        retryScheduler.submit(() -> {
            String oldValue = readOldValue(bean, field, isSecure);
            try {
                configInjector.refreshField(bean, field, key, isSecure, oldValue,
                        properties.getNamespace(), source);
            } catch (Exception e) {
                if (attempt < MAX_RETRY) {
                    long delayMs = INITIAL_RETRY_INTERVAL_MS * (1L << (attempt - 1)); // 指数退避
                    log.warn("刷新配置失败，将在 {}ms 后进行第 {}/{} 次重试，key={}, 原因: {}",
                            delayMs, attempt + 1, MAX_RETRY, key, e.getMessage());
                    retryScheduler.schedule(
                            () -> submitWithRetry(bean, field, key, isSecure, source, attempt + 1),
                            delayMs, TimeUnit.MILLISECONDS);
                } else {
                    log.error("刷新配置失败，已达最大重试次数 {}，保留旧值，key={}",
                            MAX_RETRY, key, e);
                    AuditLogger.logFailure(properties.getNamespace(), key, source,
                            "重试 " + MAX_RETRY + " 次后仍失败: " + e.getMessage());
                }
            }
        });
    }

    /**
     * 同步刷新（用于定时全量同步），失败时仍走异步重试。
     */
    private void refreshWithRetrySync(Object bean, Field field, String key,
                                      boolean isSecure, AuditLogger.Source source) {
        String oldValue = readOldValue(bean, field, isSecure);
        try {
            configInjector.refreshField(bean, field, key, isSecure, oldValue,
                    properties.getNamespace(), source);
        } catch (Exception e) {
            log.warn("全量同步刷新失败，提交异步重试，key={}, 原因: {}", key, e.getMessage());
            // 第 2 次重试（第 1 次已在此处同步执行）
            retryScheduler.schedule(
                    () -> submitWithRetry(bean, field, key, isSecure, source, 2),
                    INITIAL_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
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
            field.setAccessible(true);
            Object oldObj = field.get(bean);
            return oldObj != null ? String.valueOf(oldObj) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 快速判断指定类（含父类）是否存在 {@link ConfigValue} 或 {@link EncryptedValue} 注解的字段。
     */
    private boolean hasConfigAnnotation(Class<?> clazz) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            for (Field field : current.getDeclaredFields()) {
                if (field.isAnnotationPresent(ConfigValue.class)
                        || field.isAnnotationPresent(EncryptedValue.class)) {
                    return true;
                }
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private Field[] getAllFields(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            for (Field f : current.getDeclaredFields()) {
                fields.add(f);
            }
            current = current.getSuperclass();
        }
        return fields.toArray(new Field[0]);
    }
}
