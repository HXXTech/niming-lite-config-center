package study.niming.lite.config.center.example.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import study.niming.lite.config.center.annotation.OnConfigChanged;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code @OnConfigChanged} 回调示例。
 * <p>
 * 当 {@code keys} 中任意配置 Key 发生变更时（Redis Keyspace 通知或定时同步），
 * 配置中心在完成字段注入后自动调用标注的方法。
 *
 * @author sanyecao
 */
@Component
public class OnConfigChangedExample {

    private static final Logger log = LoggerFactory.getLogger(OnConfigChangedExample.class);

    /** 回调触发计数器，证明热更新生效 */
    private final AtomicInteger callbackCount = new AtomicInteger(0);

    /** 最后回调时间戳 */
    private volatile long lastCallbackTime;

    /**
     * 当 {@code app.name} 变更时触发。
     */
    @OnConfigChanged(keys = {"app.name"})
    public void onAppNameChanged() {
        int count = callbackCount.incrementAndGet();
        lastCallbackTime = System.currentTimeMillis();
        log.info("[OnConfigChanged] app.name 变更，第 {} 次回调触发", count);
    }

    public int getCallbackCount() {
        return callbackCount.get();
    }

    public long getLastCallbackTime() {
        return lastCallbackTime;
    }
}
