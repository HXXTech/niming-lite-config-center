package niming.lite.config.center.common.model;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 应用注册信息数据模型 — 零 Map，全强类型。
 * <p>
 * JSON 序列化为 env-keyed 格式：{@code {"prod":{...},"staging":{...}}}。
 * 通过 {@code @JsonAnySetter} 将动态 env 名映射到内部 {@code envMap}。
 * <p>
 * <b>env 名动态性说明</b>：由于 env 名称（prod、staging 等）由用户自定义，无法定义为固定字段，
 * 因此使用 {@code @JsonAnySetter} + {@code Map<String, EnvInfo>} 是合理的设计，
 * 与"零 Map"目标并不矛盾（此处 Map 承担的是动态 key 的序列化适配职责，而非业务数据容器）。
 *
 * @author sanyecao
 */
public class AppRegistration {

    private final Map<String, EnvInfo> envMap = new LinkedHashMap<>(8);

    /**
     * 添加一个 env 的注册信息。
     *
     * @param env  环境名（如 prod、staging）
     * @param info 该 env 的注册信息
     */
    @JsonAnySetter
    public void putEnv(String env, EnvInfo info) {
        this.envMap.put(env, info);
    }

    @JsonAnyGetter
    public Map<String, EnvInfo> getEnvMap() {
        return envMap;
    }

    /**
     * 按 env 名获取注册信息。
     *
     * @param env 环境名
     * @return 注册信息，不存在时返回 null
     */
    @JsonIgnore
    public EnvInfo getEnv(String env) {
        return envMap.get(env);
    }

    /**
     * 获取所有已注册的 env 名。
     *
     * @return env 名集合
     */
    @JsonIgnore
    public Set<String> getEnvNames() {
        return envMap.keySet();
    }

    /**
     * 判断是否无任何注册信息。
     *
     * @return true 表示空
     */
    @JsonIgnore
    public boolean isEmpty() {
        return envMap.isEmpty();
    }

    /**
     * 按 assignedDb 反查匹配的 EnvInfo。
     * <p>客户端知道自己连接的 DB 编号，通过此方法找到对应的 env。
     *
     * @param assignedDb 分配的 Redis DB 编号
     * @return 匹配的 EnvInfo，不存在时返回 null
     */
    @JsonIgnore
    public EnvInfo findByAssignedDb(int assignedDb) {
        for (EnvInfo info : envMap.values()) {
            if (info.getAssignedDb() != null && info.getAssignedDb() == assignedDb) {
                return info;
            }
        }
        return null;
    }
}
