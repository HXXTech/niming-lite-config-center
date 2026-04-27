package study.niming.lite.config.center.api;

/**
 * 配置驱动持有者接口。
 *
 * @param <T> 持有对象的类型
 */
public interface ConfigDrivenHolder<T> {

    T get();

    T require();
}
