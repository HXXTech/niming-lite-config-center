package study.niming.lite.config.center.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.EncryptedValue;
import study.niming.lite.config.center.api.ConfigContext;
import study.niming.lite.config.center.security.SecureConfigLoader;

import java.lang.reflect.Field;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 配置注入器。
 * <p>
 * 统一处理 {@link ConfigValue} 和 {@link EncryptedValue} 的字段注入，
 * 共享同一套类型转换逻辑，仅在读取配置值时区分是否需要解密。
 * <p>
 * 并发安全：刷新操作加类级别写锁，POJO 类型先完成反序列化再原子替换引用。
 */
public class ConfigInjector {

    private static final Logger log = LoggerFactory.getLogger(ConfigInjector.class);

    private final ConfigContext configContext;
    private final SecureConfigLoader secureConfigLoader;
    private final ObjectMapper objectMapper;

    /**
     * 每个 Bean 类型对应一把读写锁，防止并发刷新导致字段值撕裂。
     * <p>
     * 以 {@code Class.getName()} 为 Key 而非 Bean 实例，避免对 Bean 实例的强引用
     * 导致 prototype 作用域 Bean 无法被 GC 回收（内存泄漏）。
     * 对于单例 Bean（绝大多数场景），同类共享一把锁完全满足并发安全要求。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, ReentrantReadWriteLock> lockMap
            = new java.util.concurrent.ConcurrentHashMap<>();

    public ConfigInjector(ConfigContext configContext, SecureConfigLoader secureConfigLoader) {
        this.configContext = configContext;
        this.secureConfigLoader = secureConfigLoader;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * 对指定 Bean 的所有 {@link ConfigValue} / {@link EncryptedValue} 字段执行注入。
     * <p>
     * 入口处先快速判断该 Bean 类（含父类）是否存在目标注解，
     * 无注解则直接跳过，避免对 Spring 内部 Bean 做无效反射扫描。
     *
     * @param bean Spring Bean 实例
     */
    public void inject(Object bean) {
        Class<?> clazz = bean.getClass();
        if (!hasConfigAnnotation(clazz)) {
            return;
        }
        for (Field field : getAllFields(clazz)) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            EncryptedValue ev = field.getAnnotation(EncryptedValue.class);
            if (cv != null) {
                injectField(bean, field, cv.value(), cv.defaultValue(), false);
            } else if (ev != null) {
                injectField(bean, field, ev.value(), ev.defaultValue(), true);
            }
        }
    }

    /**
     * 刷新指定 Bean 的单个字段（动态刷新时调用）。
     *
     * @param bean      Bean 实例
     * @param field     目标字段
     * @param key       配置 Key
     * @param isSecure  是否为加密配置
     * @param oldValue  变更前的值（用于审计日志）
     */
    public void refreshField(Object bean, Field field, String key,
                             boolean isEncrypted, String oldValue,
                             String namespace, AuditLogger.Source source) {
        ReentrantReadWriteLock lock = lockMap.computeIfAbsent(
                bean.getClass().getName(), k -> new ReentrantReadWriteLock());
        lock.writeLock().lock();
        try {
            String defaultValue = getDefaultValue(bean, field, isEncrypted);
            String rawValue = isEncrypted
                    ? configContext.getSecure(key, defaultValue)
                    : configContext.get(key, defaultValue);

            String resolvedValue = isEncrypted
                    ? secureConfigLoader.decrypt(rawValue, key)
                    : rawValue;

            Object converted = convertType(resolvedValue, field.getType(), key);
            setFieldValue(bean, field, converted);

            if (isEncrypted) {
                AuditLogger.logSecure(namespace, key, source, AuditLogger.Result.SUCCESS);
            } else {
                AuditLogger.logPlain(namespace, key, oldValue, resolvedValue, source, AuditLogger.Result.SUCCESS);
            }
        } catch (Exception e) {
            AuditLogger.logFailure(namespace, key, source, e.getMessage());
            log.error("刷新配置字段失败: bean={}, field={}, key={}",
                    bean.getClass().getSimpleName(), field.getName(), key, e);
            throw new ConfigInjectException("刷新配置失败: " + key, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void injectField(Object bean, Field field, String key,
                             String defaultValue, boolean isEncrypted) {
        try {
            String rawValue = isEncrypted
                    ? configContext.getSecure(key, defaultValue)
                    : configContext.get(key, defaultValue);

            if (rawValue == null) {
                // 无值且无默认值，由 ConfigChecker 在启动时统一处理，此处跳过
                return;
            }

            String resolvedValue = isEncrypted
                    ? secureConfigLoader.decrypt(rawValue, key)
                    : rawValue;

            Object converted = convertType(resolvedValue, field.getType(), key);
            setFieldValue(bean, field, converted);
            log.debug("配置注入成功: bean={}, field={}, key={}",
                    bean.getClass().getSimpleName(), field.getName(), key);
        } catch (Exception e) {
            throw new ConfigInjectException(
                    "配置注入失败: bean=" + bean.getClass().getSimpleName()
                            + ", field=" + field.getName() + ", key=" + key, e);
        }
    }

    /**
     * 类型转换：String → 目标类型。
     * <p>
     * 转换失败时抛出 {@link TypeConvertException}，由调用方决定是否使用默认值。
     */
    public Object convertType(String value, Class<?> targetType, String key) {
        if (value == null) return null;
        try {
            if (String.class.equals(targetType)) {
                return value;
            } else if (Integer.class.equals(targetType) || int.class.equals(targetType)) {
                return Integer.parseInt(value.trim());
            } else if (Long.class.equals(targetType) || long.class.equals(targetType)) {
                return Long.parseLong(value.trim());
            } else if (Boolean.class.equals(targetType) || boolean.class.equals(targetType)) {
                return Boolean.parseBoolean(value.trim());
            } else {
                // 尝试 JSON 反序列化为 POJO（原子操作：先完成反序列化，再替换引用）
                return objectMapper.readValue(value, targetType);
            }
        } catch (Exception e) {
            // 不在异常消息中打印实际值，防止加密配置场景下明文泄露到日志
            throw new TypeConvertException(
                    "配置 [" + key + "] 类型转换失败，期望类型: " + targetType.getSimpleName()
                            + "，实际值: [REDACTED]", e);
        }
    }

    private void setFieldValue(Object bean, Field field, Object value) throws IllegalAccessException {
        // setAccessible 是幂等的，直接调用即可，无需先用已废弃的 isAccessible() 判断
        field.setAccessible(true);
        field.set(bean, value);
    }

    private String getDefaultValue(Object bean, Field field, boolean isEncrypted) {
        if (isEncrypted) {
            EncryptedValue ev = field.getAnnotation(EncryptedValue.class);
            return ev != null ? ev.defaultValue() : "";
        } else {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            return cv != null ? cv.defaultValue() : "";
        }
    }

    /**
     * 快速判断指定类（含父类）是否存在 {@link ConfigValue} 或 {@link EncryptedValue} 注解的字段。
     * 用于在全量 Bean 扫描时跳过无关 Bean，避免无效反射开销。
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
        java.util.List<Field> fields = new java.util.ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            fields.addAll(java.util.Arrays.asList(current.getDeclaredFields()));
            current = current.getSuperclass();
        }
        return fields.toArray(new Field[0]);
    }

    public static class ConfigInjectException extends RuntimeException {
        public ConfigInjectException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class TypeConvertException extends RuntimeException {
        public TypeConvertException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
