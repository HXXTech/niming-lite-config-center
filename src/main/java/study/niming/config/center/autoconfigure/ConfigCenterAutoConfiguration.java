package study.niming.config.center.autoconfigure;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import study.niming.config.center.actuator.ConfigCenterHealthEndpoint;
import study.niming.config.center.api.ConfigContext;
import study.niming.config.center.api.ConfigPersistent;
import study.niming.config.center.core.*;
import study.niming.config.center.security.CekManager;

import javax.annotation.PostConstruct;

@Configuration
@EnableConfigurationProperties(ConfigCenterProperties.class)
public class ConfigCenterAutoConfiguration {

    private final ConfigCenterProperties prop;
    private final org.springframework.context.ApplicationContext ctx;

    public ConfigCenterAutoConfiguration(org.springframework.context.ApplicationContext ctx, ConfigCenterProperties prop) {
        this.ctx = ctx;
        this.prop = prop;
    }

    @Bean
    public LettuceConnectionFactory redisConnFactory() {
        return new LettuceConnectionFactory(
                new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                        prop.getRedisHost(), prop.getRedisPort()
                )
        );
    }

    @Bean
    public RedisTemplate<String, String> redisTemplate(LettuceConnectionFactory factory) {
        RedisTemplate<String, String> rt = new RedisTemplate<>();
        rt.setConnectionFactory(factory);
        rt.setKeySerializer(new StringRedisSerializer());
        rt.setValueSerializer(new StringRedisSerializer());
        return rt;
    }

    @Bean
    public ConfigContext configContext() {
        return new ConfigContext();
    }

    @Bean
    public ConfigPersistent localPersistent() {
        return new LocalYamlPersistent();
    }

    @Bean
    public CekManager cekManager(RedisTemplate<String, String> rt) {
        return new CekManager(rt);
    }

    @Bean
    public ConfigChecker configChecker(ConfigContext context) {
        return new ConfigChecker(context);
    }

    @Bean
    public ConfigInjector configInjector(ConfigContext context, CekManager cekManager) {
        return new ConfigInjector(context, cekManager);
    }

    @Bean
    public ConfigRefresher configRefresher(RedisTemplate<String, String> rt, ConfigContext ctx, ConfigPersistent p) {
        return new ConfigRefresher(rt, ctx, p);
    }

    @Bean
    public RedisKeyListener redisKeyListener(ConfigRefresher r) {
        return new RedisKeyListener(r);
    }

    @Bean
    public RedisMessageListenerContainer redisContainer(LettuceConnectionFactory f, RedisKeyListener l) {
        RedisMessageListenerContainer c = new RedisMessageListenerContainer();
        c.setConnectionFactory(f);
        return c;
    }

    @Bean
    public ConfigCenterHealthEndpoint configCenterHealthEndpoint(ConfigContext ctx) {
        return new ConfigCenterHealthEndpoint(ctx);
    }

    @PostConstruct
    public void init() {
        ctx.getBean(CekManager.class).init();
        ctx.getBean(ConfigChecker.class).check(ctx);
        ctx.getBean(ConfigInjector.class).inject(ctx);
        ctx.getBean(ConfigRefresher.class).syncAll();
    }
}