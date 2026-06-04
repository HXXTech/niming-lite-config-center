package study.niming.lite.config.center.core;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.api.ConfigContext;
import study.niming.lite.config.center.security.SecureConfigLoader;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 配置注入器。
 * <p>
 * 统一处理 {@link ConfigValue} 的字段注入（含 {@code encrypted = true} 的加密配置），
 * 共享同一套类型转换逻辑，仅在读取配置值时区分是否需要解密。
 * <p>
 * 并发安全：刷新操作加类级别写锁，POJO 类型先完成反序列化再原子替换引用。
 *
 * @author sanyecao
 */
public class ConfigInjector {

    private static final Logger log = LoggerFactory.getLogger(ConfigInjector.class);

    private final ConfigContext configContext;
    private final SecureConfigLoader secureConfigLoader;
    private final ObjectMapper objectMapper;

    /**
     * 每个字段声明类对应一把读写锁，防止并发刷新导致字段值撕裂。
     * <p>
     * 锁 key 固定取 {@link Field#getDeclaringClass()}，避免使用运行时代理类名
     * 导致 lockMap 在 CGLIB/JDK 动态代理场景下持续膨胀。
     * 对于单例 Bean（绝大多数场景），同一声明类共享一把锁可满足并发安全要求。
     */
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> lockMap
            = new ConcurrentHashMap<>();

    /** lockMap 条目数超过此阈值时打印 WARN 日志 */
    private static final int LOCK_MAP_WARN_THRESHOLD = 200;

    private static final String JSON_OBJ_PREFIX = "{";
    private static final String JSON_ARR_PREFIX = "[";

    public ConfigInjector(ConfigContext configContext, SecureConfigLoader secureConfigLoader,
                           ObjectMapper objectMapper) {
        this.configContext = configContext;
        this.secureConfigLoader = secureConfigLoader;
        this.objectMapper = objectMapper;
    }

    /**
     * 对指定 Bean 的所有 {@link ConfigValue} <b>实例</b>字段执行注入。
     * <p>
     * 入口处先快速判断该 Bean 类（含父类）是否存在目标注解，
     * 无注解则直接跳过，避免对 Spring 内部 Bean 做无效反射扫描。
     * <p>
     * static 字段属于类本身，与 Bean 实例无关，由调用方统一通过
     * {@link #injectStatic(BeanConfigIndex.FieldBinding)} 注入，此处跳过，
     * 避免同一 static 字段随多个 Bean 实例被重复注入。
     *
     * @param bean Spring Bean 实例
     */
    public void inject(Object bean) {
        Class<?> clazz = bean.getClass();
        if (!hasConfigAnnotation(clazz)) {
            return;
        }
        for (Field field : ReflectionUtils.getAllFields(clazz)) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            if (cv != null && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                injectField(bean, field, cv.value(), cv.defaultValue(), cv.encrypted());
            }
        }
    }

    /**
     * 对指定 static 字段绑定执行注入。
     * <p>
     * static 字段属于类本身，与 Bean 实例无关，调用 {@code field.set(null, value)}（Java 反射规范）。
     * 由调用方（{@code onApplicationEvent}）在索引构建后统一遍历
     * {@link StaticConfigIndex#getAllBindings()} 调用，索引阶段已去重，不会重复注入。
     *
     * @param binding static 字段绑定
     */
    public void injectStatic(BeanConfigIndex.FieldBinding binding) {
        injectField(null, binding.field, binding.configKey,
                getDefaultValue(binding.field), binding.isEncrypted);
    }

    /**
     * 从字段注解中读取 defaultValue。
     * <p>
     * 仅在 {@link #injectStatic} 中使用：static 字段绑定（{@link BeanConfigIndex.FieldBinding}）
     * 未缓存 defaultValue，需在此处重新读取注解。
     */
    private String getDefaultValue(Field field) {
        ConfigValue cv = field.getAnnotation(ConfigValue.class);
        return cv != null ? cv.defaultValue() : "";
    }

    /**
     * 刷新指定字段（动态刷新时调用）。
     * <p>
     * 无论实例字段还是 static 字段，锁 key 都统一取字段声明类名，
     * 避免使用运行时代理类名导致 lockMap 在动态代理场景下持续膨胀。
     *
     * @param bean        Bean 实例（static 字段时为 {@code null}）
     * @param field       目标字段
     * @param key         配置 Key
     * @param isEncrypted 是否为加密配置
     * @param oldValue    变更前的值（用于审计日志）
     */
    public void refreshField(Object bean, Field field, String key,
                             boolean isEncrypted, String oldValue,
                             String namespace, AuditLogger.Source source) {
        // 统一以字段声明类作为锁 key，避免动态代理类名导致 lockMap 持续增长
        String className = field.getDeclaringClass().getName();
        ReentrantReadWriteLock lock = lockMap.computeIfAbsent(className, k -> {
            int size = lockMap.size();
            if (size >= LOCK_MAP_WARN_THRESHOLD) {
                log.warn("lockMap 条目数已达 {} 个，可能存在动态代理类持续增长的风险。"
                        + "新增类名: {}，建议检查是否存在大量动态代理 Bean", size + 1, k);
            }
            return new ReentrantReadWriteLock();
        });
        lock.writeLock().lock();
        try {
            // 仅查 Redis，不走本地缓存降级链。
            // 若 key 在 Redis 中不存在或已过期，返回 null，跳过刷新，保留字段当前内存值。
            // 这样可以保证：key 过期后字段既不被 defaultValue 覆盖，也不被本地 YAML 缓存的旧值覆盖。
            // 若 Redis 不可用（熔断），同样返回 null，字段保持不变，等 Redis 恢复后下次同步再刷新。
            String rawValue = configContext.getFromRedisOnly(key);
            if (rawValue == null) {
                log.debug("Redis 中 key 不存在或已过期，保留字段当前值，跳过刷新: key={}", key);
                return;
            }

            // 加密配置：rawValue 取密文（configContext.get），与 readOldValue 返回的密文保持同一维度，
            //           再由 secureConfigLoader.decrypt 解密为 resolvedValue 注入字段。
            // 普通配置：rawValue 即为最终值，resolvedValue 与 rawValue 相同。
            String resolvedValue = isEncrypted
                    ? secureConfigLoader.decrypt(rawValue, key)
                    : rawValue;

            // 值未发生变化时跳过字段写入和审计日志，避免无意义的刷新记录
            // 加密配置：比较密文（rawValue vs oldValue），避免每次都解密后才能判断
            // 普通配置：语义比较（JSON 结构相等即视为未变化，消除字段顺序/空格差异的误判）
            String compareNew = isEncrypted ? rawValue : resolvedValue;
            if (semanticEquals(oldValue, compareNew)) {
                log.debug("配置值未变化，跳过刷新: key={}", key);
                return;
            }

            Object converted = convertType(resolvedValue, field.getGenericType(), key);
            setFieldValue(bean, field, converted);

            if (isEncrypted) {
                AuditLogger.logSecure(namespace, key, source, AuditLogger.Result.SUCCESS);
            } else {
                AuditLogger.logPlain(namespace, key, oldValue, resolvedValue, source, AuditLogger.Result.SUCCESS);
            }
        } catch (Exception e) {
            AuditLogger.logFailure(namespace, key, source, e.getMessage());
            String ownerName = (bean != null)
                    ? bean.getClass().getSimpleName()
                    : field.getDeclaringClass().getSimpleName();
            log.error("刷新配置字段失败: owner={}, field={}, key={}",
                    ownerName, field.getName(), key, e);
            throw new ConfigInjectException("刷新配置失败: " + key, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void injectField(Object bean, Field field, String key,
                             String defaultValue, boolean isEncrypted) {
        // bean 为 null 表示 static 字段，owner 取声明类名；否则取 Bean 运行时类名
        String ownerName = (bean != null)
                ? bean.getClass().getSimpleName()
                : field.getDeclaringClass().getSimpleName();
        try {
            // 加密配置：先取原始密文（configContext.get），再解密为明文。
            // 不能调用 configContext.getSecure(key, defaultValue)，因为 getSecure 会对
            // defaultValue 执行解密操作，而 defaultValue 是业务方写在注解里的明文字符串，
            // 对其解密会抛出异常或产生乱码。
            // 普通配置：直接取值，无值时返回 defaultValue（明文）。
            String rawValue = configContext.get(key);
            if (rawValue == null) {
                // 配置不存在：有默认值则使用默认值（明文），无默认值则跳过（由 ConfigChecker 统一报错）
                boolean hasDefault = defaultValue != null && !defaultValue.isEmpty();
                if (!hasDefault) {
                    return;
                }
                // defaultValue 是明文，直接作为最终值注入，无需解密
                Object converted = convertType(defaultValue, field.getGenericType(), key);
                setFieldValue(bean, field, converted);
                log.debug("配置不存在，使用默认值注入: owner={}, field={}, key={}", ownerName, field.getName(), key);
                return;
            }

            String resolvedValue = isEncrypted
                    ? secureConfigLoader.decrypt(rawValue, key)
                    : rawValue;

            Object converted = convertType(resolvedValue, field.getGenericType(), key);
            // static 字段传 null（Java 反射规范），实例字段传 Bean 实例
            setFieldValue(bean, field, converted);
            log.debug("配置注入成功: owner={}, field={}, key={}", ownerName, field.getName(), key);
        } catch (Exception e) {
            throw new ConfigInjectException(
                    "配置注入失败: owner=" + ownerName
                            + ", field=" + field.getName() + ", key=" + key, e);
        }
    }

    /**
     * 类型转换：String → 目标类型。
     * <p>
     * 转换失败时抛出 {@link TypeConvertException}，由调用方决定是否使用默认值。
     * <p>
     * 支持简单类型（String、Integer、Long、Boolean）和复杂类型（POJO、List、Map）。
     * 对于泛型类型（如 List&lt;Foo&gt;、Map&lt;String, Bar&gt;），通过 {@link JavaType} 正确保留泛型信息。
     */
    public Object convertType(String value, Type genericType, String key) {
        if (value == null) {
            return null;
        }
        try {
            // 先用简单类型匹配，处理非泛型的简单类型
            if (genericType instanceof Class<?>) {
                Class<?> targetClass = (Class<?>) genericType;
                if (String.class.equals(targetClass)) {
                    return value;
                } else if (Integer.class.equals(targetClass) || int.class.equals(targetClass)) {
                    return Integer.parseInt(value.trim());
                } else if (Long.class.equals(targetClass) || long.class.equals(targetClass)) {
                    return Long.parseLong(value.trim());
                } else if (Boolean.class.equals(targetClass) || boolean.class.equals(targetClass)) {
                    return Boolean.parseBoolean(value.trim());
                } else if (Double.class.equals(targetClass) || double.class.equals(targetClass)) {
                    return Double.parseDouble(value.trim());
                } else if (Float.class.equals(targetClass) || float.class.equals(targetClass)) {
                    return Float.parseFloat(value.trim());
                }
            }

            // 处理泛型类型（List<Foo>、Map<String, Bar>）或复杂 POJO 类型
            // constructType 对 ParameterizedType 和普通 Class 均能正确处理，无需分支
            JavaType javaType = objectMapper.getTypeFactory().constructType(genericType);

            log.debug("ConfigValue JSON 反序列化类型: genericType={}, key={}", javaType, key);
            return objectMapper.readValue(value.trim(), javaType);
        } catch (Exception e) {
            // 不在异常消息中打印实际值，防止加密配置场景下明文泄露到日志
            throw new TypeConvertException(
                    "配置 [" + key + "] 类型转换失败，期望类型: " + genericType.getTypeName()
                            + "，实际值: [REDACTED]", e);
        }
    }

    private void setFieldValue(Object bean, Field field, Object value) throws IllegalAccessException {
        // setAccessible 是幂等的，直接调用即可，无需先用已废弃的 isAccessible() 判断
        field.setAccessible(true);
        field.set(bean, value);
    }

    /**
     * 快速判断指定类（含父类）是否存在 {@link ConfigValue} 注解的字段。
     * 用于在全量 Bean 扫描时跳过无关 Bean，避免无效反射开销。
     */
    private boolean hasConfigAnnotation(Class<?> clazz) {
        for (Field field : ReflectionUtils.getAllFields(clazz)) {
            if (field.isAnnotationPresent(ConfigValue.class)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 语义相等比较：两个字符串表示的值是否等价。
     * <p>
     * 对于看起来像 JSON 对象/数组的字符串，解析为 {@link JsonNode} 后比较结构，
     * 消除字段顺序、多余空格等格式差异带来的误判（如 {@code {"a":1,"b":2}} 与 {@code {"b":2,"a":1}} 视为相等）。
     * 非 JSON 字符串（普通字符串、数字等）直接做字符串相等比较。
     * 任意一方为 null 时，仅当两者均为 null 才相等。
     */
    private boolean semanticEquals(String oldVal, String newVal) {
        if (java.util.Objects.equals(oldVal, newVal)) {
            return true;
        }
        if (oldVal == null || newVal == null) {
            return false;
        }
        // 仅对 JSON 对象 {} 或数组 [] 做语义比较，其余直接字符串比较
        String o = oldVal.trim();
        String n = newVal.trim();
        if (isJsonLike(o) && isJsonLike(n)) {
            try {
                JsonNode oldNode = objectMapper.readTree(o);
                JsonNode newNode = objectMapper.readTree(n);
                return oldNode.equals(newNode);
            } catch (Exception ignored) {
                // 解析失败降级为字符串比较
            }
        }
        return false;
    }

    /**
     * 判断字符串是否是 JSON 格式（以 { 或 [ 开头）。
     */
    private boolean isJsonLike(String s) {
        return s.startsWith(JSON_OBJ_PREFIX) || s.startsWith(JSON_ARR_PREFIX);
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
