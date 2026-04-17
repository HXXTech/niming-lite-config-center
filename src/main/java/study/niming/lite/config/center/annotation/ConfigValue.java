package study.niming.lite.config.center.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 普通配置注解，对应 Redis 明文存储的配置项。
 * <p>
 * 使用示例：
 * <pre>
 * {@literal @}ConfigValue(value = "app.order.timeout", defaultValue = "5000")
 * private volatile Integer orderTimeout;
 * </pre>
 * 注意：字段须声明为 volatile，保证动态刷新时的内存可见性。
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ConfigValue {

    /**
     * 配置 Key（不含 namespace 前缀，组件内部自动拼接）
     */
    String value();

    /**
     * 默认值。配置不存在或类型转换失败时使用，空字符串表示无默认值。
     */
    String defaultValue() default "";
}
