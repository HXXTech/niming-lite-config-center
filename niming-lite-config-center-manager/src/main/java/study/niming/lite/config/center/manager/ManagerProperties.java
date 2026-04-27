package study.niming.lite.config.center.manager;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 管理后台配置属性。
 */
@Component
@ConfigurationProperties(prefix = "niming.lite.config.center")
public class ManagerProperties {

    private String redisHost = "127.0.0.1";
    private int redisPort = 6379;
    private String redisPassword = "";
    private int redisDb = 0;
    private boolean clusterMode = false;
    private String env = "prod";
    private String namespace = "default";
    private Cek cek = new Cek();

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

    public String getRedisPassword() { return redisPassword; }
    public void setRedisPassword(String redisPassword) { this.redisPassword = redisPassword; }

    public int getRedisDb() { return redisDb; }
    public void setRedisDb(int redisDb) { this.redisDb = redisDb; }

    public boolean isClusterMode() { return clusterMode; }
    public void setClusterMode(boolean clusterMode) { this.clusterMode = clusterMode; }

    public String getEnv() { return env; }
    public void setEnv(String env) { this.env = env; }

    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }

    public Cek getCek() { return cek; }
    public void setCek(Cek cek) { this.cek = cek; }

    /** 构建完整 Redis Key */
    public String buildRedisKey(String key) {
        if (clusterMode) {
            return env + ":" + namespace + ":" + key;
        }
        return namespace + ":" + key;
    }
}
