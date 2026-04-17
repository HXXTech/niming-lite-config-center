package study.niming.lite.config.center.test;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import study.niming.lite.config.center.api.ConfigContext;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mock 配置中心自动装配，供单元测试使用。
 * <p>
 * 提供基于内存 Map 的 {@link ConfigContext} 实现，跳过 Redis 连接。
 * 配置值优先从 {@code application-test.yml} 中读取（通过 Spring {@link Environment}），
 * 也可通过 {@link MockConfigContext#put(String, String)} 在测试中动态设置。
 */
@Configuration
public class MockConfigCenterAutoConfiguration {

    /**
     * 提供可在测试中动态注入配置的 Map，供测试类直接操作。
     */
    @Bean
    public Map<String, String> mockValues() {
        return new ConcurrentHashMap<>();
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(name = "mockConfigContext")
    public ConfigContext mockConfigContext(Environment environment, Map<String, String> mockValues) {
        return new MockConfigContext(environment, mockValues);
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean
    public ConfigCenterProperties mockConfigCenterProperties() {
        ConfigCenterProperties props = new ConfigCenterProperties();
        props.setNamespace("test");
        props.setEnv("test");
        return props;
    }

    /**
     * Mock ConfigContext 实现：优先从 mockValues Map 读取，其次从 Spring Environment 读取。
     */
    public static class MockConfigContext implements ConfigContext {

        private final Environment environment;
        private final Map<String, String> mockValues;

        public MockConfigContext(Environment environment, Map<String, String> mockValues) {
            this.environment = environment;
            this.mockValues = mockValues;
        }

        @Override
        public String get(String key) {
            if (mockValues.containsKey(key)) {
                return mockValues.get(key);
            }
            return environment.getProperty(key);
        }

        @Override
        public String get(String key, String defaultValue) {
            String value = get(key);
            return value != null ? value : defaultValue;
        }

        @Override
        public String getSecure(String key) {
            // 测试环境直接返回明文（不执行加解密）
            return get(key);
        }

        @Override
        public String getSecure(String key, String defaultValue) {
            return get(key, defaultValue);
        }

        @Override
        public boolean exists(String key) {
            return get(key) != null;
        }

        /**
         * 在测试中动态设置配置值。
         */
        public void put(String key, String value) {
            mockValues.put(key, value);
        }

        /**
         * 清除所有动态设置的配置值。
         */
        public void clear() {
            mockValues.clear();
        }
    }
}
