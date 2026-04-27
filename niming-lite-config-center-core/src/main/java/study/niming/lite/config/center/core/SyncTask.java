package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 定时全量同步任务。
 * <p>
 * 作为 Keyspace Notification 的兜底机制，定期全量同步所有配置。
 * 同步间隔通过 {@code niming.lite.config.center.sync-interval-seconds} 配置，默认 30s。
 */
public class SyncTask {

    private static final Logger log = LoggerFactory.getLogger(SyncTask.class);

    private final ConfigRefresher configRefresher;

    /** 上次同步时间 */
    private final AtomicReference<Instant> lastSyncTime = new AtomicReference<>();

    /** 上次同步结果 */
    private volatile boolean lastSyncSuccess = false;

    /** 上次同步失败原因 */
    private volatile String lastSyncFailReason = null;

    public SyncTask(ConfigRefresher configRefresher) {
        this.configRefresher = configRefresher;
    }

    /**
     * 定时全量同步。
     * <p>
     * 使用 fixedDelayString 支持从配置读取间隔，单位毫秒。
     * 实际间隔 = syncIntervalSeconds * 1000，在 AutoConfiguration 中通过 TaskScheduler 调度。
     */
    public void sync() {
        log.debug("开始定时全量配置同步");
        try {
            configRefresher.refreshAll();
            lastSyncTime.set(Instant.now());
            lastSyncSuccess = true;
            lastSyncFailReason = null;
            log.debug("定时全量配置同步完成");
        } catch (Exception e) {
            lastSyncTime.set(Instant.now());
            lastSyncSuccess = false;
            lastSyncFailReason = e.getMessage();
            log.error("定时全量配置同步失败", e);
        }
    }

    public Instant getLastSyncTime() {
        return lastSyncTime.get();
    }

    public boolean isLastSyncSuccess() {
        return lastSyncSuccess;
    }

    public String getLastSyncFailReason() {
        return lastSyncFailReason;
    }
}
