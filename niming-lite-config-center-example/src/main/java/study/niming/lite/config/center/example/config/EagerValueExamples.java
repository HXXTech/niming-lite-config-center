package study.niming.lite.config.center.example.config;

import org.springframework.stereotype.Component;
import study.niming.lite.config.center.annotation.EagerValue;
import study.niming.lite.config.center.example.model.AppConfig;
import study.niming.lite.config.center.example.model.ServerNode;

import java.util.List;
import java.util.Map;

/**
 * {@code @EagerValue} 全场景示例。
 * <p>
 * 涵盖 String、Integer、Long、POJO、List&lt;POJO&gt;、Map&lt;String,POJO&gt;、
 * 加密配置、默认值等 7 种场景。
 * <p>
 * EagerValue 在 {@code EnvironmentPostProcessor} 阶段加载，
 * 早于 Bean 初始化，适合数据库/Redis 连接参数等网络中间件配置。
 *
 * @author sanyecao
 */
@Component
public class EagerValueExamples {

    /** 1. 基础字符串 + 默认值 */
    @SuppressWarnings("PMD.AvoidUsingHardCodedIP")
    @EagerValue(value = "redis.host", defaultValue = "127.0.0.1")
    private String redisHost;

    /** 2. 整数类型 + 默认值 */
    @EagerValue(value = "redis.port", defaultValue = "6379")
    private Integer redisPort;

    /** 3. POJO JSON 反序列化 */
    @EagerValue("eager.app-config")
    private AppConfig appConfig;

    /** 4. List&lt;POJO&gt; JSON 数组反序列化 */
    @EagerValue("eager.server-nodes")
    private List<ServerNode> serverNodes;

    /** 5. Map&lt;String, POJO&gt; JSON Map 反序列化 */
    @EagerValue("eager.region-configs")
    private Map<String, AppConfig> regionConfigs;

    /** 6. 加密配置 + 默认值 */
    @EagerValue(value = "eager.api-secret", encrypted = true, defaultValue = "default-secret")
    private String apiSecret;

    /** 7. Long 类型 + 默认值 */
    @EagerValue(value = "eager.max-connections", defaultValue = "200")
    private Long maxConnections;

    // ── Getters ──

    public String getRedisHost() { return redisHost; }
    public Integer getRedisPort() { return redisPort; }
    public AppConfig getAppConfig() { return appConfig; }
    public List<ServerNode> getServerNodes() { return serverNodes; }
    public Map<String, AppConfig> getRegionConfigs() { return regionConfigs; }
    public String getApiSecret() { return apiSecret; }
    public Long getMaxConnections() { return maxConnections; }
}
