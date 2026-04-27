package study.niming.lite.config.center.api;

/**
 * 配置持久化扩展接口。
 */
public interface ConfigPersistent {

    String load(String namespace, String key);

    void save(String namespace, String key, String value);

    void delete(String namespace, String key);

    int order();
}
