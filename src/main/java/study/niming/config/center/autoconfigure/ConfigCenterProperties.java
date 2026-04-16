package study.niming.config.center.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.List;

@ConfigurationProperties(prefix = "config.center")
public class ConfigCenterProperties {
    private String redisHost = "127.0.0.1";
    private int redisPort = 6379;
    private String redisPassword;
    private int redisDb = 0;
    private boolean clusterMode = false;
    private List<String> loadOrder = Arrays.asList("redis", "local", "custom");

    public String getRedisHost() {
        return redisHost;
    }

    public void setRedisHost(String redisHost) {
        this.redisHost = redisHost;
    }

    public int getRedisPort() {
        return redisPort;
    }

    public void setRedisPort(int redisPort) {
        this.redisPort = redisPort;
    }

    public String getRedisPassword() {
        return redisPassword;
    }

    public void setRedisPassword(String redisPassword) {
        this.redisPassword = redisPassword;
    }

    public int getRedisDb() {
        return redisDb;
    }

    public void setRedisDb(int redisDb) {
        this.redisDb = redisDb;
    }

    public boolean isClusterMode() {
        return clusterMode;
    }

    public void setClusterMode(boolean clusterMode) {
        this.clusterMode = clusterMode;
    }

    public List<String> getLoadOrder() {
        return loadOrder;
    }

    public void setLoadOrder(List<String> loadOrder) {
        this.loadOrder = loadOrder;
    }
}