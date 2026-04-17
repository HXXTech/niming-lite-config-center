package study.niming.lite.config.center.api;

/**
 * 配置持久化扩展接口。
 * <p>
 * 内置实现：{@code LocalYamlPersistent}（本地 YAML 降级缓存，order=100）。
 * <p>
 * 自定义实现：实现本接口并声明为 Spring Bean，即可自动注册到加载链，无需额外配置。
 * <p>
 * 示例（对接 MySQL）：
 * <pre>
 * {@literal @}Component
 * public class MysqlConfigPersistent implements ConfigPersistent {
 *     public String load(String namespace, String key) { ... }
 *     public void save(String namespace, String key, String value) { ... }
 *     public void delete(String namespace, String key) { ... }
 *     public int order() { return 50; }  // 优先级高于本地 YAML
 * }
 * </pre>
 */
public interface ConfigPersistent {

    /**
     * 读取指定 key 的配置值。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @return 配置值，不存在时返回 null
     */
    String load(String namespace, String key);

    /**
     * 写入配置值（用于本地缓存同步）。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @param value     配置值（普通配置为明文，加密配置为密文）
     */
    void save(String namespace, String key, String value);

    /**
     * 删除配置。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     */
    void delete(String namespace, String key);

    /**
     * 优先级，数值越小优先级越高（在加载链中越靠前）。
     *
     * @return 优先级数值
     */
    int order();
}
