package study.niming.lite.config.center.api;

/**
 * 配置驱动持有者接口。
 *
 * @param <T> 持有对象的类型
 * @author sanyecao
 */
public interface ConfigDrivenHolder<T> {

    /**
     * 获取持有对象。
     *
     * @return 持有对象，可能为 {@code null}（尚未初始化）
     */
    T get();

    /**
     * 获取持有对象，若尚未初始化则抛出异常。
     *
     * @return 持有对象（不为 null）
     * @throws IllegalStateException 持有对象尚未初始化
     */
    T require();
}
