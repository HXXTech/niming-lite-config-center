package study.niming.lite.config.center.manager;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 管理后台 Redis 连接配置。
 */
@Configuration
public class RedisConfig {

    private final ManagerProperties properties;

    public RedisConfig(ManagerProperties properties) {
        this.properties = properties;
    }

    @Bean
    public RedisConnectionFactory managerRedisConnectionFactory() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration();
        config.setHostName(properties.getRedisHost());
        config.setPort(properties.getRedisPort());
        config.setDatabase(properties.getRedisDb());
        if (properties.getRedisPassword() != null && !properties.getRedisPassword().isEmpty()) {
            config.setPassword(properties.getRedisPassword());
        }
        return new LettuceConnectionFactory(config);
    }

    @Bean
    public StringRedisTemplate managerRedisTemplate(RedisConnectionFactory managerRedisConnectionFactory) {
        return new StringRedisTemplate(managerRedisConnectionFactory);
    }
}
