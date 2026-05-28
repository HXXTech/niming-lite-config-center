package study.niming.lite.config.center.api;

/**
 * 配置上下文接口，提供主动查询配置的能力。
 *
 * @author sanyecao
 */
public interface ConfigContext {

    /**
     * 根据配置 Key 获取配置值。
     *
     * @param key 配置 Key（不含 namespace 前缀）
     * @return 配置值，不存在时返回 {@code null}
     */
    String get(String key);

    /**
     * 根据配置 Key 获取配置值，不存在时返回默认值。
     *
     * @param key          配置 Key（不含 namespace 前缀）
     * @param defaultValue 默认值
     * @return 配置值，不存在时返回默认值
     */
    String get(String key, String defaultValue);

    /**
     * 获取加密配置的明文值。
     *
     * @param key 配置 Key（不含 namespace 前缀）
     * @return 解密后的明文值，不存在时返回 {@code null}
     */
    String getSecure(String key);

    /**
     * 获取加密配置的明文值，不存在时返回默认值。
     *
     * @param key          配置 Key（不含 namespace 前缀）
     * @param defaultValue 默认值（明文）
     * @return 解密后的明文值，不存在时返回默认值
     */
    String getSecure(String key, String defaultValue);

    /**
     * 判断配置 Key 是否存在。
     *
     * @param key 配置 Key（不含 namespace 前缀）
     * @return true 表示存在，false 表示不存在
     */
    boolean exists(String key);

    /**
     * 仅从 Redis 查询配置原始值，不走本地缓存降级链。
     * <p>
     * 用于刷新场景判断 key 是否在 Redis 中真实存在（含过期检测）：
     * 若 Redis 中 key 不存在或已过期，返回 {@code null}，调用方应保留字段当前值。
     * 若 Redis 不可用（熔断状态），同样返回 {@code null}。
     *
     * @param key 配置 Key（不含 namespace 前缀）
     * @return Redis 中的原始值，不存在或不可用时返回 {@code null}
     */
    String getFromRedisOnly(String key);
}
