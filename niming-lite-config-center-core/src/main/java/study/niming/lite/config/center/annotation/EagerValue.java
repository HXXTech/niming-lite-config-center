package study.niming.lite.config.center.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 优先加载配置注解，用于标注需要在 Spring Bean 初始化之前就绪的配置字段。
 * <p>
 * 适用场景：数据库连接池、Redis 连接工厂、ES 客户端等网络中间件的连接参数。
 *
 * @author sanyecao
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface EagerValue {

    /**
     * 配置 Key（不含 namespace 前缀，组件内部自动拼接）。
     * 同时作为注册到 Spring Environment 的 property key。
     */
    String value();

    /**
     * 默认值。Redis 和本地缓存均无值时使用。
     * 空字符串表示无默认值，此时若配置缺失则启动失败。
     */
    String defaultValue() default "";

    /**
     * 是否为加密配置（密文存储）。
     * true 时组件自动用 CEK 解密后再注册到 Environment。
     */
    boolean encrypted() default false;
}
