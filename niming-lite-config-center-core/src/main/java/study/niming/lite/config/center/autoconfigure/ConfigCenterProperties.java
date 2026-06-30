package study.niming.lite.config.center.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 配置中心属性配置类。
 * <p>
 * 对应 application.yml 中 {@code niming.lite.config.center} 前缀的配置项。
 * <p>
 * <b>DB 解析机制（方案 B）</b>：
 * 业务系统只需声明自己的 {@link #env}，无需配置 env-db-mapping。
 * Starter 启动时先连 Redis DB0（系统保留库），读取管理端写入的
 * {@code config-center:env-db-mapping} Key，查询当前 env 对应的 DB 编号，
 * 再建立业务 DB 连接。DB 分配由管理端集中维护，对业务开发者完全透明。
 *
 * @author sanyecao
 */
@ConfigurationProperties(prefix = "niming.lite.config.center")
public class ConfigCenterProperties {

    // ── Redis 连接 ──────────────────────────────────────────

    @SuppressWarnings("PMD.AvoidUsingHardCodedIP")
    private String redisHost = "127.0.0.1";
    private int redisPort = 6379;
    /**
     * Redis 用户名（Redis 6+ ACL 认证）。
     * <p>
     * 留空时退化为无用户名的 {@code AUTH password} 模式，兼容旧版 Redis。
     * 通过环境变量注入，禁止明文写入配置文件。
     */
    private String redisUsername = "";
    /**
     * Redis 密码，通过环境变量注入，禁止明文写入配置文件。
     * <p>
     * 内部以 {@code char[]} 存储，避免 {@code String} 在 JVM 堆中长期驻留，
     * 可被 heap dump 读取。{@link #wipePassword()} 会将数组内容清零。
     */
    private char[] redisPassword;

    /**
     * Redis 连接模式：{@code standalone}（默认，含主从）或 {@code sentinel}。
     * <ul>
     *   <li>{@code standalone} — 直连单节点或主从架构的主节点，通过 redis-host/redis-port 指定</li>
     *   <li>{@code sentinel}   — 通过 Sentinel 自动发现主节点，需配置 redis-sentinel-master 和 redis-sentinel-nodes</li>
     * </ul>
     */
    private String redisMode = "standalone";

    /** Sentinel 模式下的主节点名称（对应 sentinel.conf 中的 sentinel monitor 名称） */
    private String redisSentinelMaster = "mymaster";

    /**
     * Sentinel 节点列表，逗号分隔，格式为 {@code host:port}。
     * 示例：{@code 127.0.0.1:26379,127.0.0.1:26380,127.0.0.1:26381}
     */
    private String redisSentinelNodes = "";

    // ── 系统保留库 ───────────────────────────────────────────

    /**
     * 系统保留 DB 编号（固定为 0，不可修改）。
     * <p>
     * DB0 专属于配置中心系统自身使用，存放：
     * <ul>
     *   <li>应用注册记录：{@code config-center:registry:*}</li>
     *   <li>应用准入记录：{@code config-center:app:*}</li>
     *   <li>env-db 映射表：{@code config-center:env-db-mapping}（由管理端写入）</li>
     * </ul>
     * 业务应用的 DB 不得使用此编号。
     */
    public static final int SYSTEM_DB = 0;

    /**
     * DB0 中存储 env-db-mapping 的 Key，与管理端 {@code EnvDbMappingPublisher} 保持一致。
     */
    public static final String ENV_DB_MAPPING_KEY = "config-center:env-db-mapping";

    // ── 隔离策略 ────────────────────────────────────────────

    /** 当前环境标识，用于从 DB0 查询对应 DB 编号 */
    private String env = "prod";

    /** 服务命名空间，默认取 spring.application.name */
    private String namespace;

    // ── 加载策略 ────────────────────────────────────────────

    /** 配置源加载顺序，逗号分隔 */
    private String loadOrder = "redis,local,custom";

    /** Redis 连接超时（ms），超时后降级至本地配置 */
    private int connectTimeoutMs = 3000;

    /** 定时全量同步间隔（秒） */
    private int syncIntervalSeconds = 30;

    /**
     * 全量同步线程池线程数。
     * <p>
     * 全量同步时所有字段并发提交到该线程池，线程数应根据业务方配置字段数量调整。
     * 默认 4，对于字段数较多的场景可适当增大。
     */
    private int syncThreads = 4;

    /**
     * {@link study.niming.lite.config.center.annotation.EagerValue} 优先加载超时（ms）。
     * 在 EnvironmentPostProcessor 阶段同步拉取配置时的 Redis 连接超时。
     * 超时后降级到本地缓存；若本地缓存也无值且无默认则启动失败。
     */
    private int eagerTimeoutMs = 5000;

    /**
     * 本地降级缓存目录的绝对路径。
     * <p>
     * 为 null 或空时使用默认值 {@code {user.home}/.niming-lite-config-center/cache}。
     * <pre>
     * niming.lite.config.center.local-cache-dir: /data/config-cache
     * </pre>
     */
    private String localCacheDir;

    // ── 应用注册 ────────────────────────────────────────────

    private Registry registry = new Registry();

    public static class Registry {
        /**
         * 是否启用应用自动注册，默认开启。
         * 设为 false 时 AppRegistryService Bean 不会被创建，管理后台将看不到该实例。
         */
        private boolean enabled = true;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    public Registry getRegistry() { return registry; }
    public void setRegistry(Registry registry) { this.registry = registry; }

    // ── CEK 版本 ────────────────────────────────────────────

    private Cek cek = new Cek();

    public static class Cek {
        /** 当前 CEK 版本号，轮换时更新 */
        private int currentVersion = 1;

        public int getCurrentVersion() { return currentVersion; }
        public void setCurrentVersion(int currentVersion) { this.currentVersion = currentVersion; }
    }

    // ── toString 脱敏 ────────────────────────────────────────

    @Override
    public String toString() {
        return "ConfigCenterProperties{"
                + "redisHost='" + redisHost + '\''
                + ", redisPort=" + redisPort
                + ", redisUsername='" + (redisUsername != null && !redisUsername.isEmpty() ? redisUsername : "(none)") + '\''
                + ", redisPassword='***'"
                + ", redisMode='" + redisMode + '\''
                + ", env='" + env + '\''
                + ", namespace='" + namespace + '\''
                + ", loadOrder='" + loadOrder + '\''
                + ", connectTimeoutMs=" + connectTimeoutMs
                + ", syncIntervalSeconds=" + syncIntervalSeconds
                + ", syncThreads=" + syncThreads
                + ", eagerTimeoutMs=" + eagerTimeoutMs
                + '}';
    }

    // ── Getters & Setters ────────────────────────────────────

    public String getRedisHost() { return redisHost; }
    public void setRedisHost(String redisHost) { this.redisHost = redisHost; }

    public int getRedisPort() { return redisPort; }
    public void setRedisPort(int redisPort) { this.redisPort = redisPort; }

    public String getRedisUsername() { return redisUsername; }
    public void setRedisUsername(String redisUsername) { this.redisUsername = redisUsername == null ? "" : redisUsername; }

    /**
     * Spring {@link org.springframework.boot.context.properties.ConfigurationProperties} Binder
     * 通过此 setter 注入密码字符串，内部立即转为 {@code char[]} 存储。
     */
    public void setRedisPassword(String redisPassword) {
        if (redisPassword == null || redisPassword.isEmpty()) {
            this.redisPassword = new char[0];
        } else {
            this.redisPassword = redisPassword.toCharArray();
        }
        // String 不可变，无法清零其底层 char[]，但不再持有该 String 引用，
        // GC 后 JVM 可回收；char[] 副本由 wipePassword() 主动清零。
    }

    /**
     * 获取 Redis 密码字符串（供 Lettuce 连接工厂使用，用完后应立即调用 {@link #wipePassword()}）。
     * 每次调用均从 {@code char[]} 重新构造，不缓存 String 引用。
     */
    public String getRedisPasswordAsString() {
        if (redisPassword == null || redisPassword.length == 0) {
            return null;
        }
        return new String(redisPassword);
    }

    /**
     * 清零密码内存，在 Redis 连接建立后立即调用，减少密码在堆中的暴露时间。
     */
    public void wipePassword() {
        if (redisPassword != null) {
            java.util.Arrays.fill(redisPassword, '\0');
            redisPassword = new char[0];
        }
    }

    public String getRedisMode() { return redisMode; }
    public void setRedisMode(String redisMode) { this.redisMode = redisMode; }

    public String getRedisSentinelMaster() { return redisSentinelMaster; }
    public void setRedisSentinelMaster(String redisSentinelMaster) { this.redisSentinelMaster = redisSentinelMaster; }

    public String getRedisSentinelNodes() { return redisSentinelNodes; }
    public void setRedisSentinelNodes(String redisSentinelNodes) { this.redisSentinelNodes = redisSentinelNodes; }

    public String getEnv() { return env; }
    public void setEnv(String env) { this.env = env; }

    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }

    public String getLoadOrder() { return loadOrder; }
    public void setLoadOrder(String loadOrder) { this.loadOrder = loadOrder; }

    public int getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }

    public int getSyncIntervalSeconds() { return syncIntervalSeconds; }
    public void setSyncIntervalSeconds(int syncIntervalSeconds) { this.syncIntervalSeconds = syncIntervalSeconds; }

    public int getSyncThreads() { return syncThreads; }
    public void setSyncThreads(int syncThreads) { this.syncThreads = syncThreads; }

    public int getEagerTimeoutMs() { return eagerTimeoutMs; }
    public void setEagerTimeoutMs(int eagerTimeoutMs) { this.eagerTimeoutMs = eagerTimeoutMs; }

    public String getLocalCacheDir() { return localCacheDir; }
    public void setLocalCacheDir(String localCacheDir) { this.localCacheDir = localCacheDir; }

    public Cek getCek() { return cek; }
    public void setCek(Cek cek) { this.cek = cek; }

    /**
     * 构建完整的 Redis Key，格式固定为 {@code namespace:key}。
     * <p>
     * {@code namespace} 为 {@code null} 时会生成 {@code "null:key"} 格式的错误 Key，
     * 导致所有配置读取静默失败且无任何报错，排查极其困难。
     * 此处提前校验，快速失败并给出明确错误信息。
     * 正常启动流程中 {@code validateNamespace()} 会在更早阶段拦截，
     * 此处防护主要针对直接调用此 public 方法的场景（如测试、工具类）。
     *
     * @param key 配置 Key（不含 namespace 前缀），不能为 null
     * @return 完整 Redis Key
     * @throws NullPointerException namespace 或 key 为 null 时
     */
    public String buildRedisKey(String key) {
        java.util.Objects.requireNonNull(namespace,
                "namespace 未配置，无法构建 Redis Key。请设置 niming.lite.config.center.namespace");
        java.util.Objects.requireNonNull(key, "配置 key 不能为 null");
        return namespace + ":" + key;
    }
}
