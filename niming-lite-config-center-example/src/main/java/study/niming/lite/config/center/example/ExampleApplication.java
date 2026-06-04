package study.niming.lite.config.center.example;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 配置中心示例应用启动类。
 * <p>
 * 演示 {@code @ConfigValue} 与 {@code @EagerValue} 的全部使用场景，
 * 并提供 REST 接口查看配置值。
 * <p>
 * 启动命令示例：
 * <pre>
 * java -jar niming-lite-config-center-example.jar \
 *      --niming.lite.config.center.redis-host=127.0.0.1 \
 *      --niming.lite.config.center.namespace=example
 * </pre>
 *
 * @author sanyecao
 */
@SpringBootApplication
public class ExampleApplication {

    public static void main(String[] args) {
        SpringApplication.run(ExampleApplication.class, args);
    }
}
