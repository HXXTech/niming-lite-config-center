package study.niming.lite.config.center.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 反射工具类。
 * <p>
 * 提取 {@link ConfigRefresher} 和 {@link ConfigInjector} 中重复的反射辅助方法，
 * 统一维护，避免逻辑分散。
 */
final class ReflectionUtils {

    private ReflectionUtils() {
        // 工具类，禁止实例化
    }

    /**
     * 获取指定类及其所有父类（不含 {@link Object}）声明的全部字段。
     *
     * @param clazz 目标类
     * @return 字段列表（父类字段排在子类字段之后）
     */
    static List<Field> getAllFields(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            fields.addAll(Arrays.asList(current.getDeclaredFields()));
            current = current.getSuperclass();
        }
        return fields;
    }

    /**
     * 获取指定类及其所有父类（不含 {@link Object}）声明的全部方法。
     *
     * @param clazz 目标类
     * @return 方法列表
     */
    static List<Method> getAllMethods(Class<?> clazz) {
        List<Method> methods = new ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            methods.addAll(Arrays.asList(current.getDeclaredMethods()));
            current = current.getSuperclass();
        }
        return methods;
    }
}
