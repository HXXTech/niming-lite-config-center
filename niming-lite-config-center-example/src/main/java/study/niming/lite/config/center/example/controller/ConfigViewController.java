package study.niming.lite.config.center.example.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.annotation.EagerValue;
import study.niming.lite.config.center.core.AbstractConfigDrivenHolder;
import study.niming.lite.config.center.example.config.OnConfigChangedExample;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * 配置查看 REST 接口。
 * <p>
 * 提供两个端点：
 * <ul>
 *   <li>{@code GET /api/config/list} — 列出所有含 @ConfigValue / @EagerValue 的 Bean 及其字段值</li>
 *   <li>{@code GET /api/config/view?class=ClassName&field=fieldName} — 查看指定类指定字段的值</li>
 * </ul>
 *
 * @author sanyecao
 */
@RestController
@RequestMapping("/api/config")
public class ConfigViewController {

    @Autowired
    private ApplicationContext applicationContext;

    /**
     * 列出所有配置类及其字段值。
     * <p>
     * 遍历 Spring 容器中所有 Bean，反射扫描 @ConfigValue / @EagerValue 注解的字段，
     * 按注解类型分组返回。
     */
    @GetMapping("/list")
    public Map<String, Object> listAll() {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> configValueBeans = new ArrayList<>();
        List<Map<String, Object>> eagerValueBeans = new ArrayList<>();
        List<Map<String, Object>> holderBeans = new ArrayList<>();
        List<Map<String, Object>> callbackBeans = new ArrayList<>();

        for (String beanName : applicationContext.getBeanDefinitionNames()) {
            // 跳过框架内部 Bean
            if (beanName.startsWith("org.springframework") || beanName.startsWith("spring.")) {
                continue;
            }
            Object bean = applicationContext.getBean(beanName);

            // 跳过 AOP 代理（getTargetSource）
            Class<?> beanClass = bean.getClass();
            if (beanClass.getName().contains("CGLIB") || beanClass.getName().contains("$Proxy")) {
                beanClass = beanClass.getSuperclass();
            }
            if (beanClass == null || beanClass.getName().startsWith("java.")) {
                continue;
            }

            List<Field> annotatedFields = findAnnotatedFields(beanClass);
            if (annotatedFields.isEmpty()) {
                continue;
            }

            // 收集字段信息
            List<Map<String, Object>> fields = new ArrayList<>();
            for (Field field : annotatedFields) {
                Map<String, Object> fieldInfo = readFieldInfo(bean, field);
                if (fieldInfo != null) {
                    fields.add(fieldInfo);
                }
            }
            if (fields.isEmpty()) {
                continue;
            }

            Map<String, Object> beanInfo = new LinkedHashMap<>();
            beanInfo.put("beanName", beanName);
            beanInfo.put("className", beanClass.getName());
            beanInfo.put("fields", fields);

            // 按注解类型分组
            if (bean instanceof AbstractConfigDrivenHolder) {
                holderBeans.add(beanInfo);
            }
            if (hasEagerValue(beanClass)) {
                eagerValueBeans.add(beanInfo);
            }
            if (hasConfigValue(beanClass) && !(bean instanceof AbstractConfigDrivenHolder)) {
                configValueBeans.add(beanInfo);
            }
            if (bean instanceof OnConfigChangedExample) {
                callbackBeans.add(buildCallbackInfo((OnConfigChangedExample) bean));
            }
        }

        result.put("configValueBeans", configValueBeans);
        result.put("eagerValueBeans", eagerValueBeans);
        result.put("holderBeans", holderBeans);
        result.put("callbackInfo", callbackBeans);
        result.put("totalBeans", configValueBeans.size() + eagerValueBeans.size() + holderBeans.size());
        return result;
    }

    /**
     * 查看指定类指定字段的当前配置值。
     *
     * @param className Bean 简单类名或全限定名（模糊匹配）
     * @param fieldName 字段名，为空时返回该类所有字段
     */
    @GetMapping("/view")
    public Map<String, Object> view(
            @RequestParam("class") String className,
            @RequestParam(value = "field", required = false) String fieldName) {

        Map<String, Object> foundResult = findAndBuildBeanInfo(className);
        if (foundResult == null) {
            Map<String, Object> errorResult = new LinkedHashMap<>();
            errorResult.put("error", "类 '" + className + "' 未在 Spring 容器中找到");
            return errorResult;
        }

        @SuppressWarnings("unchecked")
        List<Field> annotatedFields = (List<Field>) foundResult.get("_annotatedFields");
        Object bean = foundResult.get("_bean");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("beanName", foundResult.get("beanName"));
        result.put("className", foundResult.get("className"));

        if (annotatedFields.isEmpty()) {
            result.put("error", "该类无 @ConfigValue 或 @EagerValue 字段");
            return result;
        }

        if (fieldName != null && !fieldName.isEmpty()) {
            // 查找指定字段
            Map<String, Object> fieldInfo = null;
            for (Field field : annotatedFields) {
                if (field.getName().equals(fieldName)) {
                    fieldInfo = readFieldInfo(bean, field);
                    break;
                }
            }
            if (fieldInfo != null) {
                result.put("field", fieldInfo);
            } else {
                result.put("error", "字段 '" + fieldName + "' 未找到");
            }
        } else {
            // 返回所有字段
            List<Map<String, Object>> fields = new ArrayList<>();
            for (Field field : annotatedFields) {
                Map<String, Object> fieldInfo = readFieldInfo(bean, field);
                if (fieldInfo != null) {
                    fields.add(fieldInfo);
                }
            }
            result.put("fields", fields);
        }
        return result;
    }

    /**
     * 在 Spring 容器中按类名模糊匹配 Bean，返回含注解字段的中间结果。
     */
    private Map<String, Object> findAndBuildBeanInfo(String className) {
        String matchedName = null;
        Object matchedBean = null;
        Class<?> matchedClass = null;
        for (String beanName : applicationContext.getBeanDefinitionNames()) {
            Object bean = applicationContext.getBean(beanName);
            Class<?> beanClass = bean.getClass();
            if (beanClass.getName().contains("CGLIB") || beanClass.getName().contains("$Proxy")) {
                beanClass = beanClass.getSuperclass();
            }
            if (beanClass == null) {
                continue;
            }
            if (beanClass.getSimpleName().equalsIgnoreCase(className)
                    || beanClass.getName().equalsIgnoreCase(className)) {
                matchedName = beanName;
                matchedBean = bean;
                matchedClass = beanClass;
            }
        }
        if (matchedName == null) {
            return null;
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("beanName", matchedName);
        info.put("className", matchedClass.getName());
        info.put("_bean", matchedBean);
        info.put("_annotatedFields", findAnnotatedFields(matchedClass));
        return info;
    }

    // ── 工具方法 ──

    private List<Field> findAnnotatedFields(Class<?> clazz) {
        List<Field> result = new ArrayList<>();
        // 遍历当前类及父类
        Class<?> current = clazz;
        while (current != null && !current.equals(Object.class)) {
            for (Field field : current.getDeclaredFields()) {
                if (field.isAnnotationPresent(ConfigValue.class) || field.isAnnotationPresent(EagerValue.class)) {
                    result.add(field);
                }
            }
            current = current.getSuperclass();
        }
        return result;
    }

    private Map<String, Object> readFieldInfo(Object bean, Field field) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", field.getName());
        info.put("type", field.getType().getSimpleName());

        ConfigValue cv = field.getAnnotation(ConfigValue.class);
        EagerValue ev = field.getAnnotation(EagerValue.class);

        if (cv != null) {
            info.put("annotation", "ConfigValue");
            info.put("key", cv.value());
            info.put("encrypted", cv.encrypted());
            info.put("defaultValue", cv.defaultValue());
            info.put("isStatic", Modifier.isStatic(field.getModifiers()));
        } else if (ev != null) {
            info.put("annotation", "EagerValue");
            info.put("key", ev.value());
            info.put("encrypted", ev.encrypted());
            info.put("defaultValue", ev.defaultValue());
        }

        // 读取当前值（static 字段传 null）
        try {
            field.setAccessible(true);
            Object value = field.get(Modifier.isStatic(field.getModifiers()) ? null : bean);
            // 加密配置不展示明文值
            boolean encrypted = (cv != null && cv.encrypted()) || (ev != null && ev.encrypted());
            if (encrypted) {
                info.put("value", value != null ? "*** (encrypted)" : null);
            } else if (value == null) {
                info.put("value", null);
            } else {
                // 简单类型直接展示，复杂类型调用 toString
                if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                    info.put("value", String.valueOf(value));
                } else {
                    info.put("value", value.toString());
                }
            }
        } catch (Exception e) {
            info.put("value", "[读取失败: " + e.getMessage() + "]");
        }

        return info;
    }

    private boolean hasConfigValue(Class<?> clazz) {
        return !findAnnotatedFields(clazz).isEmpty()
                && findAnnotatedFields(clazz).stream()
                .anyMatch(f -> f.isAnnotationPresent(ConfigValue.class));
    }

    private boolean hasEagerValue(Class<?> clazz) {
        return findAnnotatedFields(clazz).stream()
                .anyMatch(f -> f.isAnnotationPresent(EagerValue.class));
    }

    private Map<String, Object> buildCallbackInfo(OnConfigChangedExample bean) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("beanName", "onConfigChangedExample");
        info.put("className", OnConfigChangedExample.class.getName());
        info.put("callbackCount", bean.getCallbackCount());
        info.put("lastCallbackTime", bean.getLastCallbackTime());
        info.put("note", "监听 app.name 变更，每次变更触发 onAppNameChanged()");
        return info;
    }
}
