package niming.lite.config.center.manager;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import niming.lite.config.center.security.CekManager;
import niming.lite.config.center.security.CekStore;

/**
 * 管理后台 CekManager 配置。
 * <p>
 * 使用 {@link RegistrationCekStore} 适配 {@link CekStore} 接口，
 * CEK 嵌入在 DB0 的注册 JSON 中。
 * <p>
 * manager 不在启动阶段初始化全局 CEK；仅在注册应用、加解密、轮转等已知
 * namespace+env 场景下，按对应的 rootkey 文件动态创建 {@link CekManager}。
 *
 * @author sanyecao
 */
@Configuration
public class CekManagerConfig {

    private final ManagerProperties properties;

    public CekManagerConfig(ManagerProperties properties) {
        this.properties = properties;
    }

    @Bean
    public CekStore managerCekStore(@Qualifier("managerRedisTemplate") StringRedisTemplate redisTemplate) {
        return new CekStore() {
            private final StringRedisTemplate tpl = redisTemplate;
            @Override public String get(String key) { return tpl.opsForValue().get(key); }
            @Override public void set(String key, String value) { tpl.opsForValue().set(key, value); }
            @Override public boolean setIfAbsent(String key, String value) { return Boolean.TRUE.equals(tpl.opsForValue().setIfAbsent(key, value)); }
            @Override public boolean exists(String key) { return Boolean.TRUE.equals(tpl.hasKey(key)); }
        };
    }
}
