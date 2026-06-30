package study.niming.lite.config.center.manager;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理后台配置属性。
 *
 * @author sanyecao
 */
@Component
@ConfigurationProperties(prefix = "niming.lite.config.center")
public class ManagerProperties {

    @SuppressWarnings("PMD.AvoidUsingHardCodedIP")
    private String redisHost = "127.0.0.1";
    private int redisPort = 6379;
    private String redisUsername = "";
    private String redisPassword = "";

    /**
     * 需要扫描的 Redis DB 编号列表。
     * <p>
     * 管理后台启动时不绑定固定 DB，而是遍历此列表中的所有 DB，
     * 聚合展示全部配置，无需运维人员手动指定 DB。
     * <p>
     * 默认扫描 DB 0~5，可在 application.yml 中按实际环境调整：
     * <pre>
     * niming.lite.config.center.scan-dbs: 0,1,2,3
     * </pre>
     */
    private List<Integer> scanDbs = Arrays.asList(0, 1, 2, 3, 4, 5);

    /**
     * Redis 连接模式：{@code standalone}（默认，含主从）或 {@code sentinel}。
     */
    private String redisMode = "standalone";

    /** Sentinel 模式下的主节点名称 */
    private String redisSentinelMaster = "mymaster";

    /**
     * Sentinel 节点列表，逗号分隔，格式为 {@code host:port}。
     */
    private String redisSentinelNodes = "";

    private String env = "prod";
    private String namespace = "default";

    /**
     * 各环境对应的 Redis DB 编号列表（一对多）。
     * <p>
     * 一个 env 可对应多个 DB，一个 DB 只能属于一个 env。
     * 注册应用时从该 env 的可用 DB 列表中选择一个分配给应用。
     * 管理端同时用此映射按 DB 编号反查 env（key 中无 env 段，只能靠 DB 反推）。
     * <p>
     * 示例：
     * <pre>
     * env-db-mapping:
     *   prod:    [1, 2]
     *   staging: [3]
     *   test:    [4, 5]
     * </pre>
     */
    private Map<String, List<Integer>> envDbMapping = new HashMap<String, List<Integer>>() {{
        put("prod",    Arrays.asList(1));
        put("staging", Arrays.asList(2));
        put("test",    Arrays.asList(3));
    }};
    private Cek cek = new Cek();

    /**
     * 按 namespace 存放密钥文件的目录。
     * <p>
     * 管理端在该目录下按 {@code {namespace}-{env}-root.key} 命名规则读写各应用的密钥文件。
     * 支持绝对路径和相对路径（相对路径相对于 start.sh 所在目录或 JVM 工作目录）。
     * <p>
     * 示例配置：
     * <pre>
     * niming.lite.config.center.namespace-root-key-dir: /secure/keys
     * </pre>
     * 对应目录结构：
     * <pre>
     * /secure/keys/
     *   mail-box-prod-root.key
     *   mail-box-staging-root.key
     *   order-service-prod-root.key
     * </pre>
     */
    private String namespaceRootKeyDir = "keys/";

    public static class Cek {
        private int currentVersion = 1;

        public int getCurrentVersion() { return currentVersion; }
        public void setCurrentVersion(int currentVersion) { this.currentVersion = currentVersion; }
    }

    // ── Getters & Setters ────────────────────────────────────────────────────

    public String getRedisHost() { return redisHost; }
    public void setRedisHost(String redisHost) { this.redisHost = redisHost; }

    public int getRedisPort() { return redisPort; }
    public void setRedisPort(int redisPort) { this.redisPort = redisPort; }

    public String getRedisUsername() { return redisUsername; }

    public void setRedisUsername(String redisUsername) {
        this.redisUsername = redisUsername;
    }

    public String getRedisPassword() { return redisPassword; }
    public void setRedisPassword(String redisPassword) { this.redisPassword = redisPassword; }

    public List<Integer> getScanDbs() { return scanDbs; }
    public void setScanDbs(List<Integer> scanDbs) { this.scanDbs = scanDbs; }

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

    public Cek getCek() { return cek; }
    public void setCek(Cek cek) { this.cek = cek; }

    /** 构建完整 Redis Key，格式固定为 {@code namespace:key} */
    public String buildRedisKey(String key) {
        return namespace + ":" + key;
    }

    /** 根据 namespace 构建 Key 前缀，用于跨 DB 扫描时过滤。格式固定为 {@code namespace:} */
    public String buildKeyPrefix(String namespace, String env) {
        return namespace + ":";
    }

    public String getNamespaceRootKeyDir() { return namespaceRootKeyDir; }
    public void setNamespaceRootKeyDir(String namespaceRootKeyDir) { this.namespaceRootKeyDir = namespaceRootKeyDir; }

    public Map<String, List<Integer>> getEnvDbMapping() { return envDbMapping; }
    public void setEnvDbMapping(Map<String, List<Integer>> envDbMapping) { this.envDbMapping = envDbMapping; }

    /**
     * 单机模式下按 DB 编号反查对应的 env 名称。
     * <p>
     * 遍历 {@link #envDbMapping}，找到包含该 db 的 entry 返回其 key（env 名）。
     * 若找不到则返回全局 {@link #env} 作为兜底。
     *
     * @param db Redis DB 编号
     * @return 对应的 env 名称，找不到时返回全局 env
     */
    public String resolveEnvByDb(int db) {
        for (Map.Entry<String, List<Integer>> entry : envDbMapping.entrySet()) {
            if (entry.getValue() != null && entry.getValue().contains(db)) {
                return entry.getKey();
            }
        }
        // 兜底：返回全局 env
        return env;
    }

    /**
     * 返回指定 env 的可用 DB 列表（不含已被应用占用的 DB）。
     * 若 env 不在映射中则返回空列表。
     *
     * @param envName 目标环境名
     * @return 该 env 下配置的全部 DB 编号列表（未过滤占用情况）
     */
    public List<Integer> getDbsForEnv(String envName) {
        List<Integer> dbs = envDbMapping.get(envName);
        return dbs != null ? Collections.unmodifiableList(dbs) : Collections.emptyList();
    }

    /**
     * 解析指定 namespace + env 对应的 rootkey 文件路径。
     * <p>
     * 仅支持当前命名规则：{@code {namespaceRootKeyDir}/{namespace}-{env}-root.key}。
     * 文件不存在或 {@link #namespaceRootKeyDir} 未配置时返回 null。
     *
     * @param namespace 目标 namespace
     * @param env       目标环境（如 prod、staging）
     * @return rootkey 文件绝对路径；不存在时返回 null
     */
    public String resolveRootKeyPath(String namespace, String env) {
        if (namespaceRootKeyDir == null || namespaceRootKeyDir.trim().isEmpty()) {
            return null;
        }
        if (namespace == null || namespace.trim().isEmpty() || env == null || env.trim().isEmpty()) {
            return null;
        }
        java.nio.file.Path envKey = java.nio.file.Paths.get(namespaceRootKeyDir.trim(), namespace + "-" + env.trim() + "-root.key");
        return java.nio.file.Files.exists(envKey) ? envKey.toString() : null;
    }

}
