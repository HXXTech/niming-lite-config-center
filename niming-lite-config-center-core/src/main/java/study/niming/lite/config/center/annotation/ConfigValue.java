package study.niming.lite.config.center.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 配置注解，支持明文与加密两种存储模式。
 * <p>
 * 普通配置示例：
 * <pre>
 * {@literal @}ConfigValue("app.order.timeout")
 * private volatile Integer orderTimeout;
 * </pre>
 *
 * 加密配置示例（{@code encrypted = true}）：
 * <pre>
 * {@literal @}ConfigValue(value = "pay.alipay.secret.key", encrypted = true)
 * private volatile String alipaySecret;
 * </pre>
 *
 * 当 {@code encrypted = true} 时，组件自动完成：读取密文 → AES-256 解密 → 注入明文值，
 * 业务代码直接使用明文，审计日志中不记录任何值（防止泄露）。
 * <p>
 * 注意：字段须声明为 volatile，保证动态刷新时的内存可见性。
 *
 * @author sanyecao
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ConfigValue {

    /**
     * 配置 Key（不含 namespace 前缀，组件内部自动拼接）。
     */
    String value();

    /**
     * 默认值。配置不存在或类型转换失败时使用，空字符串表示无默认值。
     * <p>
     * 当 {@code encrypted = true} 时，此处填写明文默认值。
     */
    String defaultValue() default "";

    /**
     * 是否为加密配置，默认 {@code false}。
     * <p>
     * 设为 {@code true} 时，组件从加密存储读取密文并自动解密后注入字段；
     * 审计日志只记录 Key 名称，不记录任何值。
     */
    boolean encrypted() default false;
}
