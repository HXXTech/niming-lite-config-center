package niming.lite.config.center.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import niming.lite.config.center.common.Constants;
import niming.lite.config.center.common.model.AppRegistration;
import niming.lite.config.center.common.model.EnvInfo;
import niming.lite.config.center.security.CekStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 客户端只读 RegistrationCekStore。
 * <p>
 * 从 DB0 注册 JSON 中按 assignedDb 反查匹配的 env，读取其 ceks。
 * 客户端不写 CEK，set/setIfAbsent 抛出 UnsupportedOperationException。
 *
 * @author sanyecao
 */
public class RegistrationCekStore implements CekStore {

    private static final Logger log = LoggerFactory.getLogger(RegistrationCekStore.class);

    private final StringRedisTemplate systemRedisTemplate;
    private final ObjectMapper objectMapper;
    private final String namespace;
    private final int assignedDb;

    public RegistrationCekStore(StringRedisTemplate systemRedisTemplate,
                                 ObjectMapper objectMapper,
                                 String namespace,
                                 int assignedDb) {
        this.systemRedisTemplate = systemRedisTemplate;
        this.objectMapper = objectMapper;
        this.namespace = namespace;
        this.assignedDb = assignedDb;
    }

    private EnvInfo findEnv() {
        String rawJson = systemRedisTemplate.opsForValue()
                .get(Constants.buildAppRegKey(namespace));
        if (rawJson == null) {
            return null;
        }
        try {
            AppRegistration registration = objectMapper.readValue(rawJson, AppRegistration.class);
            return registration.findByAssignedDb(assignedDb);
        } catch (Exception e) {
            log.warn("客户端读取注册信息失败: namespace={}, assignedDb={}", namespace, assignedDb, e);
            return null;
        }
    }

    private int parseVersion(String key) {
        int idx = key.lastIndexOf(':');
        if (idx < 0) {
            throw new IllegalArgumentException("无效的 CEK key: " + key);
        }
        return Integer.parseInt(key.substring(idx + 1));
    }

    @Override
    public String get(String key) {
        int version = parseVersion(key);
        EnvInfo info = findEnv();
        return info != null ? info.getCek(version) : null;
    }

    @Override
    public void set(String key, String value) {
        throw new UnsupportedOperationException("客户端不允许写入 CEK");
    }

    @Override
    public boolean setIfAbsent(String key, String value) {
        throw new UnsupportedOperationException("客户端不允许写入 CEK");
    }

    @Override
    public boolean exists(String key) {
        return get(key) != null;
    }
}
