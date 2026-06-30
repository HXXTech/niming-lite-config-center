package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;
import study.niming.lite.config.center.common.Constants;

import java.nio.charset.StandardCharsets;

/**
 * Redis Keyspace Notification 监听器。
 * <p>
 * 仅监听 {@code set} 事件，触发 {@link ConfigRefresher#refreshByKey} 热更新。
 * 业务字段的值只由管理端的写操作驱动：
 * <ul>
 *   <li>管理端执行 {@code set} → 字段刷新为 Redis 最新值</li>
 *   <li>管理端执行 {@code del}，或 Key 因 TTL 到期自然过期 → 不触发刷新，字段保持最后一次 {@code set} 时的内存值</li>
 * </ul>
 * 这样设计的好处是语义清晰：配置的生命周期完全由写操作控制，
 * TTL 过期或误删均不会对业务产生任何扰动。
 * 若 {@code set} 事件触发刷新时 Redis 中 key 已不存在（极罕见的竞态），
 * {@link ConfigRefresher#refreshByKey} 内部 {@code getFromRedisOnly} 返回 {@code null}，
 * 字段同样保持当前内存值不变。
 * <p>
 * 前置条件：Redis 须开启 {@code notify-keyspace-events KEx}（或 {@code KEA}）。
 * 若订阅失败，组件自动退化为纯定时轮询模式。
 *
 * @author sanyecao
 */
public class RedisKeyListener implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisKeyListener.class);

    private final ConfigRefresher configRefresher;
    private final ConfigCenterProperties properties;
    private final RedisMessageListenerContainer listenerContainer;
    private final int redisDb;

    /** Keyspace Notification 是否可用 */
    private volatile boolean keyspaceNotificationEnabled = false;

    public RedisKeyListener(ConfigRefresher configRefresher,
                            ConfigCenterProperties properties,
                            RedisMessageListenerContainer listenerContainer,
                            int redisDb) {
        this.configRefresher = configRefresher;
        this.properties = properties;
        this.listenerContainer = listenerContainer;
        this.redisDb = redisDb;
    }

    /**
     * 启动监听，仅订阅当前 namespace 下所有 Key 的 {@code set} 事件。
     * <p>
     * {@code del} 和 {@code expired} 事件不订阅：Key 被删除或过期后，
     * 业务字段保持最后一次 {@code set} 时的内存值，不做任何变更。
     */
    public void start() {
        try {
            listenerContainer.addMessageListener(this,
                    new PatternTopic("__keyevent@" + redisDb + "__:set"));

            keyspaceNotificationEnabled = true;
            log.info("Redis Keyspace Notification 监听已启动（仅 set 事件），DB={}, namespace={}",
                    redisDb, properties.getNamespace());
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
            String keyPrefix = namespace + ":";

            if (!fullKey.startsWith(keyPrefix)) {
                return;
            }

            // 去掉 namespace 前缀，得到业务 Key
            String configKey = fullKey.substring(keyPrefix.length());

            // 忽略 CEK 相关 Key 的变更通知
            if (configKey.startsWith(Constants.CEK_REDIS_KEY_PREFIX)) {
                return;
            }

            log.info("收到 Keyspace set 通知，fullKey={}, configKey={}", fullKey, configKey);
            configRefresher.refreshByKey(configKey);
        } catch (Exception e) {
            log.error("处理 Keyspace 变更通知异常", e);
        }
    }

    public boolean isKeyspaceNotificationEnabled() {
        return keyspaceNotificationEnabled;
    }
}
