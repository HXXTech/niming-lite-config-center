package study.niming.lite.config.center.core;

import study.niming.lite.config.center.api.ConfigDrivenHolder;

/**
 * 配置驱动持有者抽象基类。
 * <p>
 * 业务方继承此类，实现 {@link #buildInstance()} 方法描述"如何用当前配置构建对象"，
 * 配置中心底层负责在配置变更后自动调用 {@link #rebuild()} 重建持有对象，
 * 业务方无需关心线程安全、变更监听、重建时机等细节。
 *
 * <h3>使用示例</h3>
 * <pre>{@code
 * @Component
 * public class AlipayClientHolder extends AbstractConfigDrivenHolder<AlipayClient> {
 *
 *     @ConfigValue("alipay.app-id")
 *     private String appId;
 *
 *     @ConfigValue("alipay.private-key")
 *     private String privateKey;
 *
 *     @Override
 *     protected AlipayClient buildInstance() {
 *         return new DefaultAlipayClient(appId, privateKey);
 *     }
 * }
 * }</pre>
 *
 * <h3>生命周期</h3>
 * <ol>
 *   <li>Spring 容器启动，字段注入完成后，配置中心自动调用一次 {@link #rebuild()}，完成首次构建</li>
 *   <li>任意绑定的 configKey 发生变更时，配置中心在字段刷新完成后自动调用 {@link #rebuild()}</li>
 * </ol>
 *
 * @param <T> 持有对象的类型
 * @author sanyecao
 */
public abstract class AbstractConfigDrivenHolder<T> implements ConfigDrivenHolder<T> {

    private volatile T instance;

    /**
     * 钩子方法：基于当前字段值构建持有对象。
     * <p>
     * 由配置中心在适当时机调用，业务方只需实现构建逻辑，无需关心调用时机。
     * 此方法被调用时，所有 {@code @ConfigValue}（含 {@code encrypted = true}）字段均已是最新值。
     *
     * @return 新构建的持有对象，不应返回 null（返回 null 会导致 {@link #require()} 抛出异常）
     */
    protected abstract T buildInstance();

    /**
     * 持有者名称，用于日志和异常信息。
     * <p>
     * 默认返回类的简单名称，子类可覆盖以提供更具业务含义的名称。
     */
    protected String holderName() {
        return getClass().getSimpleName();
    }

    /**
     * 重建持有对象。
     * <p>
     * 由配置中心在字段刷新完成后自动调用，业务方无需手动调用。
     * 使用 volatile 写保证新对象对所有线程立即可见。
     */
    public final void rebuild() {
        this.instance = buildInstance();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public T get() {
        return instance;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException 持有对象尚未初始化（{@link #buildInstance()} 尚未被调用或返回了 null）
     */
    @Override
    public T require() {
        T t = instance;
        if (t == null) {
            throw new IllegalStateException(
                    holderName() + " 持有对象尚未初始化，请检查相关配置是否正确");
        }
        return t;
    }
}
