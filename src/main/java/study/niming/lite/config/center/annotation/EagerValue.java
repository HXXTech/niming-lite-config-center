package study.niming.lite.config.center.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 优先加载配置注解，用于标注需要在 Spring Bean 初始化之前就绪的配置字段。
 * <p>
 * <b>适用场景</b>：数据库连接池、Redis 连接工厂、ES 客户端、MQ 连接工厂等
 * 网络中间件的连接参数（地址、端口、密码等）。这类配置必须在 Spring 的
 * {@code refreshContext()} 阶段之前注入到 {@link org.springframework.core.env.Environment}，
 * 否则连接类 Bean 初始化时拿不到正确的值。
 * <p>
 * <b>与 {@link ConfigValue} / {@link EncryptedValue} 的区别</b>：
 * <ul>
 *   <li>{@code @EagerValue}：在 {@code EnvironmentPostProcessor} 阶段同步从 Redis 拉取，
 *       注册到 Spring {@code Environment}，业务方通过 {@code @Value("${key}")} 读取，
 *       适合连接类配置。</li>
 *   <li>{@code @ConfigValue} / {@code @EncryptedValue}：在 {@code ContextRefreshedEvent} 阶段
 *       注入到 Bean 字段，支持动态刷新，适合运行时业务参数。</li>
 * </ul>
 * <p>
 * <b>使用示例</b>：
 * <pre>
 * // 1. 在配置类中标注需要优先加载的字段
 * {@literal @}Configuration
 * public class DataSourceConfig {
 *
 *     // 标注为优先加载，启动时同步从 Redis 拉取并注册到 Environment
 *     {@literal @}EagerValue("db.primary.password")
 *     private String dbPassword;   // 字段值仅作声明用，实际通过 @Value 读取
 *
 *     {@literal @}Bean
 *     public DataSource dataSource(
 *             {@literal @}Value("${db.primary.url}") String url,
 *             {@literal @}Value("${db.primary.username}") String username,
 *             {@literal @}Value("${db.primary.password}") String password) {  // ← 从 Environment 读取
 *         HikariConfig config = new HikariConfig();
 *         config.setJdbcUrl(url);
 *         config.setUsername(username);
 *         config.setPassword(password);
 *         return new HikariDataSource(config);
 *     }
 * }
 *
 * // 2. 对应的 application.yml 中用占位符引用（key 与 @EagerValue 中一致）
 * spring:
 *   datasource:
 *     url: ${db.primary.url}
 *     username: ${db.primary.username}
 *     password: ${db.primary.password}   // ← Spring Boot 自动装配时从 Environment 读取
 * </pre>
 * <p>
 * <b>失败策略</b>：优先加载的配置若在 Redis 和本地缓存中均不存在，且未设置 {@link #defaultValue()}，
 * 则启动直接失败（快速失败原则），避免带着错误配置启动后在运行时才暴露问题。
 * <p>
 * <b>加密支持</b>：通过 {@link #encrypted()} 标记该配置为密文，组件自动完成解密后再注册到 Environment。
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
