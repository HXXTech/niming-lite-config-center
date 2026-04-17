package study.niming.lite.config.center.api;

/**
 * 配置上下文接口，提供主动查询配置的能力。
 * <p>
 * 适用于无法使用字段注入的场景，例如 {@code @Prototype} Bean 或动态 Key 查询。
 * <p>
 * 使用示例：
 * <pre>
 * {@literal @}Autowired
 * private ConfigContext configContext;
 *
 * String value = configContext.get("some.config.key");
 * </pre>
 */
public interface ConfigContext {

    /**
     * 获取普通配置值（明文）。
     *
     * @param key 配置 Key（不含 namespace 前缀）
     * @return 配置值，不存在时返回 null
     */
    String get(String key);

    /**
     * 获取普通配置值，不存在时返回默认值。
     *
     * @param key          配置 Key
     * @param defaultValue 默认值
     * @return 配置值或默认值
     */
    String get(String key, String defaultValue);

    /**
     * 获取加密配置值（自动解密后返回明文）。
     *
     * @param key 配置 Key（不含 namespace 前缀）
     * @return 解密后的明文，不存在时返回 null
     */
    String getSecure(String key);

    /**
     * 获取加密配置值，不存在时返回默认值。
     *
     * @param key          配置 Key
     * @param defaultValue 默认值（明文）
     * @return 解密后的明文或默认值
     */
    String getSecure(String key, String defaultValue);

    /**
     * 判断指定 Key 是否存在（不区分明文/密文）。
     *
     * @param key 配置 Key
     * @return true 表示存在
     */
    boolean exists(String key);
}
