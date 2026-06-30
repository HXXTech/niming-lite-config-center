package study.niming.lite.config.center.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 管理后台 Redis 连接配置。
 * <p>
 * 维护两个连接工厂：
 * <ul>
 *   <li>{@code managerRedisConnectionFactory}：不绑定固定 DB，由 {@link MultiDbRedisManager}
 *       在运行时动态 SELECT 切换，用于业务配置的读写。</li>
 *   <li>{@code managerSystemRedisConnectionFactory}：固定连接 DB0（系统保留库），
 *       用于读写应用准入记录（{@code config-center:app:*}）和注册记录（{@code config-center:registry:*}）。</li>
 * </ul>
 * <p>
 * 支持两种连接模式（通过 {@code niming.lite.config.center.redis-mode} 配置）：
 * <ul>
 *   <li>{@code standalone}（默认）：单机或主从模式，使用 host + port 直连。</li>
 *   <li>{@code sentinel}：哨兵模式，通过 sentinel 节点自动发现主节点。</li>
 * </ul>
 *
 * @author sanyecao
 */
@Configuration
public class RedisConfig {

    private final ManagerProperties properties;

    public RedisConfig(ManagerProperties properties) {
        this.properties = properties;
    }

    // ── 业务 DB 连接（动态切换）──────────────────────────────────────────────

    @Bean
    public RedisConnectionFactory managerRedisConnectionFactory() {
        LettuceConnectionFactory factory = "sentinel".equalsIgnoreCase(properties.getRedisMode())
                ? buildSentinelFactory(0)
                : buildStandaloneFactory(0);
        // 允许同一连接上执行 SELECT 切换 DB
        factory.setShareNativeConnection(false);
        return factory;
    }

    @Bean
    public StringRedisTemplate managerRedisTemplate(RedisConnectionFactory managerRedisConnectionFactory) {
        return new StringRedisTemplate(managerRedisConnectionFactory);
    }

    @Bean
    public MultiDbRedisManager multiDbRedisManager(StringRedisTemplate managerRedisTemplate) {
        // 将 envDbMapping 中所有 DB 自动合并进 scanDbs，避免手动配置遗漏
        java.util.LinkedHashSet<Integer> merged = new java.util.LinkedHashSet<>(properties.getScanDbs());
        if (properties.getEnvDbMapping() != null) {
            properties.getEnvDbMapping().values().forEach(dbs -> {
                if (dbs != null) {
                    merged.addAll(dbs);
                }
            });
        }
        java.util.List<Integer> finalScanDbs = new java.util.ArrayList<>(merged);
        java.util.Collections.sort(finalScanDbs);
        return new MultiDbRedisManager(managerRedisTemplate, finalScanDbs);
    }

    // ── DB0 系统保留库连接 ────────────────────────────────────────────────────

    /**
     * 固定连接 DB0（系统保留库）的连接工厂。
     * <p>
     * 专用于读写应用准入记录（{@code config-center:app:*}）和
     * 注册记录（{@code config-center:registry:*}）。
     */
    @Bean
    public RedisConnectionFactory managerSystemRedisConnectionFactory() {
        LettuceConnectionFactory factory = "sentinel".equalsIgnoreCase(properties.getRedisMode())
                ? buildSentinelFactory(0)
                : buildStandaloneFactory(0);
        factory.setShareNativeConnection(false);
        return factory;
    }

    @Bean
    public StringRedisTemplate managerSystemRedisTemplate(
            @Qualifier("managerSystemRedisConnectionFactory") RedisConnectionFactory managerSystemRedisConnectionFactory) {
        return new StringRedisTemplate(managerSystemRedisConnectionFactory);
    }

    // ── 应用准入管理服务 ──────────────────────────────────────────────────────

    @Bean
    public AppAdminService appAdminService(
            @Qualifier("managerSystemRedisTemplate") StringRedisTemplate managerSystemRedisTemplate) {
        return new AppAdminService(managerSystemRedisTemplate, new ObjectMapper(),
                properties.getNamespaceRootKeyDir(), properties);
    }

    // ── Namespace 注册表（DB0 驱动）───────────────────────────────────────────

    @Bean
    public NamespaceRegistry namespaceRegistry(AppAdminService appAdminService) {
        NamespaceRegistry registry = new NamespaceRegistry(appAdminService);
        registry.refresh();
        appAdminService.setNamespaceRegistry(registry);
        return registry;
    }

    @Bean
    public StartupNamespaceDiscovery startupNamespaceDiscovery(
            MultiDbRedisManager multiDbRedisManager,
            NamespaceRegistry namespaceRegistry) {
        StartupNamespaceDiscovery discovery = new StartupNamespaceDiscovery(
                multiDbRedisManager, namespaceRegistry);
        discovery.discover();
        return discovery;
    }

    // ── 私有工厂构建方法 ──────────────────────────────────────────────────────

    /**
     * 构建单机/主从模式连接工厂。
     *
     * @param database 初始 DB 编号（sentinel 模式下由哨兵自动路由，此参数仅用于 standalone）
     */
    private LettuceConnectionFactory buildStandaloneFactory(int database) {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration();
        config.setHostName(properties.getRedisHost());
        config.setPort(properties.getRedisPort());
        config.setDatabase(database);
        if (properties.getRedisPassword() != null && !properties.getRedisPassword().isEmpty()) {
            config.setPassword(properties.getRedisPassword());
        }
        if (properties.getRedisUsername() != null && !properties.getRedisUsername().isEmpty()) {
            config.setUsername(properties.getRedisUsername());
        }
        return new LettuceConnectionFactory(config);
    }

    /**
     * 构建哨兵模式连接工厂。
     * <p>
     * 哨兵节点通过 {@code niming.lite.config.center.redis-sentinel-nodes} 配置，
     * 格式为逗号分隔的 {@code host:port} 列表，例如：
     * <pre>
     * redis-sentinel-nodes: 192.168.1.10:26379,192.168.1.11:26379,192.168.1.12:26379
     * </pre>
     *
     * @param database 初始 DB 编号
     */
    private LettuceConnectionFactory buildSentinelFactory(int database) {
        RedisSentinelConfiguration config = new RedisSentinelConfiguration();
        config.setMaster(properties.getRedisSentinelMaster());
        config.setDatabase(database);
        if (properties.getRedisPassword() != null && !properties.getRedisPassword().isEmpty()) {
            config.setPassword(properties.getRedisPassword());
        }
        String nodes = properties.getRedisSentinelNodes();
        if (nodes != null && !nodes.trim().isEmpty()) {
            for (String node : nodes.split(",")) {
                String[] parts = node.trim().split(":");
                if (parts.length == 2) {
                    config.sentinel(parts[0].trim(), Integer.parseInt(parts[1].trim()));
                }
            }
        }
        return new LettuceConnectionFactory(config);
    }
}
