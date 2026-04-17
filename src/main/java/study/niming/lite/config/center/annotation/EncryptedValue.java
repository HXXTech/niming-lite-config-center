package study.niming.lite.config.center.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 加密配置注解，对应 Redis 密文存储的敏感配置项。
 * <p>
 * 组件自动完成：读取密文 → AES-256 解密 → 注入明文值，业务代码直接使用明文。
 * <p>
 * 使用示例：
 * <pre>
 * {@literal @}EncryptedValue("pay.alipay.secret.key")
 * private volatile String alipaySecret;
 * </pre>
 * 注意：字段须声明为 volatile，保证动态刷新时的内存可见性。
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface EncryptedValue {

    /**
     * 配置 Key（不含 namespace 前缀，组件内部自动拼接）
     */
    String value();

    /**
     * 默认值（明文）。配置不存在或解密失败时使用，空字符串表示无默认值。
     */
    String defaultValue() default "";
}
