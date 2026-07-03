package niming.lite.config.center.autoconfigure;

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
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import niming.lite.config.center.api.ConfigContext;
import niming.lite.config.center.common.Constants;
import niming.lite.config.center.core.ConfigContextImpl;
import niming.lite.config.center.api.ConfigPersistent;
import niming.lite.config.center.core.*;
import niming.lite.config.center.security.CekManager;
import niming.lite.config.center.security.SecureConfigLoader;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
 *
 * @author sanyecao
 */
@Configuration
@EnableConfigurationProperties(ConfigCenterProperties.class)
@ConditionalOnProperty(prefix = "niming.lite.config.center", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ConfigCenterAutoConfiguration
        implements ApplicationListener<ContextRefreshedEvent>, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ConfigCenterAutoConfiguration.class);

    private static final String REDIS_MODE_SENTINEL = "sentinel";
    private static final String STATUS_DISABLED = "disabled";
    private static final String NULL_STRING = "null";

    /**
     * 防止 ContextRefreshedEvent 在父子容器场景下被触发多次。
     */
    private final AtomicBoolean initialized = new AtomicBoolean(false);

    @Autowired
    private ConfigCenterProperties properties;

    @Autowired
    private ApplicationContext applicationContext;

    // ── Redis 连接（业务 DB）─────────────────────────────────────────────────

    /**
     * 建立业务 DB 连接工厂（方案 B：两步建立连接）。
     * <p>
     * <b>第一步</b>：先连 DB0（系统保留库），读取管理端写入的
     * {@code config-center:env-db-mapping} Key，查询当前 env 对应的 DB 编号。
     * <p>
     * <b>第二步</b>：用查询到的 DB 编号建立业务连接工厂。
     * <p>
     * 支持 {@code standalone}（含主从）和 {@code sentinel} 两种连接模式，
     * 通过 {@code niming.lite.config.center.redis-mode} 配置项切换。
     *
     * @throws IllegalStateException 若 DB0 中找不到当前 env 的映射，或映射到了 DB0（系统保留库）
     */
    @Bean
    @ConditionalOnMissingBean(name = "configCenterRedisConnectionFactory")
    public RedisConnectionFactory configCenterRedisConnectionFactory(
            @Qualifier("configCenterSystemRedisConnectionFactory") RedisConnectionFactory configCenterSystemRedisConnectionFactory,
            @Qualifier("configCenterObjectMapper") ObjectMapper configCenterObjectMapper) {

        int businessDb;
        try {
            businessDb = resolveDbFromSystemRedis(configCenterSystemRedisConnectionFactory, configCenterObjectMapper);
        } catch (RuntimeException e) {
            // 准入校验失败时立即清零密码，避免密码 char[] 在堆中长期驻留
            properties.wipePassword();
            throw e;
        }

        String username = properties.getRedisUsername();
        String password = properties.getRedisPasswordAsString();

        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()))
                .build();

        LettuceConnectionFactory factory;
        try {
            if (REDIS_MODE_SENTINEL.equalsIgnoreCase(properties.getRedisMode())) {
                factory = new LettuceConnectionFactory(
                        buildSentinelConfig(properties.getRedisSentinelMaster(),
                                properties.getRedisSentinelNodes(), businessDb, username, password),
                        clientConfig);
            } else {
                RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();
                redisConfig.setHostName(properties.getRedisHost());
                redisConfig.setPort(properties.getRedisPort());
                redisConfig.setDatabase(businessDb);
                if (username != null && !username.isEmpty()) {
                    redisConfig.setUsername(username);
                }
                if (password != null && !password.isEmpty()) {
                    redisConfig.setPassword(password);
                }
                factory = new LettuceConnectionFactory(redisConfig, clientConfig);
            }
            factory.afterPropertiesSet();
        } finally {
            // 无论连接建立成功还是失败，均立即清零密码，减少密码在堆中的暴露时间
            properties.wipePassword();
        }

        log.info("配置中心 Redis 连接已建立: mode={}, env={}, DB={}",
                properties.getRedisMode(), properties.getEnv(), businessDb);
        return factory;
    }

    /**
     * 从 DB0（系统保留库）读取当前应用的准入记录，按 namespace+env 匹配条目取 {@code assignedDb}。
     * <p>
     * 准入记录 Key 格式：{@code config-center:app:{namespace}}，存储为 JSON 数组，
     * 每个元素对应一个 env 条目：{env, assignedDb, status, createdAt, remark}。
     * <p>
     * 找不到匹配的 env 条目（未注册、env 不符、status=disabled）时直接快速失败，
     * 不做任何降级，防止应用连错 DB。
     * <p>
     * 此方法同时完成准入校验（status、assignedDb 合法性），
     * 调用方无需再单独执行准入校验。
     *
     * @param systemFactory DB0 连接工厂
     * @param mapper        配置中心共享 ObjectMapper，由调用方通过方法参数注入，
     *                      避免在方法内部通过 {@code applicationContext.getBean} 查找，
     *                      消除冗余的 {@code containsBean} 判断
     * @return 当前应用在当前 env 下分配的业务 DB 编号
     * @throws IllegalStateException 准入记录不存在、env 未注册、已禁用、assignedDb 为 DB0 时
     */
    private int resolveDbFromSystemRedis(RedisConnectionFactory systemFactory, ObjectMapper mapper) {
        String namespace = properties.getNamespace();
        String env       = properties.getEnv();
        String appKey    = "config-center:app:" + namespace;

        StringRedisTemplate systemTemplate = new StringRedisTemplate(systemFactory);
        systemTemplate.afterPropertiesSet();

        String json;
        try {
            json = systemTemplate.opsForValue().get(appKey);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "配置中心初始化失败：连接 DB0 读取应用准入记录时出错。"
                    + "请确认 Redis 连接配置正确且管理端已启动。原因: " + e.getMessage());
        }

        if (json == null || json.trim().isEmpty()) {
            throw new IllegalStateException(
                    "配置中心初始化失败：应用 '" + namespace + "' 尚未在配置中心注册"
                    + "（DB0 中未找到 Key=" + appKey + "）。请联系管理员在管理后台完成注册后再启动。");
        }

        try {
            List<Map<String, Object>> entries =
                    mapper.readValue(json,
                        new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});

            // 按 namespace+env 精确匹配条目
            Map<String, Object> matched = null;
            for (Map<String, Object> entry : entries) {
                if (env.equalsIgnoreCase(String.valueOf(entry.getOrDefault("env", "")))) {
                    matched = entry;
                    break;
                }
            }

            if (matched == null) {
                throw new IllegalStateException(
                        "配置中心初始化失败：应用 '" + namespace + "' 未注册环境 '" + env + "'。"
                        + "请联系管理员在管理后台为该应用注册此环境后再启动。");
            }

            // 校验状态
            String status = String.valueOf(matched.getOrDefault("status", "active"));
            if (STATUS_DISABLED.equalsIgnoreCase(status)) {
                throw new IllegalStateException(
                        "配置中心初始化失败：应用 '" + namespace + "' 在环境 '" + env + "' 的准入已被禁用。"
                        + "请联系管理员启用后再启动。");
            }

            // 读取 assignedDb
            Object dbObj = matched.get("assignedDb");
            if (dbObj == null) {
                throw new IllegalStateException(
                        "配置中心初始化失败：应用 '" + namespace + "' 环境 '" + env + "' 的准入记录中缺少 assignedDb 字段。"
                        + "请联系管理员重新注册该应用。");
            }
            int db = ((Number) dbObj).intValue();
            if (db == ConfigCenterProperties.SYSTEM_DB) {
                throw new IllegalStateException(
                        "配置中心初始化失败：应用 '" + namespace + "' 环境 '" + env + "' 的 assignedDb 为 DB0（系统保留库），"
                        + "业务应用不得使用 DB0。请联系管理员修正注册信息。");
            }
            log.info("准入校验通过，namespace={}, env={} -> DB{}", namespace, env, db);
            return db;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "配置中心初始化失败：解析应用准入记录时出错，namespace='" + namespace
                    + "', env='" + env + "'。原因: " + e.getMessage());
        }
    }

    @Bean
    @ConditionalOnMissingBean(name = "configCenterRedisTemplate")
    public StringRedisTemplate configCenterRedisTemplate(
            @Qualifier("configCenterRedisConnectionFactory") RedisConnectionFactory configCenterRedisConnectionFactory) {
        return new StringRedisTemplate(configCenterRedisConnectionFactory);
    }

    // ── Redis 连接（DB0 系统保留库）──────────────────────────────────────────

    /**
     * 连接 DB0（系统保留库）的连接工厂。
     * <p>
     * 用于：
     * <ul>
     *   <li>启动时从 DB0 读取 env-db-mapping，解析业务 DB 编号（{@link #resolveDbFromSystemRedis}）</li>
     *   <li>应用注册记录的读写（{@link AppRegistryService}）</li>
     *   <li>应用准入记录的校验（{@link #validateAppRegistration()}）</li>
     * </ul>
     * 与业务 DB 的连接工厂完全独立，互不干扰。
     * 此 Bean 必须在 {@code configCenterRedisConnectionFactory} 之前初始化，
     * Spring 通过方法参数注入自动保证顺序。
     */
    @Bean
    @ConditionalOnMissingBean(name = "configCenterSystemRedisConnectionFactory")
    public RedisConnectionFactory configCenterSystemRedisConnectionFactory() {
        // 系统连接工厂先于业务连接工厂创建，此时 wipePassword 尚未调用，可安全读取密码。
        // wipePassword 在业务连接工厂（configCenterRedisConnectionFactory）建立后调用。
        String username = properties.getRedisUsername();
        String password = properties.getRedisPasswordAsString();


        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()))
                .build();

        LettuceConnectionFactory factory;
        if (REDIS_MODE_SENTINEL.equalsIgnoreCase(properties.getRedisMode())) {
            factory = new LettuceConnectionFactory(
                    buildSentinelConfig(properties.getRedisSentinelMaster(),
                            properties.getRedisSentinelNodes(), ConfigCenterProperties.SYSTEM_DB, username, password),
                    clientConfig);
        } else {
            RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();
            redisConfig.setHostName(properties.getRedisHost());
            redisConfig.setPort(properties.getRedisPort());
            redisConfig.setDatabase(ConfigCenterProperties.SYSTEM_DB);
            if (username != null && !username.isEmpty()) {
                redisConfig.setUsername(username);
            }
            if (password != null && !password.isEmpty()) {
                redisConfig.setPassword(password);
            }
            factory = new LettuceConnectionFactory(redisConfig, clientConfig);
        }
        factory.afterPropertiesSet();
        log.info("配置中心系统库 Redis 连接已建立: mode={}, DB={}（系统保留库）",
                properties.getRedisMode(), ConfigCenterProperties.SYSTEM_DB);
        return factory;
    }

    /**
     * 构建 Sentinel 连接配置。
     *
     * @param master        Sentinel 主节点名称
     * @param sentinelNodes 逗号分隔的 Sentinel 节点列表，格式为 {@code host:port}
     * @param database      目标 DB 编号
     * @param username      Redis 用户名（Redis 6+ ACL，空则不设置）
     * @param password      Redis 密码（可为 null）
     */
    private static RedisSentinelConfiguration buildSentinelConfig(
            String master, String sentinelNodes, int database, String username, String password) {
        RedisSentinelConfiguration config = new RedisSentinelConfiguration();
        config.setMaster(master);
        config.setDatabase(database);
        if (username != null && !username.isEmpty()) {
            config.setUsername(username);
        }
        if (password != null && !password.isEmpty()) {
            config.setPassword(password);
        }
        for (String node : sentinelNodes.split(",")) {
            String trimmed = node.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int colonIdx = trimmed.lastIndexOf(':');
            if (colonIdx < 0) {
                throw new IllegalArgumentException("Sentinel 节点格式错误（应为 host:port）: " + trimmed);
            }
            String host = trimmed.substring(0, colonIdx);
            int port = Integer.parseInt(trimmed.substring(colonIdx + 1));
            config.sentinel(host, port);
        }
        return config;
    }

    @Bean
    @ConditionalOnMissingBean(name = "configCenterSystemRedisTemplate")
    public StringRedisTemplate configCenterSystemRedisTemplate(
            @Qualifier("configCenterSystemRedisConnectionFactory") RedisConnectionFactory configCenterSystemRedisConnectionFactory) {
        return new StringRedisTemplate(configCenterSystemRedisConnectionFactory);
    }

    // ── 安全模块 ──────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean(name = "configCenterCekStore")
    public RegistrationCekStore configCenterCekStore(
            @Qualifier("configCenterSystemRedisTemplate") StringRedisTemplate configCenterSystemRedisTemplate,
            @Qualifier("configCenterObjectMapper") ObjectMapper configCenterObjectMapper,
            @Qualifier("configCenterRedisConnectionFactory") RedisConnectionFactory configCenterRedisConnectionFactory) {
        if (!(configCenterRedisConnectionFactory instanceof LettuceConnectionFactory)) {
            throw new IllegalStateException(
                    "配置中心初始化失败：不支持的 RedisConnectionFactory 类型 ["
                    + configCenterRedisConnectionFactory.getClass().getName()
                    + "]，无法获取业务 DB 编号。当前仅支持 LettuceConnectionFactory。");
        }
        int businessDb = ((LettuceConnectionFactory) configCenterRedisConnectionFactory).getDatabase();
        return new RegistrationCekStore(configCenterSystemRedisTemplate,
                configCenterObjectMapper, properties.getNamespace(), businessDb);
    }

    @Bean
    @ConditionalOnMissingBean
    public CekManager cekManager(@Qualifier("configCenterCekStore") RegistrationCekStore configCenterCekStore) {
        // 客户端只读：不调用 initIfAbsent()。
        // CEK 的生成与初始化是管理端（ConfigController）的职责，
        // 客户端 Redis 账号仅有 read 权限，执行 SETNX 写操作会被 ACL 拒绝导致启动失败。
        // 若 CEK 不存在，说明管理端尚未完成初始化，解密时会通过 getCek() 返回 null 并报错，
        // 给出明确的错误信息，而不是由客户端自行生成一个与管理端不一致的 CEK。
        return new CekManager(
                configCenterCekStore,
                properties.getNamespace(),
                properties.getCek().getCurrentVersion());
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
        String localCacheDir = (properties.getLocalCacheDir() != null && !properties.getLocalCacheDir().trim().isEmpty())
                ? properties.getLocalCacheDir()
                : Constants.getDefaultLocalCacheDir();
        return new LocalYamlPersistent(localCacheDir);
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
    public ConfigRefresher configRefresher(ConfigContextImpl configContext,
                                           ConfigInjector configInjector,
                                           BeanConfigIndex beanConfigIndex,
                                           @Qualifier("configCenterObjectMapper") ObjectMapper configCenterObjectMapper) {
        // StaticConfigIndex 由 BeanConfigIndex 内部管理，通过 getStaticConfigIndex() 获取
        return new ConfigRefresher(configContext, configInjector, properties,
                beanConfigIndex, beanConfigIndex.getStaticConfigIndex(), configCenterObjectMapper);
    }

    // ── 应用注册 ──────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "niming.lite.config.center.registry", name = "enabled", havingValue = "true", matchIfMissing = true)
    public AppRegistryService appRegistryService(
            @Qualifier("configCenterSystemRedisTemplate") StringRedisTemplate configCenterSystemRedisTemplate,
            @Qualifier("configCenterObjectMapper") ObjectMapper configCenterObjectMapper) {
        // 注册记录固定写入 DB0（系统保留库），使用 systemRedisTemplate
        return new AppRegistryService(configCenterSystemRedisTemplate, properties, configCenterObjectMapper);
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
                                              RedisMessageListenerContainer redisMessageListenerContainer,
                                              @Qualifier("configCenterRedisConnectionFactory") RedisConnectionFactory configCenterRedisConnectionFactory) {
        // 从业务连接工厂中取出实际使用的 DB 编号（方案 B 下由 resolveDbFromSystemRedis 动态解析）。
        // 必须精确获取 DB 编号，Keyspace 通知的订阅频道格式为 "__keyevent@{db}__:set"，
        // DB 编号错误会导致订阅到错误的 DB，配置变更通知完全失效。
        // 若将来替换为非 Lettuce 实现，此处会快速失败，提示开发者适配新的获取方式，
        // 而非静默回退为 DB0（系统保留库），产生难以排查的运行时问题。
        if (!(configCenterRedisConnectionFactory instanceof LettuceConnectionFactory)) {
            throw new IllegalStateException(
                    "配置中心初始化失败：不支持的 RedisConnectionFactory 类型 ["
                    + configCenterRedisConnectionFactory.getClass().getName()
                    + "]，无法获取业务 DB 编号用于 Keyspace 通知订阅。"
                    + "当前仅支持 LettuceConnectionFactory，如需使用其他实现请自行扩展。");
        }
        int redisDb = ((LettuceConnectionFactory) configCenterRedisConnectionFactory).getDatabase();
        RedisKeyListener listener = new RedisKeyListener(
                configRefresher, properties, redisMessageListenerContainer, redisDb);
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
        // 注意：应用准入校验（status、assignedDb 合法性）已在 configCenterRedisConnectionFactory
        // Bean 初始化时由 resolveDbFromSystemRedis() 完成，此处无需重复校验。

        log.info("配置中心初始化，namespace={}, env={}, redisMode={}",
                properties.getNamespace(), properties.getEnv(), properties.getRedisMode());

        // 构建索引，同时返回含 @ConfigValue 注解的 Bean 列表，避免后续二次全量扫描
        BeanConfigIndex index = applicationContext.getBean(BeanConfigIndex.class);
        List<Object> annotatedBeans = index.build(applicationContext);

        // 仅对有注解的 Bean 执行实例字段注入，无需再遍历全量 Bean
        ConfigInjector injector = applicationContext.getBean(ConfigInjector.class);
        annotatedBeans.forEach(injector::inject);

        // static 字段属于类本身，与 Bean 实例无关，统一从索引中取出后注入。
        // 索引阶段已去重，每个 static 字段只注入一次，不会随多个 Bean 实例重复注入。
        index.getStaticConfigIndex().getAllBindings().forEach(injector::injectStatic);

        // 字段注入完成后，触发所有 Holder 首次 rebuild，完成持有对象的初始构建。
        // 任一 Holder 首次构建失败都应直接阻断启动，避免应用带着未初始化对象继续运行。
        List<String> failedHolders = new ArrayList<>();
        index.getHolderBeans().forEach(holder -> {
            try {
                holder.rebuild();
                log.debug("Holder 首次 rebuild 完成: {}", holder.getClass().getSimpleName());
            } catch (Exception e) {
                String holderName = holder.getClass().getSimpleName();
                String failureSummary = holderName + " -> " + rootCauseMessage(e);
                failedHolders.add(failureSummary);
                log.error("Holder 首次 rebuild 失败: {}", holderName, e);
            }
        });
        if (!failedHolders.isEmpty()) {
            throw new IllegalStateException("配置中心初始化失败：以下 Holder 首次 rebuild 失败: "
                    + String.join(", ", failedHolders));
        }

        // 启动校验
        applicationContext.getBean(ConfigChecker.class).check();

        // 启动定时同步
        TaskScheduler scheduler = applicationContext.getBean("configCenterTaskScheduler", TaskScheduler.class);
        SyncTask syncTask = applicationContext.getBean(SyncTask.class);
        long intervalMs = (long) properties.getSyncIntervalSeconds() * 1000;
        scheduler.scheduleWithFixedDelay(syncTask::sync, intervalMs);

        // 启动应用注册（可选，registry.enabled=false 时 Bean 不存在）
        try {
            AppRegistryService registryService = applicationContext.getBean(AppRegistryService.class);
            registryService.start();
        } catch (org.springframework.beans.factory.NoSuchBeanDefinitionException ignored) {
            log.info("配置中心应用注册功能已关闭（niming.lite.config.center.registry.enabled=false），"
                    + "管理后台将无法感知该实例在线状态。"
                    + "如需在管理后台可见，请移除该配置项或将其设为 true，并确保 Redis 账号具有 DB0 写权限。");
        }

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
        if (NULL_STRING.equalsIgnoreCase(namespace.trim())) {
            throw new IllegalStateException(
                    "配置中心初始化失败：niming.lite.config.center.namespace 值为字符串 'null'，"
                    + "请检查 spring.application.name 是否正确配置。");
        }
    }

    private String rootCauseMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return current.getClass().getSimpleName();
        }
        return current.getClass().getSimpleName() + ": " + message;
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
        try {
            applicationContext.getBean(AppRegistryService.class).stop();
        } catch (Exception e) {
            log.debug("关闭 AppRegistryService 时出现异常（容器可能未完整初始化）: {}", e.getMessage());
        }
    }
}
