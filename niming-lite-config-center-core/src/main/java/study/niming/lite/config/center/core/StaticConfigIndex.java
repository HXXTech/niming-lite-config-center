package study.niming.lite.config.center.core;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * static 字段配置索引。
 * <p>
 * 专门管理 {@link ConfigValue} 标注的 static 字段绑定。
 * static 字段属于类而非实例，不受 GC 影响，因此无需清理死条目。
 * <p>
 * 实现 {@link ConfigIndex} 接口，与 {@link BeanConfigIndex}（实例字段索引）配合使用。
 *
 * @author sanyecao
 */
public class StaticConfigIndex implements ConfigIndex {

    private final Map<String, List<BeanConfigIndex.FieldBinding>> index = new ConcurrentHashMap<>();
    private final List<BeanConfigIndex.FieldBinding> allBindings = new CopyOnWriteArrayList<>();

    @Override
    public void addBinding(BeanConfigIndex.FieldBinding binding) {
        index.computeIfAbsent(binding.configKey, k -> new CopyOnWriteArrayList<>()).add(binding);
        allBindings.add(binding);
    }

    @Override
    public List<BeanConfigIndex.FieldBinding> getBindings(String configKey) {
        return index.getOrDefault(configKey, Collections.emptyList());
    }

    @Override
    public List<BeanConfigIndex.FieldBinding> getAllBindings() {
        return Collections.unmodifiableList(allBindings);
    }

    @Override
    public List<BeanConfigIndex.FieldBinding> getAliveBindings() {
        // static 字段永生，全部返回
        return Collections.unmodifiableList(allBindings);
    }

    @Override
    public int purgeDeadEntries() {
        // static 字段无死条目，无需清理
        return 0;
    }

    /**
     * 清空所有索引。
     */
    public void clear() {
        index.clear();
        allBindings.clear();
    }
}
