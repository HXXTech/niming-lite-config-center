package study.niming.lite.config.center.core;

import java.util.List;

/**
 * 配置索引接口。
 * <p>
 * 统一处理 {@link ConfigValue} 字段的索引管理，
 * 由 {@link BeanConfigIndex}（实例字段）和 {@link StaticConfigIndex}（static 字段）分别实现。
 *
 * @author sanyecao
 */
public interface ConfigIndex {
    /**
     * 注册字段绑定。
     *
     * @param binding 字段绑定信息
     */
    void addBinding(BeanConfigIndex.FieldBinding binding);

    /**
     * 根据 configKey 查询所有绑定的字段。
     *
     * @param configKey 配置 Key
     * @return 绑定字段列表，不存在时返回空列表
     */
    List<BeanConfigIndex.FieldBinding> getBindings(String configKey);

    /**
     * 返回所有绑定的字段（用于全量刷新）。
     *
     * @return 所有绑定字段列表
     */
    List<BeanConfigIndex.FieldBinding> getAllBindings();

    /**
     * 返回所有存活的绑定（实例字段需过滤已 GC 回收的，static 字段始终存活）。
     *
     * @return 存活绑定列表
     */
    List<BeanConfigIndex.FieldBinding> getAliveBindings();

    /**
     * 清理索引中已死亡的条目。
     * @return 本次清理的死条目总数
     */
    int purgeDeadEntries();
}
