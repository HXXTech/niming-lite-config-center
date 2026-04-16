package study.niming.config.center.core;

import org.springframework.data.redis.core.RedisTemplate;
import study.niming.config.center.api.ConfigContext;
import study.niming.config.center.api.ConfigPersistent;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ConfigRefresher {

    private final RedisTemplate<String, String> redisTemplate;
    private final ConfigContext context;
    private final ConfigPersistent localPersistent;

    public ConfigRefresher(RedisTemplate<String, String> redisTemplate,
                           ConfigContext context,
                           ConfigPersistent localPersistent) {
        this.redisTemplate = redisTemplate;
        this.context = context;
        this.localPersistent = localPersistent;
    }

    /**
     * 全量同步 Redis 配置到内存 + 本地文件
     * Java 8 兼容写法
     */
    public void syncAll() {
        try {
            // 获取所有 key
            Set<String> keys = redisTemplate.keys("*");
            if (keys == null || keys.isEmpty()) {
                return;
            }

            // 批量获取 value
            List<String> values = redisTemplate.opsForValue().multiGet(keys);
            if (values == null || values.size() != keys.size()) {
                return;
            }

            // Java 8 标准遍历构建 Map
            Map<String, String> configMap = new HashMap<>();
            int index = 0;
            for (String key : keys) {
                String value = values.get(index++);
                if (value != null) {
                    configMap.put(key, value);
                }
            }

            // 更新内存上下文
            context.putAll(configMap);

            // 持久化到本地 YAML
            localPersistent.save(configMap);

        } catch (Exception e) {
            // 异常不阻断服务
        }
    }
}