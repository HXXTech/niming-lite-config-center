package study.niming.lite.config.center.test;

import org.springframework.context.annotation.Import;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 测试支持注解，激活 Mock 配置中心模式。
 * <p>
 * 激活后组件跳过 Redis 连接，从 {@code application-test.yml} 或
 * {@link MockConfigCenterAutoConfiguration} 中读取配置。
 * <p>
 * 使用示例：
 * <pre>
 * {@literal @}SpringBootTest
 * {@literal @}EnableMockConfigCenter
 * public class PayServiceTest {
 *     // 测试配置从 application-test.yml 中读取，无需真实 Redis
 * }
 * </pre>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Import(MockConfigCenterAutoConfiguration.class)
public @interface EnableMockConfigCenter {
}
