package study.niming.lite.config.center.manager;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理后台配置属性。
 */
@Component
@ConfigurationProperties(prefix = "niming.lite.config.center")
public class ManagerProperties {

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
     * 按 namespace 隔离的根密钥目录。
     * <p>
     * 设置后，manager 会为每个 namespace+env 在该目录下查找对应的根密钥文件，
     * 命名规则为 {@code {namespace}-{env}-root.key}（如 {@code mail-box-prod-root.key}）。
     * 若不存在，则依次回退到 {@code {namespace}.key}、{@code default.key}，
     * 最终回退到 JVM 参数 {@code -Dconfig.root.key.path=} 指定的全局密钥。
     * <p>
     * 示例配置：
     * <pre>
     * niming.lite.config.center.root-key-dir: /secure/keys
     * </pre>
     * 对应目录结构：
     * <pre>
     * /secure/keys/
     *   mail-box-prod-root.key      # mail-box 应用 prod 环境专属密钥
     *   mail-box-staging-root.key
     *   order-service-prod-root.key
     * </pre>
     * 为空时退化为全局单一根密钥模式（由 JVM 参数 {@code -Dconfig.root.key.path=} 控制）。
     */
    private String rootKeyDir = "";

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

    public String getRootKeyDir() { return rootKeyDir; }
    public void setRootKeyDir(String rootKeyDir) { this.rootKeyDir = rootKeyDir; }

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
        return env; // 兜底：返回全局 env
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
     * 解析指定 namespace + env 对应的根密钥文件路径。
     * <p>
     * 若 {@link #rootKeyDir} 已配置，则按以下优先级查找：
     * <ol>
     *   <li>{@code {rootKeyDir}/{namespace}-{env}-root.key}（新命名规则，优先）</li>
     *   <li>{@code {rootKeyDir}/{namespace}.key}（旧命名规则，兼容回退）</li>
     *   <li>{@code {rootKeyDir}/default.key}（通用回退）</li>
     * </ol>
     * 若均不存在，或 {@code rootKeyDir} 未配置，则返回 null（调用方退化为全局单一根密钥模式）。
     *
     * @param namespace 目标 namespace
     * @param env       目标环境（如 prod、staging），为 null 时跳过新命名规则查找
     * @return 根密钥文件绝对路径，或 null（表示使用全局单一根密钥）
     */
    public String resolveRootKeyPath(String namespace, String env) {
        if (rootKeyDir == null || rootKeyDir.trim().isEmpty()) {
            return null;
        }
        String dir = rootKeyDir.trim();
        // 优先：{namespace}-{env}-root.key
        if (env != null && !env.trim().isEmpty()) {
            java.nio.file.Path envKey = java.nio.file.Paths.get(dir, namespace + "-" + env.trim() + "-root.key");
            if (java.nio.file.Files.exists(envKey)) {
                return envKey.toString();
            }
        }
        // 回退：{namespace}.key（旧命名兼容）
        java.nio.file.Path nsKey = java.nio.file.Paths.get(dir, namespace + ".key");
        if (java.nio.file.Files.exists(nsKey)) {
            return nsKey.toString();
        }
        // 回退：default.key
        java.nio.file.Path defaultKey = java.nio.file.Paths.get(dir, "default.key");
        if (java.nio.file.Files.exists(defaultKey)) {
            return defaultKey.toString();
        }
        return null;
    }

    /**
     * 兼容旧调用方（不传 env），等价于 {@link #resolveRootKeyPath(String, String)} 传 null env。
     */
    public String resolveRootKeyPath(String namespace) {
        return resolveRootKeyPath(namespace, null);
    }
}
