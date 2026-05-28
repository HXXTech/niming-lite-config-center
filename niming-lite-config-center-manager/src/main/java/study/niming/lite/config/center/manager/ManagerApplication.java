package study.niming.lite.config.center.manager;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 配置中心管理后台启动类。
 * <p>
 * 独立可运行的 Spring Boot Web 应用，提供配置的增删改查和 CEK 管理 REST API，
 * 内嵌原生 HTML/JS 前端（{@code static/index.html}）。
 * <p>
 * 启动命令示例：
 * <pre>
 * java -Dconfig.root.key.path=/secure/root.key \
 *      -jar niming-lite-config-center-manager.jar \
 *      --niming.lite.config.center.redis-host=127.0.0.1 \
 *      --niming.lite.config.center.namespace=my-app
 * </pre>
 * @author sanyecao
 */
@SpringBootApplication
public class ManagerApplication {

    public static void main(String[] args) {
        SpringApplication.run(ManagerApplication.class, args);
    }
}
