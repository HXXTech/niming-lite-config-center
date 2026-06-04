package study.niming.lite.config.center.example.config;

import org.springframework.stereotype.Component;
import study.niming.lite.config.center.annotation.ConfigValue;

/**
 * {@code @ConfigValue} 全场景示例。
 * <p>
 * 涵盖 String、int、Long、boolean、Boolean、Double、加密配置、默认值等 8 种场景。
 * 注意：所有被注入字段必须声明为 {@code volatile}，保证热更新时的内存可见性。
 *
 * @author sanyecao
 */
@Component
public class ConfigValueExamples {

    /** 1. 基础字符串 */
    @ConfigValue("app.name")
    private volatile String appName;

    /** 2. 基本类型 int */
    @ConfigValue("app.max-retry")
    private volatile int maxRetry;

    /** 3. 包装类型 Long */
    @ConfigValue("app.timeout-ms")
    private volatile Long timeoutMs;

    /** 4. 基本类型 boolean + 默认值 */
    @ConfigValue(value = "app.debug", defaultValue = "false")
    private volatile boolean debugMode;

    /** 5. 包装类型 Boolean */
    @ConfigValue("app.feature")
    private volatile Boolean enableFeature;

    /** 6. 加密配置（encrypted=true，组件自动解密） */
    @ConfigValue(value = "pay.alipay.secret", encrypted = true)
    private volatile String alipaySecret;

    /** 7. 字符串 + 默认值 */
    @ConfigValue(value = "db.url", defaultValue = "jdbc:mysql://localhost:3306/test")
    private volatile String databaseUrl;

    /** 8. Double 类型 + 默认值 */
    @ConfigValue(value = "biz.price-factor", defaultValue = "1.0")
    private volatile Double priceFactor;

    // ── Getters（供控制器反射读取） ──

    public String getAppName() { return appName; }
    public int getMaxRetry() { return maxRetry; }
    public Long getTimeoutMs() { return timeoutMs; }
    public boolean isDebugMode() { return debugMode; }
    public Boolean getEnableFeature() { return enableFeature; }
    public String getAlipaySecret() { return alipaySecret; }
    public String getDatabaseUrl() { return databaseUrl; }
    public Double getPriceFactor() { return priceFactor; }
}
