package study.niming.lite.config.center.test;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.stereotype.Service;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.EncryptedValue;
import study.niming.lite.config.center.api.ConfigContext;

/**
 * 配置中心使用示例（单元测试）。
 * <p>
 * 演示：普通配置注入、加密配置注入、主动查询、Mock 模式。
 */
@SpringBootTest(classes = ConfigCenterUsageExample.TestConfig.class)
@EnableMockConfigCenter
public class ConfigCenterUsageExample {

    // ── 示例 Service ──────────────────────────────────────────────────────────

    @Service
    static class OrderService {
        /** 普通配置：超时时间，默认 5000ms */
        @ConfigValue(value = "app.order.timeout", defaultValue = "5000")
        private volatile Integer orderTimeout;

        /** 普通配置：功能开关 */
        @ConfigValue(value = "app.order.feature.enabled", defaultValue = "false")
        private volatile Boolean featureEnabled;

        public Integer getOrderTimeout() { return orderTimeout; }
        public Boolean isFeatureEnabled() { return featureEnabled; }
    }

    @Service
    static class PayService {
        /** 加密配置：支付宝密钥 */
        @EncryptedValue("pay.alipay.secret.key")
        private volatile String alipaySecret;

        /** 加密配置：微信小程序密钥，有默认值 */
        @EncryptedValue(value = "mini.wechat.appsecret", defaultValue = "")
        private volatile String wechatSecret;

        public String getAlipaySecret() { return alipaySecret; }
        public String getWechatSecret() { return wechatSecret; }
    }

    @org.springframework.context.annotation.Configuration
    @org.springframework.context.annotation.ComponentScan(
            basePackageClasses = ConfigCenterUsageExample.class)
    static class TestConfig {
    }

    // ── 测试用例 ──────────────────────────────────────────────────────────────

    @Autowired
    private OrderService orderService;

    @Autowired
    private PayService payService;

    @Autowired
    private ConfigContext configContext;

    @Autowired
    private MockConfigCenterAutoConfiguration.MockConfigContext mockConfigContext;

    /**
     * 测试普通配置注入（使用默认值）。
     */
    @Test
    public void testPlainConfigWithDefault() {
        // app.order.timeout 未在测试配置中设置，使用注解默认值 5000
        Assertions.assertEquals(5000, orderService.getOrderTimeout());
    }

    /**
     * 测试动态修改配置后注入值更新。
     */
    @Test
    public void testDynamicConfigUpdate() {
        // 通过 Mock 上下文动态设置配置值
        mockConfigContext.put("app.order.timeout", "3000");
        // 注意：动态刷新在真实场景由 Redis 监听触发，测试中需手动触发或重新注入
        // 此处验证 ConfigContext 主动查询能力
        String value = configContext.get("app.order.timeout");
        Assertions.assertEquals("3000", value);
        mockConfigContext.clear();
    }

    /**
     * 测试加密配置（Mock 模式下直接返回明文）。
     */
    @Test
    public void testSecureConfigMock() {
        mockConfigContext.put("pay.alipay.secret.key", "mock-alipay-secret");
        String value = configContext.getSecure("pay.alipay.secret.key");
        Assertions.assertEquals("mock-alipay-secret", value);
        mockConfigContext.clear();
    }

    /**
     * 测试加密配置默认值。
     */
    @Test
    public void testSecureConfigDefaultValue() {
        // mini.wechat.appsecret 未设置，使用注解默认值（空字符串）
        String value = configContext.getSecure("mini.wechat.appsecret", "");
        Assertions.assertEquals("", value);
    }

    /**
     * 测试 ConfigContext 主动查询（适用于 Prototype Bean 场景）。
     */
    @Test
    public void testActiveQuery() {
        mockConfigContext.put("dynamic.key", "dynamic-value");
        Assertions.assertTrue(configContext.exists("dynamic.key"));
        Assertions.assertEquals("dynamic-value", configContext.get("dynamic.key"));
        Assertions.assertEquals("fallback", configContext.get("non.exist.key", "fallback"));
        mockConfigContext.clear();
    }
}
