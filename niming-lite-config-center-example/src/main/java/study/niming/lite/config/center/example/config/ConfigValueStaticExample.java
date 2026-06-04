package study.niming.lite.config.center.example.config;

import org.springframework.stereotype.Component;
import study.niming.lite.config.center.annotation.ConfigValue;

/**
 * {@code @ConfigValue} static 字段示例。
 * <p>
 * 演示 static 变量注入，适用于全局常量型配置（如限流阈值）。
 *
 * @author sanyecao
 */
@Component
public class ConfigValueStaticExample {

    /** static volatile int，全局速率限制 */
    @ConfigValue(value = "global.rate-limit", defaultValue = "100")
    private static volatile int globalRateLimit;

    public static int getGlobalRateLimit() {
        return globalRateLimit;
    }
}
