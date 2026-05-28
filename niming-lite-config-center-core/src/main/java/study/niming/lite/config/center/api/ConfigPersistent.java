package study.niming.lite.config.center.api;

/**
 * 配置持久化扩展接口。
 * <p>
 * 读写路径说明：
 * <ul>
 *   <li>{@link #save}：由正常读取路径（Redis 成功读取后回填）调用，用于维护本地降级缓存。</li>
 *   <li>{@link #saveOnRefresh}：由配置刷新路径（Keyspace 通知 / 定时同步）调用，
 *       默认为空实现，不写本地缓存。内置的 {@code LocalYamlPersistent} 覆写此方法，
 *       保证刷新时同步更新本地 YAML。自定义实现若写操作较重，
 *       可选择不覆写此方法，避免刷新路径受到影响。</li>
 * </ul>
 *
 * @author sanyecao
 */
public interface ConfigPersistent {

    /**
     * 从持久化存储加载配置值。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @return 配置值，不存在时返回 {@code null}
     */
    String load(String namespace, String key);

    /**
     * 将配置值保存到持久化存储。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @param value     配置值
     */
    void save(String namespace, String key, String value);

    /**
     * 配置刷新路径专用写入（Keyspace 通知 / 定时同步触发）。
     * <p>
     * 默认为空实现：自定义 {@link ConfigPersistent} 实现无需关心刷新路径，
     * 只有明确需要在刷新时同步本地缓存的实现才覆写此方法。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @param value     最新配置值（明文或密文）
     */
    default void saveOnRefresh(String namespace, String key, String value) {
        // 默认不写本地，自定义实现可按需覆写
    }

    /**
     * 从持久化存储删除配置。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     */
    void delete(String namespace, String key);

    /**
     * 返回持久化实现优先级，数字越小优先级越高。
     *
     * @return 优先级序号
     */
    int order();
}
