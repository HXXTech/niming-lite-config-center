package study.niming.lite.config.center.security;

/**
 * CEK（配置加密密钥）存储接口。
 * <p>
 * 抽象 CEK 的持久化读写操作，解耦 {@link CekManager} 对具体存储实现（如 Redis）的依赖。
 * <p>
 * 默认实现由 {@code config-center-core} 模块提供（基于 Spring Data Redis）；
 * 业务方也可自行实现，例如接入 KMS、数据库等存储后端。
 *
 * @author sanyecao
 */
public interface CekStore {

    /**
     * 读取指定 Key 对应的值。
     *
     * @param key 完整存储 Key（含 namespace 前缀）
     * @return 存储的字符串值，Key 不存在时返回 {@code null}
     */
    String get(String key);

    /**
     * 写入 Key-Value 对。
     *
     * @param key   完整存储 Key（含 namespace 前缀）
     * @param value 待存储的字符串值
     */
    void set(String key, String value);

    /**
     * 仅当 Key 不存在时写入 Key-Value 对。
     *
     * @param key   完整存储 Key（含 namespace 前缀）
     * @param value 待存储的字符串值
     * @return {@code true} 表示本实例完成了初始化写入；{@code false} 表示 Key 已存在，未执行写入
     */
    boolean setIfAbsent(String key, String value);

    /**
     * 判断指定 Key 是否存在。
     *
     * @param key 完整存储 Key（含 namespace 前缀）
     * @return {@code true} 表示 Key 存在
     */
    boolean exists(String key);
}
