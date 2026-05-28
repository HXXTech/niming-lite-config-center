package study.niming.lite.config.center.autoconfigure;

import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.security.CekStore;

/**
 * 基于 Redis 的 {@link CekStore} 实现。
 * <p>
 * 使用配置中心专属的 {@code StringRedisTemplate} 读写 CEK，
 * 与业务 Redis 连接完全隔离。
 *
 * @author sanyecao
 */
public class RedisCekStore implements CekStore {

    private final StringRedisTemplate redisTemplate;

    public RedisCekStore(StringRedisTemplate redisTemplate) {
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
    public boolean setIfAbsent(String key, String value) {
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(key, value));
    }

    @Override
    public boolean exists(String key) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(key));
    }
}
