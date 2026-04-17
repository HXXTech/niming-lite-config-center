package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.EncryptedValue;
import study.niming.lite.config.center.api.ConfigContext;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 启动校验器。
 * <p>
 * 应用启动时全量扫描所有 Bean 字段，对 {@link ConfigValue} 和 {@link EncryptedValue}
 * 标注的字段执行统一校验：
 * <ul>
 *   <li>配置不存在 且 无默认值 → 抛出异常，启动失败</li>
 *   <li>配置存在但类型转换失败 且 有默认值 → 使用默认值，打印 WARN</li>
 *   <li>配置存在但类型转换失败 且 无默认值 → 抛出异常，启动失败</li>
 * </ul>
 */
public class ConfigChecker {

    private static final Logger log = LoggerFactory.getLogger(ConfigChecker.class);

    private final ApplicationContext applicationContext;
    private final ConfigContext configContext;
    private final ConfigInjector configInjector;

    public ConfigChecker(ApplicationContext applicationContext,
                         ConfigContext configContext,
                         ConfigInjector configInjector) {
        this.applicationContext = applicationContext;
        this.configContext = configContext;
        this.configInjector = configInjector;
    }

    /**
     * 执行全量启动校验。
     *
     * @throws ConfigMissingException 存在必填配置缺失时抛出
     */
    public void check() {
        log.info("开始执行配置中心启动校验...");
        List<String> missingKeys = new ArrayList<>();
        List<String> convertFailKeys = new ArrayList<>();

        Map<String, Object> beans = applicationContext.getBeansOfType(Object.class);
        for (Map.Entry<String, Object> entry : beans.entrySet()) {
            Object bean = entry.getValue();
            checkBean(bean, missingKeys, convertFailKeys);
        }

        if (!convertFailKeys.isEmpty()) {
            log.warn("以下配置类型转换失败（已使用默认值）: {}", convertFailKeys);
        }

        if (!missingKeys.isEmpty()) {
            throw new ConfigMissingException(
                    "以下配置项缺失且无默认值，应用启动失败:\n  - "
                            + String.join("\n  - ", missingKeys));
        }

        log.info("配置中心启动校验完成，共检查 {} 个 Bean", beans.size());
    }

    private void checkBean(Object bean, List<String> missingKeys, List<String> convertFailKeys) {
        Class<?> clazz = bean.getClass();
        // 快速过滤：无目标注解的 Bean 直接跳过，避免无效反射扫描
        if (!hasConfigAnnotation(clazz)) {
            return;
        }
        for (Field field : getAllFields(clazz)) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            EncryptedValue ev = field.getAnnotation(EncryptedValue.class);

            if (cv != null) {
                checkField(bean, field, cv.value(), cv.defaultValue(), false,
                        missingKeys, convertFailKeys);
            } else if (ev != null) {
                checkField(bean, field, ev.value(), ev.defaultValue(), true,
                        missingKeys, convertFailKeys);
            }
        }
    }

    private void checkField(Object bean, Field field, String key, String defaultValue,
                            boolean isSecure, List<String> missingKeys,
                            List<String> convertFailKeys) {
        String beanClass = bean.getClass().getSimpleName();
        String fieldName = field.getName();

        // 1. 检查配置是否存在
        String rawValue = isSecure
                ? configContext.getSecure(key)
                : configContext.get(key);

        boolean hasDefault = defaultValue != null && !defaultValue.isEmpty();

        if (rawValue == null) {
            if (hasDefault) {
                log.debug("配置 [{}] 不存在，使用默认值: bean={}, field={}", key, beanClass, fieldName);
                return;
            } else {
                missingKeys.add(key + " (bean=" + beanClass + ", field=" + fieldName + ")");
                return;
            }
        }

        // 2. 检查类型转换是否成功
        try {
            configInjector.convertType(rawValue, field.getType(), key);
        } catch (ConfigInjector.TypeConvertException e) {
            if (hasDefault) {
                // 加密配置不打印实际值，防止明文泄露
                if (isSecure) {
                    log.warn("配置 [{}] 类型转换失败，将使用默认值。bean={}, field={}, 期望类型={}, 实际值=[REDACTED]",
                            key, beanClass, fieldName, field.getType().getSimpleName());
                } else {
                    log.warn("配置 [{}] 类型转换失败，将使用默认值 [{}]。bean={}, field={}, 期望类型={}, 实际值={}",
                            key, defaultValue, beanClass, fieldName,
                            field.getType().getSimpleName(), rawValue);
                }
                convertFailKeys.add(key);
            } else {
                // 加密配置不展示实际值
                String actualValueDesc = isSecure ? "[REDACTED]" : rawValue;
                missingKeys.add(key + " (类型转换失败: 期望=" + field.getType().getSimpleName()
                        + ", 实际=" + actualValueDesc + ", bean=" + beanClass + ", field=" + fieldName + ")");
            }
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

    public static class ConfigMissingException extends RuntimeException {
        public ConfigMissingException(String message) {
            super(message);
        }
    }
}
