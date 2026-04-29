package study.niming.lite.config.center.core;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.InstantiationAwareBeanPostProcessor;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import study.niming.lite.config.center.annotation.EagerValue;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;

/**
 * {@link EagerValue} 字段提前注入处理器。
 * <p>
 * 在 Bean 实例化之后、依赖注入之前（{@code postProcessAfterInstantiation}）执行，
 * 将 {@link EagerValue} 标注的字段从 Spring {@link Environment} 中取值并赋值。
 * <p>
 * 此时 {@link Environment} 中已由
 * {@link study.niming.lite.config.center.autoconfigure.ConfigCenterEnvironmentPostProcessor}
 * 写入了所有 {@link EagerValue} 对应的配置值，因此字段赋值一定能拿到正确的值。
 * <p>
 * <h3>解决的问题</h3>
 * 原有机制中 {@link EagerValue} 字段的赋值依赖配套的 {@code @Value} 注解，
 * 在 {@code @Bean} 方法执行时字段可能尚未被赋值（为 {@code null}）。
 * 引入本处理器后，字段在任何 {@code @Bean} 方法执行前均已有值，
 * 业务方无需再配套 {@code @Value} 注解。
 * <p>
 * <h3>安全性</h3>
 * 本类仅依赖 {@link Environment}（通过 {@link EnvironmentAware} 注入），
 * 不依赖任何普通 Bean，不会触发 Spring 的"BeanPostProcessor 早期初始化"警告。
 * 实现 {@link PriorityOrdered} 并返回最高优先级，确保在所有其他
 * {@code BeanPostProcessor} 之前执行，保证字段赋值对后续处理器可见。
 */
public class EagerValueBeanPostProcessor
        implements InstantiationAwareBeanPostProcessor, EnvironmentAware, PriorityOrdered {

    private static final Logger log = LoggerFactory.getLogger(EagerValueBeanPostProcessor.class);

    private Environment environment;

    /**
     * 共享的 ObjectMapper 单例，由 Spring 容器通过 setter 注入（required=false）。
     * <p>
     * BeanPostProcessor 在 Spring 容器极早期初始化，此时普通 Bean 尚未就绪，
     * 因此不能通过构造器或 @Autowired 字段注入——Spring 会跳过依赖注入阶段并打印警告。
     * 改用 setter 注入：容器在完成自身初始化后会回调 setter，届时 ObjectMapper Bean 已就绪。
     * 若注入失败（如容器中不存在该 Bean），则降级使用 {@link #fallbackObjectMapper}。
     */
    private ObjectMapper objectMapper;

    /**
     * 降级用 ObjectMapper 单例，在字段声明时直接初始化，保证只创建一次。
     * <p>
     * 仅在 {@link #objectMapper} 未被成功注入时使用，避免每次处理复合类型字段
     * 都执行 {@code new ObjectMapper()} 产生重复实例。
     */
    private final ObjectMapper fallbackObjectMapper = new ObjectMapper();

    @Autowired(required = false)
    public void setObjectMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 获取可用的 ObjectMapper：优先使用注入的共享实例，降级使用本地单例。
     */
    private ObjectMapper objectMapper() {
        return objectMapper != null ? objectMapper : fallbackObjectMapper;
    }

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    /**
     * 返回最高优先级，确保在所有其他 BeanPostProcessor 之前执行。
     */
    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE;
    }

    /**
     * Bean 实例化后、依赖注入前执行：扫描 {@link EagerValue} 字段并从 Environment 赋值。
     *
     * @return {@code true}，继续执行后续的依赖注入流程
     */
    @Override
    public boolean postProcessAfterInstantiation(Object bean, String beanName) throws BeansException {
        Class<?> clazz = bean.getClass();

        for (Field field : ReflectionUtils.getAllFields(clazz)) {
            EagerValue ann = field.getAnnotation(EagerValue.class);
            if (ann == null) {
                continue;
            }

            String key = ann.value();
            String rawValue = environment.getProperty(key);

            // Environment 中无值时降级到注解默认值
            if (rawValue == null) {
                String defaultVal = ann.defaultValue();
                if (!defaultVal.isEmpty()) {
                    rawValue = defaultVal;
                    log.debug("EagerValue 字段使用默认值: bean={}, field={}, key={}",
                            clazz.getSimpleName(), field.getName(), key);
                }
            }

            if (rawValue == null) {
                // 值缺失：EnvironmentPostProcessor 阶段已做 fail-fast 校验，
                // 走到这里说明该字段有 defaultValue="" 且配置确实不存在，跳过赋值。
                log.debug("EagerValue 字段无可用值，跳过赋值: bean={}, field={}, key={}",
                        clazz.getSimpleName(), field.getName(), key);
                continue;
            }

            try {
                Object converted = convertValue(rawValue, field.getType(), field.getGenericType(), key);
                field.setAccessible(true);
                field.set(bean, converted);
                log.debug("EagerValue 字段注入成功: bean={}, field={}, key={}",
                        clazz.getSimpleName(), field.getName(), key);
            } catch (Exception e) {
                // 注入失败（类型转换错误、JSON 反序列化失败、反射写入异常等）直接快速失败，
                // 阻断 Bean 创建，避免字段保持 null 导致后续 NPE 且错误现场已丢失。
                String msg = String.format(
                        "EagerValue 字段注入失败: bean=%s, field=%s, key=%s",
                        clazz.getSimpleName(), field.getName(), key);
                throw new BeanCreationException(beanName, msg, e);
            }
        }

        return true;
    }

    /**
     * 将字符串值转换为目标字段类型。
     * <p>
     * 基础类型（{@code String}、{@code int}/{@code Integer}、{@code long}/{@code Long}、
     * {@code boolean}/{@code Boolean}、{@code double}/{@code Double}）直接解析；
     * 复合对象（POJO、{@code List}、{@code Map} 等）视为 JSON，通过 Jackson 反序列化。
     *
     * @param value          原始字符串值
     * @param targetType     目标字段的原始类型（erasure）
     * @param genericType    目标字段的完整泛型类型，用于 {@code List<Foo>} 等场景
     * @param key            配置 Key（仅用于日志）
     * @return 转换后的值
     */
    private Object convertValue(String value, Class<?> targetType, Type genericType, String key)
            throws Exception {
        if (String.class.equals(targetType)) {
            return value;
        }
        if (Integer.class.equals(targetType) || int.class.equals(targetType)) {
            return Integer.parseInt(value.trim());
        }
        if (Long.class.equals(targetType) || long.class.equals(targetType)) {
            return Long.parseLong(value.trim());
        }
        if (Boolean.class.equals(targetType) || boolean.class.equals(targetType)) {
            return Boolean.parseBoolean(value.trim());
        }
        if (Double.class.equals(targetType) || double.class.equals(targetType)) {
            return Double.parseDouble(value.trim());
        }
        // 复合对象：JSON 反序列化，保留完整泛型信息（如 List<Foo>、Map<String,Bar>）
        ObjectMapper mapper = objectMapper();
        JavaType javaType = (genericType instanceof ParameterizedType)
                ? mapper.getTypeFactory().constructType(genericType)
                : mapper.getTypeFactory().constructType(targetType);
        log.debug("EagerValue 字段使用 JSON 反序列化: bean 字段类型={}, key={}", javaType, key);
        return mapper.readValue(value.trim(), javaType);
    }
}
