package study.niming.lite.config.center.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * 配置中心属性配置类。
 * <p>
 * 对应 application.yml 中 {@code config.center} 前缀的配置项。
 */
@ConfigurationProperties(prefix = "config.center")
public class ConfigCenterProperties {

    // ── Redis 连接 ──────────────────────────────────────────

    private String redisHost = "127.0.0.1";
    private int redisPort = 6379;
    /**
     * Redis 密码，通过环境变量注入，禁止明文写入配置文件。
     * 使用 char[] 存储，建立连接后立即清零。
     */
    private char[] redisPassword;
    private int redisDb = 0;

    // ── 隔离策略 ────────────────────────────────────────────

    /** 是否为 Redis Cluster 模式，true 时 Key 格式切换为 env:namespace:key */
    private boolean clusterMode = false;

    /** 当前环境标识，cluster-mode=true 时作为 Key 第一段 */
    private String env = "prod";

    /** 服务命名空间，默认取 spring.application.name */
    private String namespace;

    /** 非 cluster 模式下各环境对应的 Redis DB 编号 */
    private Map<String, Integer> envDbMapping = new HashMap<String, Integer>() {{
        put("prod", 0);
        put("staging", 1);
        put("test", 2);
    }};

    // ── 加载策略 ────────────────────────────────────────────

    /** 配置源加载顺序，逗号分隔 */
    private String loadOrder = "redis,local,custom";

    /** Redis 连接超时（ms），超时后降级至本地配置 */
    private int connectTimeoutMs = 3000;

    /** 定时全量同步间隔（秒） */
    private int syncIntervalSeconds = 30;

    /**
     * {@link study.niming.lite.config.center.annotation.EagerValue} 优先加载超时（ms）。
     * 在 EnvironmentPostProcessor 阶段同步拉取配置时的 Redis 连接超时。
     * 超时后降级到本地缓存；若本地缓存也无値且无默认则启动失败。
     */
    private int eagerTimeoutMs = 5000;

    // ── CEK 版本 ────────────────────────────────────────────

    private Cek cek = new Cek();

    public static class Cek {
        /** 当前 CEK 版本号，轮换时更新 */
        private int currentVersion = 1;

        public int getCurrentVersion() {
            return currentVersion;
        }

        public void setCurrentVersion(int currentVersion) {
            this.currentVersion = currentVersion;
        }
    }

    // ── toString 脱敏 ────────────────────────────────────────

    @Override
    public String toString() {
        return "ConfigCenterProperties{"
                + "redisHost='" + redisHost + '\''
                + ", redisPort=" + redisPort
                + ", redisPassword='***'"   // 脱敏，不输出实际值
                + ", redisDb=" + redisDb
                + ", clusterMode=" + clusterMode
                + ", env='" + env + '\''
                + ", namespace='" + namespace + '\''
                + ", loadOrder='" + loadOrder + '\''
                + ", connectTimeoutMs=" + connectTimeoutMs
                + ", syncIntervalSeconds=" + syncIntervalSeconds
                + ", eagerTimeoutMs=" + eagerTimeoutMs
                + '}';
    }

    // ── Getters & Setters ────────────────────────────────────

    public String getRedisHost() { return redisHost; }
    public void setRedisHost(String redisHost) { this.redisHost = redisHost; }

    public int getRedisPort() { return redisPort; }
    public void setRedisPort(int redisPort) { this.redisPort = redisPort; }

    public char[] getRedisPassword() { return redisPassword; }
    public void setRedisPassword(char[] redisPassword) { this.redisPassword = redisPassword; }

    /** 获取 Redis 密码字符串（仅用于建立连接，使用后调用方负责清零原 char[]） */
    public String getRedisPasswordAsString() {
        return redisPassword != null ? new String(redisPassword) : null;
    }

    /** 清零密码内存 */
    public void wipePassword() {
        if (redisPassword != null) {
            Arrays.fill(redisPassword, '\0');
        }
    }

    public int getRedisDb() { return redisDb; }
    public void setRedisDb(int redisDb) { this.redisDb = redisDb; }

    public boolean isClusterMode() { return clusterMode; }
    public void setClusterMode(boolean clusterMode) { this.clusterMode = clusterMode; }

    public String getEnv() { return env; }
    public void setEnv(String env) { this.env = env; }

    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }

    public Map<String, Integer> getEnvDbMapping() { return envDbMapping; }
    public void setEnvDbMapping(Map<String, Integer> envDbMapping) { this.envDbMapping = envDbMapping; }

    public String getLoadOrder() { return loadOrder; }
    public void setLoadOrder(String loadOrder) { this.loadOrder = loadOrder; }

    public int getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }

    public int getSyncIntervalSeconds() { return syncIntervalSeconds; }
    public void setSyncIntervalSeconds(int syncIntervalSeconds) { this.syncIntervalSeconds = syncIntervalSeconds; }

    public int getEagerTimeoutMs() { return eagerTimeoutMs; }
    public void setEagerTimeoutMs(int eagerTimeoutMs) { this.eagerTimeoutMs = eagerTimeoutMs; }

    public Cek getCek() { return cek; }
    public void setCek(Cek cek) { this.cek = cek; }

    /** 根据当前 env 解析应使用的 Redis DB 编号 */
    public int resolveRedisDb() {
        if (clusterMode) {
            return 0; // Cluster 模式强制 DB 0
        }
        return envDbMapping.getOrDefault(env, redisDb);
    }

    /** 构建完整的 Redis Key（自动适配单机/Cluster 模式） */
    public String buildRedisKey(String key) {
        if (clusterMode) {
            return env + ":" + namespace + ":" + key;
        }
        return namespace + ":" + key;
    }
}
