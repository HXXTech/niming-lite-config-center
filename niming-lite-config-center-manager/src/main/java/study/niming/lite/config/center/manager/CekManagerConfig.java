package study.niming.lite.config.center.manager;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.security.CekManager;
import study.niming.lite.config.center.security.CekStore;

/**
 * 管理后台 CekManager 配置。
 * <p>
 * 使用 {@link RedisCekStoreAdapter} 适配 {@link CekStore} 接口，
 * 保持 security 模块对 Redis 的零依赖。
 */
@Configuration
public class CekManagerConfig {

    private final ManagerProperties properties;

    public CekManagerConfig(ManagerProperties properties) {
        this.properties = properties;
    }

    @Bean
    public CekStore managerCekStore(@Qualifier("managerRedisTemplate") StringRedisTemplate redisTemplate) {
        return new RedisCekStoreAdapter(redisTemplate);
    }

    @Bean
    public CekManager cekManager(CekStore managerCekStore) {
        CekManager manager = new CekManager(
                managerCekStore,
                properties.getNamespace(),
                properties.getCek().getCurrentVersion());
        manager.initIfAbsent();
        return manager;
    }

    /**
     * 内部 Redis CekStore 适配器。
     */
    static class RedisCekStoreAdapter implements CekStore {

        private final StringRedisTemplate redisTemplate;

        RedisCekStoreAdapter(StringRedisTemplate redisTemplate) {
            this.redisTemplate = redisTemplate;
        }

        @Override
        public String get(String key) {
            return redisTemplate.opsForValue().get(key);
        }

        @Override
        public void set(String key, String value) {
            redisTemplate.opsForValue().set(key, value);
        }

        @Override
        public boolean exists(String key) {
            return Boolean.TRUE.equals(redisTemplate.hasKey(key));
        }
    }
}
