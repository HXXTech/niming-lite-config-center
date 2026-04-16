package study.niming.config.center.core;

import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

public class RedisKeyListener implements MessageListener {
    private final ConfigRefresher refresher;

    public RedisKeyListener(ConfigRefresher refresher) {
        this.refresher = refresher;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        refresher.syncAll();
    }
}