package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 定时全量同步任务。
 * <p>
 * 作为 Keyspace Notification 的兜底机制，定期全量同步所有配置。
 * 同步间隔通过 {@code niming.lite.config.center.sync-interval-seconds} 配置，默认 30s。
 *
 * @author sanyecao
 */
public class SyncTask {

    private static final Logger log = LoggerFactory.getLogger(SyncTask.class);

    private final ConfigRefresher configRefresher;

    /** 上次同步时间 */
    private final AtomicReference<Instant> lastSyncTime = new AtomicReference<>();

    /** 是否已有全量同步在执行中，防止调度重入导致多批同步重叠 */
    private final AtomicBoolean syncing = new AtomicBoolean(false);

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
     * <p>
     * {@link ConfigRefresher#refreshAll()} 异步执行，本方法提交任务后立即返回，
     * 不阻塞调度线程。同步状态（{@link #lastSyncSuccess} 等）在所有字段任务全部完成后异步更新。
     * 若上一轮全量同步尚未完成，则本轮直接跳过，避免多批同步任务并发重叠。
     */
    public void sync() {
        if (!syncing.compareAndSet(false, true)) {
            log.warn("上一轮定时全量配置同步尚未完成，跳过本轮调度");
            return;
        }
        log.debug("开始定时全量配置同步");
        try {
            CompletableFuture<Void> future = configRefresher.refreshAll();
            // 任务全部完成后异步更新同步状态，不阻塞当前调度线程
            future.whenComplete((v, ex) -> {
                lastSyncTime.set(Instant.now());
                try {
                    if (ex != null) {
                        lastSyncSuccess = false;
                        lastSyncFailReason = ex.getMessage();
                        log.error("定时全量配置同步失败", ex);
                    } else {
                        lastSyncSuccess = true;
                        lastSyncFailReason = null;
                        log.debug("定时全量配置同步完成");
                    }
                } finally {
                    syncing.set(false);
                }
            });
        } catch (Exception e) {
            // refreshAll() 本身抛出异常（如索引操作失败）时同步记录
            lastSyncTime.set(Instant.now());
            lastSyncSuccess = false;
            lastSyncFailReason = e.getMessage();
            syncing.set(false);
            log.error("定时全量配置同步提交失败", e);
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
