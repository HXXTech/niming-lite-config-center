package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.api.ConfigContext;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 启动校验器。
 * <p>
 * 应用启动时全量扫描所有 Bean 字段，对 {@link ConfigValue}（含 {@code encrypted = true} 的加密配置）
 * 标注的字段执行统一校验：
 * <ul>
 *   <li>配置不存在 且 无默认值 → 抛出异常，启动失败</li>
 *   <li>配置存在但类型转换失败 且 有默认值 → 使用默认值，打印 WARN</li>
 *   <li>配置存在但类型转换失败 且 无默认值 → 抛出异常，启动失败</li>
 * </ul>
 *
 * @author sanyecao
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

        // static 字段属于类本身，同一字段可能被多个 Bean 实例重复扫描到。
        // 用 Set<Field> 去重，避免重复校验导致 missingKeys 出现重复条目。
        Set<Field> checkedStaticFields = new HashSet<>();

        Map<String, Object> beans = applicationContext.getBeansOfType(Object.class);
        for (Map.Entry<String, Object> entry : beans.entrySet()) {
            Object bean = entry.getValue();
            checkBean(bean, missingKeys, convertFailKeys, checkedStaticFields);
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

    private void checkBean(Object bean, List<String> missingKeys, List<String> convertFailKeys,
                            Set<Field> checkedStaticFields) {
        Class<?> clazz = bean.getClass();
        // 快速过滤：无目标注解的 Bean 直接跳过，避免无效反射扫描
        if (!hasConfigAnnotation(clazz)) {
            return;
        }
        for (Field field : ReflectionUtils.getAllFields(clazz)) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            if (cv == null) {
                continue;
            }

            if (Modifier.isStatic(field.getModifiers())) {
                // static 字段去重：同一字段可能被多个 Bean 实例重复扫描，只校验一次
                if (!checkedStaticFields.add(field)) {
                    continue;
                }
                // static 字段用声明类名作为日志标识，与 Bean 实例无关
                checkField(field.getDeclaringClass().getSimpleName(), field,
                        cv.value(), cv.defaultValue(), cv.encrypted(), missingKeys, convertFailKeys);
            } else {
                checkField(bean.getClass().getSimpleName(), field,
                        cv.value(), cv.defaultValue(), cv.encrypted(), missingKeys, convertFailKeys);
            }
        }
    }

    private void checkField(String ownerName, Field field, String key, String defaultValue,
                            boolean isSecure, List<String> missingKeys,
                            List<String> convertFailKeys) {
        String fieldName = field.getName();

        // 1. 检查配置是否存在
        //    加密配置：调 configContext.get(key) 取密文，仅做存在性判断，不触发解密。
        //    解密操作由运行时注入（ConfigInjector）负责，校验阶段不应持有明文。
        String rawValue = configContext.get(key);

        boolean hasDefault = defaultValue != null && !defaultValue.isEmpty();

        if (rawValue == null) {
            if (hasDefault) {
                log.debug("配置 [{}] 不存在，使用默认值: owner={}, field={}", key, ownerName, fieldName);
                return;
            } else {
                missingKeys.add(key + " (owner=" + ownerName + ", field=" + fieldName + ")");
                return;
            }
        }

        // 2. 检查类型转换是否成功
        //    加密配置的 rawValue 是密文，无法做类型转换，跳过此步骤。
        //    类型兼容性由运行时注入时验证。
        if (isSecure) {
            return;
        }

        try {
            // 使用 getGenericType() 保留泛型信息（如 List<Foo>、Map<String, Bar>），
            // 与 ConfigInjector.injectField 保持一致，避免泛型擦除导致校验通过但运行时类型不符。
            configInjector.convertType(rawValue, field.getGenericType(), key);
        } catch (ConfigInjector.TypeConvertException e) {
            if (hasDefault) {
                log.warn("配置 [{}] 类型转换失败，将使用默认值（配置值已脱敏）。owner={}, field={}, 期望类型={}",
                        key, ownerName, fieldName, field.getGenericType().getTypeName());
                convertFailKeys.add(key);
            } else {
                missingKeys.add(key + " (类型转换失败: 期望=" + field.getGenericType().getTypeName()
                        + ", 配置值已脱敏, owner=" + ownerName + ", field=" + fieldName + ")");
            }
        }
    }

    /**
     * 快速判断指定类（含父类）是否存在 {@link ConfigValue} 注解的字段。
     * <p>
     * 复用 {@link ReflectionUtils#getAllFields} 的缓存结果，避免重复遍历类层次结构。
     */
    private boolean hasConfigAnnotation(Class<?> clazz) {
        for (Field field : ReflectionUtils.getAllFields(clazz)) {
            if (field.isAnnotationPresent(ConfigValue.class)) {
                return true;
            }
        }
        return false;
    }

    public static class ConfigMissingException extends RuntimeException {
        public ConfigMissingException(String message) {
            super(message);
        }
    }
}
