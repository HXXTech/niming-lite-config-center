package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.OnConfigChanged;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 配置 Bean 索引。
 * <p>
 * 在 Spring 容器完全刷新后（{@code ContextRefreshedEvent}）一次性扫描所有 Bean，
 * 建立 configKey → 字段绑定列表 和 configKey → 回调方法列表 两张映射表。
 * <p>
 * {@link ConfigRefresher} 在运行时直接查表，O(1) 定位目标字段和回调方法，
 * 彻底消除每次配置变更时对全量 Bean 的反射扫描开销。
 * <p>
 * 对于 {@link AbstractConfigDrivenHolder} 子类，扫描时自动将其绑定的所有 configKey
 * 注册 {@code rebuild} 内置回调，无需业务方手动添加 {@code @OnConfigChanged}。
 * <p>
 * 加密配置通过 {@link ConfigValue#encrypted()} 标识，索引阶段直接读取该属性。
 *
 * @author sanyecao
 */
public class BeanConfigIndex implements ConfigIndex {

    private static final Logger log = LoggerFactory.getLogger(BeanConfigIndex.class);

    /**
     * static 字段索引（由本类统一扫描，但委托给 StaticConfigIndex 单独管理）。
     */
    private final StaticConfigIndex staticConfigIndex = new StaticConfigIndex();

    /**
     * 已注册到 {@link StaticConfigIndex} 的 static 字段集合，用于去重。
     * <p>
     * 同一个 static 字段可能被多个 Bean 实例（同类或子类）重复扫描到，
     * 若不去重会导致 {@link StaticConfigIndex} 中同一字段出现多条绑定，
     * 进而在注入和刷新时被重复执行。
     * <p>
     * 使用 {@link ConcurrentHashMap#newKeySet()} 保证线程安全（虽然 build 通常在单线程执行，
     * 但与 {@link #purgeDeadEntries()} 可能并发，防御性使用并发集合）。
     */
    private final Set<Field> indexedStaticFields = ConcurrentHashMap.newKeySet();

    /**
     * configKey → 该 key 绑定的所有字段（含所属 Bean 实例）。
     * <p>
     * value 使用 {@link CopyOnWriteArrayList}：{@link ConfigRefresher} 在 Keyspace 监听线程并发读取，
     * {@link #purgeDeadEntries()} 在定时同步线程写入，两者并发操作同一列表时需要线程安全。
     */
    private final Map<String, List<FieldBinding>> fieldIndex = new ConcurrentHashMap<>();

    /**
     * configKey → 该 key 触发的所有回调方法（含所属 Bean 实例）。
     * <p>
     * value 使用 {@link CopyOnWriteArrayList}，理由同上。
     */
    private final Map<String, List<MethodBinding>> callbackIndex = new ConcurrentHashMap<>();

    /**
     * 所有含配置注解的 Bean 及其全部字段绑定（用于全量刷新）。
     * <p>
     * 使用 {@link CopyOnWriteArrayList}，支持 {@link ConfigRefresher} 并发遍历与 {@link #purgeDeadEntries()} 并发清理。
     */
    private final List<FieldBinding> allFieldBindings = new CopyOnWriteArrayList<>();

    /**
     * 所有 {@link AbstractConfigDrivenHolder} 子类 Bean（用于启动时触发首次 rebuild）。
     * <p>
     * 使用 {@link WeakReference} 持有，防止 prototype Bean 被索引强引用导致无法被 GC 回收。
     * 遍历时需通过 {@link WeakReference#get()} 判断 Bean 是否仍存活。
     * <p>
     * 使用 {@link CopyOnWriteArrayList}：{@link #purgeDeadEntries()} 在定时同步线程调用
     * {@code removeIf()}，{@link #getHolderBeans()} 可能在其他线程并发遍历，
     * 若使用普通 {@link ArrayList} 会抛出 {@link java.util.ConcurrentModificationException}。
     */
    private final List<WeakReference<AbstractConfigDrivenHolder<?>>> holderBeans
            = new CopyOnWriteArrayList<>();

    // ── 构建索引 ──────────────────────────────────────────────────────────────

    /**
     * 扫描容器中所有 Bean，构建索引。
     * <p>
     * 应在 {@code ContextRefreshedEvent} 触发后、配置注入完成前调用，
     * 保证索引覆盖所有已注册的 Bean。
     * <p>
     * 返回本次扫描中发现的所有含 {@link ConfigValue} 注解的 Bean 列表，
     * 供调用方（{@code onApplicationEvent}）直接用于全量注入，
     * 避免调用方再次执行 {@code getBeansOfType(Object.class)} 造成二次全量扫描。
     * 返回的列表为局部快照，用完即可丢弃，不会持久持有 Bean 强引用。
     *
     * @param applicationContext Spring 应用上下文
     * @return 含 {@link ConfigValue} 注解的 Bean 列表（强引用快照，仅供本次注入使用）
     */
    public List<Object> build(ApplicationContext applicationContext) {
        fieldIndex.clear();
        callbackIndex.clear();
        allFieldBindings.clear();
        // 必须清空：父子容器或测试场景下 build() 可能被多次调用，
        // 若不清空会导致 holderBeans 重复追加，首次 rebuild 被触发多次。
        holderBeans.clear();
        // static 索引也需要清空
        staticConfigIndex.clear();
        // static 字段去重集合同步清空
        indexedStaticFields.clear();

        Map<String, Object> beans = applicationContext.getBeansOfType(Object.class);
        int fieldCount = 0;
        int callbackCount = 0;
        // 收集有注解的 Bean，供调用方复用，避免二次全量扫描
        List<Object> annotatedBeans = new ArrayList<>(64);

        for (Object bean : beans.values()) {
            int indexed = indexFields(bean);
            fieldCount += indexed;
            callbackCount += indexCallbacks(bean);
            if (indexed > 0) {
                annotatedBeans.add(bean);
            }
            if (bean instanceof AbstractConfigDrivenHolder) {
                holderBeans.add(new WeakReference<>((AbstractConfigDrivenHolder<?>) bean));
            }
        }

        log.info("配置中心索引构建完成：覆盖 {} 个字段绑定，{} 个回调方法，{} 个 Holder，涉及 {} 个 configKey，{} 个含注解 Bean",
                fieldCount, callbackCount, holderBeans.size(), fieldIndex.size(), annotatedBeans.size());
        return annotatedBeans;
    }

    // ── 查询接口 ──────────────────────────────────────────────────────────────

    /**
     * 查询指定 configKey 绑定的所有字段。
     *
     * @return 不可变列表，key 不存在时返回空列表
     */
    public List<FieldBinding> getFieldBindings(String configKey) {
        return fieldIndex.getOrDefault(configKey, Collections.emptyList());
    }

    /**
     * 查询指定 configKey 触发的所有回调方法。
     *
     * @return 不可变列表，key 不存在时返回空列表
     */
    public List<MethodBinding> getCallbackBindings(String configKey) {
        return callbackIndex.getOrDefault(configKey, Collections.emptyList());
    }

    /**
     * 返回所有字段绑定（用于全量刷新）。
     */
    public List<FieldBinding> getAllFieldBindings() {
        return Collections.unmodifiableList(allFieldBindings);
    }

    // ── ConfigIndex 接口实现 ──────────────────────────────────────────────────

    /**
     * {@link BeanConfigIndex} 通过 {@link #build(ApplicationContext)} 自动扫描构建索引，
     * 不支持外部直接添加绑定。
     *
     * @throws UnsupportedOperationException 始终抛出
     */
    @Override
    public void addBinding(FieldBinding binding) {
        throw new UnsupportedOperationException(
                "BeanConfigIndex 通过 build() 自动扫描，不支持外部直接调用 addBinding()");
    }

    @Override
    public List<FieldBinding> getBindings(String configKey) {
        return getFieldBindings(configKey);
    }

    @Override
    public List<FieldBinding> getAllBindings() {
        return getAllFieldBindings();
    }

    /**
     * 返回所有存活的字段绑定（过滤已被 GC 回收的 prototype Bean 对应的实例字段绑定）。
     * <p>
     * static 字段始终存活；实例字段需判断 Bean 实例是否被 GC 回收。
     */
    @Override
    public List<FieldBinding> getAliveBindings() {
        List<FieldBinding> alive = new ArrayList<>(allFieldBindings.size());
        for (FieldBinding binding : allFieldBindings) {
            if (binding.isAlive()) {
                alive.add(binding);
            }
        }
        return Collections.unmodifiableList(alive);
    }

    /**
     * 返回 static 字段索引。
     */
    public StaticConfigIndex getStaticConfigIndex() {
        return staticConfigIndex;
    }

    /**
     * 返回所有存活的 {@link AbstractConfigDrivenHolder} 子类 Bean（用于启动时触发首次 rebuild）。
     * <p>
     * 已被 GC 回收的 prototype Bean 对应的 {@link WeakReference} 会返回 {@code null}，
     * 此处自动过滤，调用方无需关心 Bean 生命周期。
     */
    public List<AbstractConfigDrivenHolder<?>> getHolderBeans() {
        List<AbstractConfigDrivenHolder<?>> alive = new ArrayList<>(holderBeans.size());
        for (WeakReference<AbstractConfigDrivenHolder<?>> ref : holderBeans) {
            AbstractConfigDrivenHolder<?> holder = ref.get();
            if (holder != null) {
                alive.add(holder);
            }
        }
        return Collections.unmodifiableList(alive);
    }

    /**
     * 清理索引中已被 GC 回收的 prototype Bean 死条目。
     * <p>
     * prototype Bean 被回收后，其对应的 {@link FieldBinding} / {@link MethodBinding} /
     * {@link WeakReference} 包装对象仍强引用在各集合中，不会自动移除，长期积累会造成内存膨胀。
     * 本方法遍历四处集合，移除所有 {@code beanRef.get() == null} 的死条目。
     * <p>
     * 由 {@link ConfigRefresher#refreshAll()} 在每次全量同步时调用，无需单独调度。
     *
     * @return 本次清理的死条目总数
     */
    public int purgeDeadEntries() {
        int count = 0;

        // 清理 allFieldBindings。
        // CopyOnWriteArrayList.removeIf 每次调用都会复制整个底层数组，
        // 在绑定数量较多时（如数百个字段）会产生大对象分配。
        // 改为：先用 ArrayList 过滤出存活条目，再整体替换 COWAL，只触发一次数组复制。
        int before = allFieldBindings.size();
        List<FieldBinding> aliveBindings = new ArrayList<>(before);
        for (FieldBinding b : allFieldBindings) {
            if (b.isAlive()) {
                aliveBindings.add(b);
            }
        }
        if (aliveBindings.size() < before) {
            allFieldBindings.clear();
            allFieldBindings.addAll(aliveBindings);
        }
        count += before - aliveBindings.size();

        // 清理 fieldIndex 各 key 下的列表，移除空列表对应的 key
        for (java.util.Iterator<Map.Entry<String, List<FieldBinding>>> it =
                fieldIndex.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, List<FieldBinding>> entry = it.next();
            List<FieldBinding> list = entry.getValue();
            int sizeBefore = list.size();
            List<FieldBinding> aliveList = new ArrayList<>(sizeBefore);
            for (FieldBinding b : list) {
                if (b.isAlive()) {
                    aliveList.add(b);
                }
            }
            if (aliveList.size() < sizeBefore) {
                list.clear();
                list.addAll(aliveList);
            }
            count += sizeBefore - aliveList.size();
            if (list.isEmpty()) {
                it.remove();
            }
        }

        // 清理 callbackIndex 各 key 下的列表，移除空列表对应的 key
        for (java.util.Iterator<Map.Entry<String, List<MethodBinding>>> it =
                callbackIndex.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, List<MethodBinding>> entry = it.next();
            List<MethodBinding> list = entry.getValue();
            int sizeBefore = list.size();
            List<MethodBinding> aliveList = new ArrayList<>(sizeBefore);
            for (MethodBinding b : list) {
                if (b.isAlive()) {
                    aliveList.add(b);
                }
            }
            if (aliveList.size() < sizeBefore) {
                list.clear();
                list.addAll(aliveList);
            }
            count += sizeBefore - aliveList.size();
            if (list.isEmpty()) {
                it.remove();
            }
        }

        // 清理 holderBeans 中已回收的 WeakReference（同样避免 removeIf 的数组复制）
        int holderBefore = holderBeans.size();
        List<WeakReference<AbstractConfigDrivenHolder<?>>> aliveHolders = new ArrayList<>(holderBefore);
        for (WeakReference<AbstractConfigDrivenHolder<?>> ref : holderBeans) {
            if (ref.get() != null) {
                aliveHolders.add(ref);
            }
        }
        if (aliveHolders.size() < holderBefore) {
            holderBeans.clear();
            holderBeans.addAll(aliveHolders);
        }
        count += holderBefore - aliveHolders.size();

        return count;
    }

    // ── 内部扫描逻辑 ──────────────────────────────────────────────────────────

    private int indexFields(Object bean) {
        int count = 0;
        for (Field field : ReflectionUtils.getAllFields(bean.getClass())) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            if (cv != null) {
                FieldBinding binding = new FieldBinding(bean, field, cv.value(), cv.encrypted());
                // static 字段分发到 StaticConfigIndex，实例字段留在本类。
                // static 字段去重：同一字段可能被多个 Bean 实例重复扫描，只注册一次。
                if (binding.isStatic()) {
                    if (indexedStaticFields.add(field)) {
                        staticConfigIndex.addBinding(binding);
                    }
                } else {
                    fieldIndex.computeIfAbsent(cv.value(), k -> new CopyOnWriteArrayList<>()).add(binding);
                    allFieldBindings.add(binding);
                }
                count++;
            }
        }
        return count;
    }

    private int indexCallbacks(Object bean) {
        int count = 0;

        // 扫描 @OnConfigChanged 注解方法
        for (Method method : ReflectionUtils.getAllMethods(bean.getClass())) {
            OnConfigChanged ann = method.getAnnotation(OnConfigChanged.class);
            if (ann == null) {
                continue;
            }
            // 预先设置可访问，避免每次回调时重复调用 setAccessible
            method.setAccessible(true);
            for (String key : ann.keys()) {
                callbackIndex.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>())
                        .add(new MethodBinding(bean, method));
                count++;
            }
        }

        // AbstractConfigDrivenHolder 子类：为其绑定的每个 configKey 自动注册 rebuild 回调。
        // 直接扫描该 Bean 的字段获取 configKey，而非遍历全局 fieldIndex：
        //   1. 避免 O(N×M) 复杂度（N 个 key × M 个 binding 的 stream 过滤）；
        //   2. 同时覆盖 static 字段（static 字段被分发到 staticConfigIndex，不在 fieldIndex 中，
        //      若遍历 fieldIndex 会遗漏 static 字段对应的 rebuild 回调）。
        if (bean instanceof AbstractConfigDrivenHolder) {
            try {
                Method rebuildMethod = AbstractConfigDrivenHolder.class.getMethod("rebuild");
                for (Field field : ReflectionUtils.getAllFields(bean.getClass())) {
                    ConfigValue cv = field.getAnnotation(ConfigValue.class);
                    if (cv != null) {
                        callbackIndex.computeIfAbsent(cv.value(), k -> new CopyOnWriteArrayList<>())
                                .add(new MethodBinding(bean, rebuildMethod));
                        count++;
                    }
                }
            } catch (NoSuchMethodException e) {
                // rebuild 是 AbstractConfigDrivenHolder 的 public final 方法，不会走到这里
                log.error("获取 rebuild 方法失败，Holder 自动重建将不生效: {}",
                        bean.getClass().getSimpleName(), e);
            }
        }

        return count;
    }

    // ── 数据结构 ──────────────────────────────────────────────────────────────

    /**
     * 字段绑定：记录 Bean 实例、字段、configKey 及是否为加密配置。
     * <p>
     * Bean 实例通过 {@link WeakReference} 持有，防止 prototype Bean 被索引强引用导致无法被 GC 回收。
     * 对于 static 字段，不持有 Bean 引用，{@link #getBean()} 始终返回 {@code null}，
     * 但 {@link #isAlive()} 始终返回 {@code true}（static 字段永生）。
     */
    public static class FieldBinding {
        private final WeakReference<Object> beanRef;
        private final boolean isStatic;
        public final Field field;
        public final String configKey;
        public final boolean isEncrypted;

        public FieldBinding(Object bean, Field field, String configKey, boolean isEncrypted) {
            this.isStatic = java.lang.reflect.Modifier.isStatic(field.getModifiers());
            // static 字段不持有 bean 引用
            this.beanRef = isStatic ? null : new WeakReference<>(bean);
            this.field = field;
            this.configKey = configKey;
            this.isEncrypted = isEncrypted;
            // 预先设置可访问，避免每次刷新时重复调用 setAccessible
            field.setAccessible(true);
        }

        /**
         * 获取绑定的 Bean 实例。
         * <p>
         * 对于 static 字段，返回 {@code null}。
         *
         * @return Bean 实例，若已被 GC 回收或为 static 字段则返回 {@code null}
         */
        public Object getBean() {
            return isStatic ? null : (beanRef != null ? beanRef.get() : null);
        }

        /**
         * 判断绑定的字段是否仍存活。
         * <p>
         * static 字段始终存活；实例字段需判断 Bean 实例是否被 GC 回收。
         */
        public boolean isAlive() {
            return isStatic || (beanRef != null && beanRef.get() != null);
        }

        /**
         * 判断是否为 static 字段。
         */
        public boolean isStatic() {
            return isStatic;
        }
    }

    /**
     * 回调方法绑定：记录 Bean 实例和方法。
     * <p>
     * Bean 实例通过 {@link WeakReference} 持有，防止 prototype Bean 被索引强引用导致无法被 GC 回收。
     * 使用前应先调用 {@link #getBean()} 并判断返回值是否为 {@code null}。
     */
    public static class MethodBinding {
        private final WeakReference<Object> beanRef;
        public final Method method;

        public MethodBinding(Object bean, Method method) {
            this.beanRef = new WeakReference<>(bean);
            this.method = method;
        }

        /**
         * 获取绑定的 Bean 实例。
         *
         * @return Bean 实例，若已被 GC 回收则返回 {@code null}
         */
        public Object getBean() {
            return beanRef.get();
        }

        /**
         * 判断绑定的 Bean 是否仍存活（未被 GC 回收）。
         */
        public boolean isAlive() {
            return beanRef.get() != null;
        }
    }
}
