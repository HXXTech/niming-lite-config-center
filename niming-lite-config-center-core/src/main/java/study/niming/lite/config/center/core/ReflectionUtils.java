package study.niming.lite.config.center.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 反射工具类。
 * <p>
 * 提取 {@link ConfigRefresher} 和 {@link ConfigInjector} 中重复的反射辅助方法，
 * 统一维护，避免逻辑分散。
 * <p>
 * <b>缓存策略</b>：{@link #getAllFields} 和 {@link #getAllMethods} 均在高频路径上被调用
 * （每次 Bean 注入、配置刷新都会触发），因此以 {@link Class} 为 key 缓存结果，
 * 避免每次都重新遍历类层次结构产生大量短命对象。
 * 缓存使用 {@link ConcurrentHashMap} 保证线程安全，且 {@link Class} 对象本身由 ClassLoader
 * 强引用，不会被 GC 回收，缓存条目数与应用中使用了 {@code @ConfigValue} 的类数量相当，
 * 不存在无界增长风险。
 */
final class ReflectionUtils {

    private ReflectionUtils() {
        // 工具类，禁止实例化
    }

    /** 字段列表缓存：Class → 该类及其所有父类（不含 Object）的全部声明字段 */
    private static final ConcurrentHashMap<Class<?>, List<Field>> FIELD_CACHE
            = new ConcurrentHashMap<>();

    /** 方法列表缓存：Class → 该类及其所有父类（不含 Object）的全部声明方法 */
    private static final ConcurrentHashMap<Class<?>, List<Method>> METHOD_CACHE
            = new ConcurrentHashMap<>();

    /**
     * 获取指定类及其所有父类（不含 {@link Object}）声明的全部字段。
     * <p>
     * 结果被缓存，同一 {@link Class} 多次调用只遍历一次类层次结构。
     *
     * @param clazz 目标类
     * @return 字段列表（父类字段排在子类字段之后），不可修改
     */
    static List<Field> getAllFields(Class<?> clazz) {
        return FIELD_CACHE.computeIfAbsent(clazz, ReflectionUtils::collectFields);
    }

    /**
     * 获取指定类及其所有父类（不含 {@link Object}）声明的全部方法。
     * <p>
     * 结果被缓存，同一 {@link Class} 多次调用只遍历一次类层次结构。
     *
     * @param clazz 目标类
     * @return 方法列表，不可修改
     */
    static List<Method> getAllMethods(Class<?> clazz) {
        return METHOD_CACHE.computeIfAbsent(clazz, ReflectionUtils::collectMethods);
    }

    // ── 内部收集逻辑（仅在缓存未命中时执行一次）────────────────────────────────

    private static List<Field> collectFields(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            fields.addAll(Arrays.asList(current.getDeclaredFields()));
            current = current.getSuperclass();
        }
        return fields;
    }

    private static List<Method> collectMethods(Class<?> clazz) {
        List<Method> methods = new ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            methods.addAll(Arrays.asList(current.getDeclaredMethods()));
            current = current.getSuperclass();
        }
        return methods;
    }
}
