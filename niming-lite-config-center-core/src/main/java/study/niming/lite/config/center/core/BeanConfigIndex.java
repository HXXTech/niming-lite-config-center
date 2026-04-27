package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.EncryptedValue;
import study.niming.lite.config.center.annotation.OnConfigChanged;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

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
 */
public class BeanConfigIndex {

    private static final Logger log = LoggerFactory.getLogger(BeanConfigIndex.class);

    /**
     * configKey → 该 key 绑定的所有字段（含所属 Bean 实例）。
     */
    private final Map<String, List<FieldBinding>> fieldIndex = new ConcurrentHashMap<>();

    /**
     * configKey → 该 key 触发的所有回调方法（含所属 Bean 实例）。
     */
    private final Map<String, List<MethodBinding>> callbackIndex = new ConcurrentHashMap<>();

    /**
     * 所有含配置注解的 Bean 及其全部字段绑定（用于全量刷新）。
     */
    private final List<FieldBinding> allFieldBindings = new ArrayList<>();

    /**
     * 所有 {@link AbstractConfigDrivenHolder} 子类 Bean（用于启动时触发首次 rebuild）。
     */
    private final List<AbstractConfigDrivenHolder<?>> holderBeans = new ArrayList<>();

    // ── 构建索引 ──────────────────────────────────────────────────────────────

    /**
     * 扫描容器中所有 Bean，构建索引。
     * <p>
     * 应在 {@code ContextRefreshedEvent} 触发后、配置注入完成前调用，
     * 保证索引覆盖所有已注册的 Bean。
     *
     * @param applicationContext Spring 应用上下文
     */
    public void build(ApplicationContext applicationContext) {
        fieldIndex.clear();
        callbackIndex.clear();
        allFieldBindings.clear();

        Map<String, Object> beans = applicationContext.getBeansOfType(Object.class);
        int fieldCount = 0;
        int callbackCount = 0;

        for (Object bean : beans.values()) {
            fieldCount += indexFields(bean);
            callbackCount += indexCallbacks(bean);
            if (bean instanceof AbstractConfigDrivenHolder) {
                holderBeans.add((AbstractConfigDrivenHolder<?>) bean);
            }
        }

        log.info("配置中心索引构建完成：覆盖 {} 个字段绑定，{} 个回调方法，{} 个 Holder，涉及 {} 个 configKey",
                fieldCount, callbackCount, holderBeans.size(), fieldIndex.size());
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

    /**
     * 返回所有 {@link AbstractConfigDrivenHolder} 子类 Bean（用于启动时触发首次 rebuild）。
     */
    public List<AbstractConfigDrivenHolder<?>> getHolderBeans() {
        return Collections.unmodifiableList(holderBeans);
    }

    // ── 内部扫描逻辑 ──────────────────────────────────────────────────────────

    private int indexFields(Object bean) {
        int count = 0;
        for (Field field : ReflectionUtils.getAllFields(bean.getClass())) {
            ConfigValue cv = field.getAnnotation(ConfigValue.class);
            EncryptedValue ev = field.getAnnotation(EncryptedValue.class);

            if (cv != null) {
                FieldBinding binding = new FieldBinding(bean, field, cv.value(), false);
                fieldIndex.computeIfAbsent(cv.value(), k -> new ArrayList<>()).add(binding);
                allFieldBindings.add(binding);
                count++;
            } else if (ev != null) {
                FieldBinding binding = new FieldBinding(bean, field, ev.value(), true);
                fieldIndex.computeIfAbsent(ev.value(), k -> new ArrayList<>()).add(binding);
                allFieldBindings.add(binding);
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
            if (ann == null) continue;
            // 预先设置可访问，避免每次回调时重复调用 setAccessible
            method.setAccessible(true);
            for (String key : ann.keys()) {
                callbackIndex.computeIfAbsent(key, k -> new ArrayList<>())
                        .add(new MethodBinding(bean, method));
                count++;
            }
        }

        // AbstractConfigDrivenHolder 子类：为其绑定的每个 configKey 自动注册 rebuild 回调
        if (bean instanceof AbstractConfigDrivenHolder) {
            try {
                Method rebuildMethod = AbstractConfigDrivenHolder.class.getMethod("rebuild");
                // 遍历该 Bean 已索引的所有 configKey，逐一注册内置 rebuild 回调
                for (Map.Entry<String, List<FieldBinding>> entry : fieldIndex.entrySet()) {
                    boolean belongsToThisBean = entry.getValue().stream()
                            .anyMatch(fb -> fb.bean == bean);
                    if (belongsToThisBean) {
                        callbackIndex.computeIfAbsent(entry.getKey(), k -> new ArrayList<>())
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
     */
    public static class FieldBinding {
        public final Object bean;
        public final Field field;
        public final String configKey;
        public final boolean isEncrypted;

        public FieldBinding(Object bean, Field field, String configKey, boolean isEncrypted) {
            this.bean = bean;
            this.field = field;
            this.configKey = configKey;
            this.isEncrypted = isEncrypted;
            // 预先设置可访问，避免每次刷新时重复调用 setAccessible
            field.setAccessible(true);
        }
    }

    /**
     * 回调方法绑定：记录 Bean 实例和方法。
     */
    public static class MethodBinding {
        public final Object bean;
        public final Method method;

        public MethodBinding(Object bean, Method method) {
            this.bean = bean;
            this.method = method;
        }
    }
}
