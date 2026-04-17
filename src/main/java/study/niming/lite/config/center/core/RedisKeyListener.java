package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;

import java.nio.charset.StandardCharsets;

/**
 * Redis Keyspace Notification 监听器。
 * <p>
 * 监听配置 Key 的变更事件（set/del/expire），触发对应配置的热更新。
 * <p>
 * 前置条件：Redis 须开启 {@code notify-keyspace-events KEA}。
 * 若订阅失败，组件自动退化为纯定时轮询模式。
 */
public class RedisKeyListener implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisKeyListener.class);

    private final ConfigRefresher configRefresher;
    private final ConfigCenterProperties properties;
    private final RedisMessageListenerContainer listenerContainer;

    /** Keyspace Notification 是否可用 */
    private volatile boolean keyspaceNotificationEnabled = false;

    public RedisKeyListener(ConfigRefresher configRefresher,
                            ConfigCenterProperties properties,
                            RedisMessageListenerContainer listenerContainer) {
        this.configRefresher = configRefresher;
        this.properties = properties;
        this.listenerContainer = listenerContainer;
    }

    /**
     * 启动监听，订阅当前 namespace 下所有 Key 的变更事件。
     */
    public void start() {
        try {
            // 订阅 keyevent 通知：监听指定 DB 下所有 key 的 set/del 事件
            int db = properties.resolveRedisDb();
            String pattern = "__keyevent@" + db + "__:set";
            String delPattern = "__keyevent@" + db + "__:del";

            listenerContainer.addMessageListener(this, new PatternTopic(pattern));
            listenerContainer.addMessageListener(this, new PatternTopic(delPattern));

            keyspaceNotificationEnabled = true;
            log.info("Redis Keyspace Notification 监听已启动，DB={}, namespace={}",
                    db, properties.getNamespace());
        } catch (Exception e) {
            keyspaceNotificationEnabled = false;
            log.warn("Redis Keyspace Notification 订阅失败，将退化为纯定时轮询模式。原因: {}",
                    e.getMessage());
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            // message.getBody() 为变更的 Redis Key（完整 Key，含 namespace 前缀）
            String fullKey = new String(message.getBody(), StandardCharsets.UTF_8);
            String namespace = properties.getNamespace();

            // 只处理属于当前 namespace 的 Key
            String keyPrefix = properties.isClusterMode()
                    ? properties.getEnv() + ":" + namespace + ":"
                    : namespace + ":";

            if (!fullKey.startsWith(keyPrefix)) {
                return;
            }

            // 去掉 namespace 前缀，得到业务 Key
            String configKey = fullKey.substring(keyPrefix.length());

            // 忽略 CEK 相关 Key 的变更通知
            if (configKey.startsWith("cek:")) {
                return;
            }

            log.debug("收到 Keyspace 变更通知，fullKey={}, configKey={}", fullKey, configKey);
            configRefresher.refreshByKey(configKey);
        } catch (Exception e) {
            log.error("处理 Keyspace 变更通知异常", e);
        }
    }

    public boolean isKeyspaceNotificationEnabled() {
        return keyspaceNotificationEnabled;
    }
}
