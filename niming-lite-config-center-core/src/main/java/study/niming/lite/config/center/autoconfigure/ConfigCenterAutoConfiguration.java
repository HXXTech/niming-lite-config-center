package study.niming.lite.config.center.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import study.niming.lite.config.center.api.ConfigContext;
import study.niming.lite.config.center.api.ConfigPersistent;
import study.niming.lite.config.center.core.*;
import study.niming.lite.config.center.security.CekManager;
import study.niming.lite.config.center.security.SecureConfigLoader;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 配置中心自动装配类。
 * <p>
 * 通过 {@code spring.factories} 自动加载，无需业务方手动引入。
 * 可通过 {@code niming.lite.config.center.enabled=false} 禁用。
 * <p>
 * 初始化时机：监听 {@link ContextRefreshedEvent}，确保在所有 Bean 完全初始化后
 * 再执行全量注入和校验，避免 {@code @PostConstruct} 过早触发导致依赖未就绪的问题。
 */
@Configuration
@EnableConfigurationProperties(ConfigCenterProperties.class)
@ConditionalOnProperty(prefix = "niming.lite.config.center", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ConfigCenterAutoConfiguration
        implements ApplicationListener<ContextRefreshedEvent>, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ConfigCenterAutoConfiguration.class);

    /**
     * 防止 ContextRefreshedEvent 在父子容器场景下被触发多次。
     */
    private final AtomicBoolean initialized = new AtomicBoolean(false);

    @Autowired
    private ConfigCenterProperties properties;

    @Autowired
    private ApplicationContext applicationContext;

    // ── Redis 连接 ────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean(name = "configCenterRedisConnectionFactory")
    public RedisConnectionFactory configCenterRedisConnectionFactory() {
        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();
        redisConfig.setHostName(properties.getRedisHost());
        redisConfig.setPort(properties.getRedisPort());
        redisConfig.setDatabase(properties.resolveRedisDb());

        // 密码通过 char[] 传入，建立连接后清零
        String password = properties.getRedisPasswordAsString();
        if (password != null && !password.isEmpty()) {
            redisConfig.setPassword(password);
        }

        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()))
                .build();

        LettuceConnectionFactory factory = new LettuceConnectionFactory(redisConfig, clientConfig);
        factory.afterPropertiesSet();

        // 建立连接后清零密码
        properties.wipePassword();
        log.info("配置中心 Redis 连接已建立: {}:{}, DB={}",
                properties.getRedisHost(), properties.getRedisPort(), properties.resolveRedisDb());
        return factory;
    }

    @Bean
    @ConditionalOnMissingBean(name = "configCenterRedisTemplate")
    public StringRedisTemplate configCenterRedisTemplate(
            @Qualifier("configCenterRedisConnectionFactory") RedisConnectionFactory configCenterRedisConnectionFactory) {
        return new StringRedisTemplate(configCenterRedisConnectionFactory);
    }

    // ── 安全模块 ──────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean(name = "configCenterCekStore")
    public RedisCekStore configCenterCekStore(
            @Qualifier("configCenterRedisTemplate") StringRedisTemplate configCenterRedisTemplate) {
        return new RedisCekStore(configCenterRedisTemplate);
    }

    @Bean
    @ConditionalOnMissingBean
    public CekManager cekManager(@Qualifier("configCenterCekStore") RedisCekStore configCenterCekStore) {
        CekManager manager = new CekManager(
                configCenterCekStore,
                properties.getNamespace(),
                properties.getCek().getCurrentVersion());
        manager.initIfAbsent();
        return manager;
    }

    @Bean
    @ConditionalOnMissingBean
    public SecureConfigLoader secureConfigLoader(CekManager cekManager) {
        return new SecureConfigLoader(cekManager);
    }

    // ── 持久化链 ──────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    public LocalYamlPersistent localYamlPersistent() {
        String cacheDir = System.getProperty("user.home") + "/.niming-lite-config-center/cache";
        return new LocalYamlPersistent(cacheDir);
    }

    // ── 核心组件 ──────────────────────────────────────────────────────────────

    /**
     * 配置中心共享 ObjectMapper 单例。
     * <p>
     * {@link ConfigInjector}、{@link ConfigRefresher} 共用同一实例，
     * 避免多处 {@code new ObjectMapper()} 带来的重复初始化开销，
     * 同时保证序列化/反序列化配置全局一致。
     */
    @Bean(name = "configCenterObjectMapper")
    @ConditionalOnMissingBean(name = "configCenterObjectMapper")
    public ObjectMapper configCenterObjectMapper() {
        return new ObjectMapper();
    }

    @Bean
    @ConditionalOnMissingBean
    public ConfigContext configContext(@Qualifier("configCenterRedisTemplate") StringRedisTemplate configCenterRedisTemplate,
                                      List<ConfigPersistent> persistentList,
                                      SecureConfigLoader secureConfigLoader) {
        // 按 order 排序持久化链
        List<ConfigPersistent> sortedChain = persistentList.stream()
                .sorted(Comparator.comparingInt(ConfigPersistent::order))
                .collect(Collectors.toList());
        return new ConfigContextImpl(
                configCenterRedisTemplate, sortedChain, secureConfigLoader, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConfigInjector configInjector(ConfigContext configContext,
                                         SecureConfigLoader secureConfigLoader,
                                         @Qualifier("configCenterObjectMapper") ObjectMapper configCenterObjectMapper) {
        return new ConfigInjector(configContext, secureConfigLoader, configCenterObjectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConfigChecker configChecker(ConfigContext configContext,
                                       ConfigInjector configInjector) {
        return new ConfigChecker(applicationContext, configContext, configInjector);
    }

    @Bean
    @ConditionalOnMissingBean
    public static EagerValueBeanPostProcessor eagerValueBeanPostProcessor() {
        // BeanPostProcessor 在 Spring 容器早期初始化，此时普通 Bean 尚未就绪，
        // 不能在工厂方法参数中注入 configCenterObjectMapper。
        // ObjectMapper 通过 @Autowired(required=false) setter 延迟注入：
        // 若容器后续能注入则共享单例，否则 EagerValueBeanPostProcessor 内部降级 new ObjectMapper()。
        return new EagerValueBeanPostProcessor();
    }

    @Bean
    @ConditionalOnMissingBean
    public BeanConfigIndex beanConfigIndex() {
        return new BeanConfigIndex();
    }

    @Bean
    @ConditionalOnMissingBean
    public ConfigRefresher configRefresher(ConfigContext configContext,
                                           ConfigInjector configInjector,
                                           BeanConfigIndex beanConfigIndex,
                                           @Qualifier("configCenterObjectMapper") ObjectMapper configCenterObjectMapper) {
        return new ConfigRefresher(configContext, configInjector, properties, beanConfigIndex, configCenterObjectMapper);
    }

    // ── 动态刷新 ──────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            @Qualifier("configCenterRedisConnectionFactory") RedisConnectionFactory configCenterRedisConnectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(configCenterRedisConnectionFactory);
        return container;
    }

    @Bean
    @ConditionalOnMissingBean
    public RedisKeyListener redisKeyListener(ConfigRefresher configRefresher,
                                              RedisMessageListenerContainer redisMessageListenerContainer) {
        RedisKeyListener listener = new RedisKeyListener(
                configRefresher, properties, redisMessageListenerContainer);
        listener.start();
        return listener;
    }

    @Bean
    @ConditionalOnMissingBean
    public SyncTask syncTask(ConfigRefresher configRefresher) {
        return new SyncTask(configRefresher);
    }

    @Bean
    @ConditionalOnMissingBean(name = "configCenterTaskScheduler")
    public TaskScheduler configCenterTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("niming-lite-config-center-sync-");
        scheduler.initialize();
        return scheduler;
    }

    // ── 启动初始化 ────────────────────────────────────────────────────────────

    /**
     * 监听 {@link ContextRefreshedEvent}，在所有 Bean 完全初始化后执行配置注入和校验。
     * <p>
     * 相比 {@code @PostConstruct}，此时机保证：
     * <ul>
     *   <li>所有 Bean 的依赖均已注入完毕，不会出现注入到半初始化 Bean 的问题</li>
     *   <li>使用 {@link AtomicBoolean} 防止父子容器场景下重复初始化</li>
     * </ul>
     */
    @Override
    public void onApplicationEvent(ContextRefreshedEvent event) {
        // 只在当前 ApplicationContext 刷新时执行，防止父子容器重复触发
        if (event.getApplicationContext() != applicationContext) {
            return;
        }
        // CAS 保证只初始化一次
        if (!initialized.compareAndSet(false, true)) {
            return;
        }

        // 前置校验：namespace 不能为空
        validateNamespace();

        log.info("配置中心初始化，namespace={}, env={}, clusterMode={}",
                properties.getNamespace(), properties.getEnv(), properties.isClusterMode());

        // 构建索引，同时返回含 @ConfigValue 注解的 Bean 列表，避免后续二次全量扫描
        BeanConfigIndex index = applicationContext.getBean(BeanConfigIndex.class);
        List<Object> annotatedBeans = index.build(applicationContext);

        // 仅对有注解的 Bean 执行注入，无需再遍历全量 Bean
        ConfigInjector injector = applicationContext.getBean(ConfigInjector.class);
        annotatedBeans.forEach(injector::inject);

        // 字段注入完成后，触发所有 Holder 首次 rebuild，完成持有对象的初始构建
        index.getHolderBeans().forEach(holder -> {
            try {
                holder.rebuild();
                log.debug("Holder 首次 rebuild 完成: {}", holder.getClass().getSimpleName());
            } catch (Exception e) {
                log.error("Holder 首次 rebuild 失败: {}", holder.getClass().getSimpleName(), e);
            }
        });

        // 启动校验
        applicationContext.getBean(ConfigChecker.class).check();

        // 启动定时同步
        TaskScheduler scheduler = applicationContext.getBean("configCenterTaskScheduler", TaskScheduler.class);
        SyncTask syncTask = applicationContext.getBean(SyncTask.class);
        long intervalMs = (long) properties.getSyncIntervalSeconds() * 1000;
        scheduler.scheduleWithFixedDelay(syncTask::sync, intervalMs);

        log.info("配置中心启动完成，定时同步间隔: {}s", properties.getSyncIntervalSeconds());
    }

    /**
     * 校验 namespace 配置，为空时快速失败，给出明确错误信息。
     * <p>
     * namespace 为空会导致所有 Redis Key 变为 {@code "null:key"} 格式，
     * 配置全部读不到且无任何报错，排查极其困难。
     */
    private void validateNamespace() {
        String namespace = properties.getNamespace();
        if (namespace == null || namespace.trim().isEmpty()) {
            throw new IllegalStateException(
                    "配置中心初始化失败：niming.lite.config.center.namespace 未配置。"
                    + "请在 application.yml 中设置 niming.lite.config.center.namespace 或 spring.application.name。");
        }
        if ("null".equalsIgnoreCase(namespace.trim())) {
            throw new IllegalStateException(
                    "配置中心初始化失败：niming.lite.config.center.namespace 值为字符串 'null'，"
                    + "请检查 spring.application.name 是否正确配置。");
        }
    }

    @Override
    public void destroy() {
        log.info("配置中心关闭，释放后台线程资源");
        // 用 try-catch 包裹每个 getBean，防止容器未完整初始化时（如 validateNamespace 失败）
        // 抛出 NoSuchBeanDefinitionException，掩盖真正的启动失败原因
        try {
            ConfigContext ctx = applicationContext.getBean(ConfigContext.class);
            if (ctx instanceof ConfigContextImpl) {
                ((ConfigContextImpl) ctx).shutdown();
            }
        } catch (Exception e) {
            log.debug("关闭 ConfigContext 时出现异常（容器可能未完整初始化）: {}", e.getMessage());
        }
        try {
            applicationContext.getBean(ConfigRefresher.class).shutdown();
        } catch (Exception e) {
            log.debug("关闭 ConfigRefresher 时出现异常（容器可能未完整初始化）: {}", e.getMessage());
        }
    }
}
