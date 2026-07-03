package niming.lite.config.center.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import niming.lite.config.center.common.Constants;
import niming.lite.config.center.common.model.AppRegistration;
import niming.lite.config.center.common.model.EnvInfo;
import niming.lite.config.center.security.CekStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.Collections;

/**
 * 基于 AppRegistration 模型的 CekStore 实现。
 * <p>
 * CEK 嵌入在 DB0 的 {@code config-center:app:{namespace}} 注册 JSON 中。
 * 通过 {@code AppRegistration} 模型类强类型操作。
 * <p>
 * {@code setIfAbsent} 使用 Lua 脚本保证原子性。
 *
 * @author sanyecao
 */
public class RegistrationCekStore implements CekStore {

    private static final Logger log = LoggerFactory.getLogger(RegistrationCekStore.class);
    private static final long LUA_SUCCESS = 1L;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final String namespace;
    private final String env;

    public RegistrationCekStore(StringRedisTemplate redisTemplate,
                                 ObjectMapper objectMapper,
                                 String namespace,
                                 String env) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.namespace = namespace;
        this.env = env;
    }

    private AppRegistration readRegistration() {
        String rawJson = redisTemplate.opsForValue()
                .get(Constants.buildAppRegKey(namespace));
        if (rawJson == null) {
            return null;
        }
        try {
            return objectMapper.readValue(rawJson, AppRegistration.class);
        } catch (Exception e) {
            log.warn("读取注册信息失败: namespace={}", namespace, e);
            return null;
        }
    }

    private void writeRegistration(AppRegistration reg) {
        try {
            redisTemplate.opsForValue().set(
                    Constants.buildAppRegKey(namespace),
                    objectMapper.writeValueAsString(reg));
        } catch (Exception e) {
            throw new RuntimeException("写入注册信息失败: " + e.getMessage(), e);
        }
    }

    private EnvInfo getEnvInfo() {
        AppRegistration reg = readRegistration();
        return reg != null ? reg.getEnv(env) : null;
    }

    @Override
    public String get(String key) {
        int version = parseVersion(key);
        EnvInfo info = getEnvInfo();
        return info != null ? info.getCek(version) : null;
    }

    @Override
    public void set(String key, String value) {
        int version = parseVersion(key);
        EnvInfo info = getEnvInfo();
        if (info == null) {
            throw new IllegalStateException(
                    "env='" + env + "' 不存在于 namespace='" + namespace + "' 的注册信息中");
        }
        info.putCek(version, value);
        writeRegistration(readRegistration());
    }

    @Override
    public boolean setIfAbsent(String key, String value) {
        int version = parseVersion(key);
        String appKey = Constants.buildAppRegKey(namespace);

        String lua =
            "local raw = redis.call('GET', KEYS[1]) " +
            "local version = ARGV[1] " +
            "local cipherText = ARGV[2] " +
            "local targetEnv = ARGV[3] " +
            "if not raw then " +
            "  local newReg = '{\"' .. targetEnv .. '\":{\"ceks\":[{\"version\":' .. version .. ',\"cipherText\":\"' .. cipherText .. '\"}]}}' " +
            "  redis.call('SET', KEYS[1], newReg) " +
            "  return 1 " +
            "end " +
            "local ok, data = pcall(cjson.decode, raw) " +
            "if not ok then return -2 end " +
            "data[targetEnv] = data[targetEnv] or {} " +
            "data[targetEnv].ceks = data[targetEnv].ceks or {} " +
            "for _, entry in ipairs(data[targetEnv].ceks) do " +
            "  if tonumber(entry.version) == tonumber(version) then return 0 end " +
            "end " +
            "table.insert(data[targetEnv].ceks, {version=tonumber(version), cipherText=cipherText}) " +
            "redis.call('SET', KEYS[1], cjson.encode(data)) " +
            "return 1";

        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        Long result = redisTemplate.execute(script, Collections.singletonList(appKey),
                String.valueOf(version), value, env);
        return Long.valueOf(LUA_SUCCESS).equals(result);
    }

    @Override
    public boolean exists(String key) {
        return get(key) != null;
    }

    public int getMaxVersion() {
        EnvInfo info = getEnvInfo();
        return info != null ? info.maxCekVersion() : 0;
    }

    private int parseVersion(String key) {
        int idx = key.lastIndexOf(':');
        if (idx < 0) {
            throw new IllegalArgumentException("无效的 CEK key: " + key);
        }
        return Integer.parseInt(key.substring(idx + 1));
    }
}
