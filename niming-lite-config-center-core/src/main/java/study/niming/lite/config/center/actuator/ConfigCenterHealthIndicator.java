package study.niming.lite.config.center.actuator;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;
import study.niming.lite.config.center.core.ConfigContextImpl;
import study.niming.lite.config.center.core.RedisKeyListener;
import study.niming.lite.config.center.core.SyncTask;
import study.niming.lite.config.center.security.CekManager;

import java.time.Instant;

/**
 * 配置中心健康检查端点。
 * <p>
 * 端点地址：{@code GET /actuator/config-center/health}
 * <p>
 * 暴露信息：Redis 连接状态、当前配置源、是否降级、上次同步时间、CEK 版本等。
 *
 * @author sanyecao
 */
public class ConfigCenterHealthIndicator implements HealthIndicator {

    private final ConfigContextImpl configContext;
    private final RedisKeyListener redisKeyListener;
    private final SyncTask syncTask;
    private final CekManager cekManager;
    private final ConfigCenterProperties properties;

    public ConfigCenterHealthIndicator(ConfigContextImpl configContext,
                                       RedisKeyListener redisKeyListener,
                                       SyncTask syncTask,
                                       CekManager cekManager,
                                       ConfigCenterProperties properties) {
        this.configContext = configContext;
        this.redisKeyListener = redisKeyListener;
        this.syncTask = syncTask;
        this.cekManager = cekManager;
        this.properties = properties;
    }

    @Override
    public Health health() {
        boolean redisConnected = configContext.isRedisAvailable();
        boolean degraded = !redisConnected;
        String currentSource = redisConnected ? "redis" : "local";
        Instant lastSyncTime = syncTask.getLastSyncTime();
        boolean lastSyncSuccess = syncTask.isLastSyncSuccess();

        Health.Builder builder = degraded ? Health.status("DEGRADED") : Health.up();

        builder
                .withDetail("redisConnected", redisConnected)
                .withDetail("currentSource", currentSource)
                .withDetail("degraded", degraded)
                .withDetail("lastSyncTime", lastSyncTime != null ? lastSyncTime.toString() : "N/A")
                .withDetail("lastSyncResult", lastSyncSuccess ? "SUCCESS" : "FAILED")
                .withDetail("namespace", properties.getNamespace())
                .withDetail("env", properties.getEnv())
                .withDetail("cekVersion", cekManager.getCurrentVersion())
                .withDetail("keyspaceNotificationEnabled", redisKeyListener.isKeyspaceNotificationEnabled());

        if (degraded) {
            String reason = syncTask.getLastSyncFailReason();
            builder.withDetail("degradeReason",
                    reason != null ? reason : "Redis connection unavailable");
        }

        return builder.build();
    }
}
