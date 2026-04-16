package study.niming.config.center.core;

import org.springframework.context.ApplicationContext;
import study.niming.config.center.annotation.ConfigValue;
import study.niming.config.center.annotation.KmsValue;
import study.niming.config.center.api.ConfigContext;

import java.lang.reflect.Field;

public class ConfigChecker {
    private final ConfigContext context;

    public ConfigChecker(ConfigContext context) {
        this.context = context;
    }

    public void check(ApplicationContext ctx) {
        for (Object bean : ctx.getBeansOfType(Object.class).values()) {
            checkBean(bean);
        }
    }

    private void checkBean(Object bean) {
        Class<?> clazz = bean.getClass();
        for (Field field : clazz.getDeclaredFields()) {
            checkConfigValue(field);
            checkKmsValue(field);
        }
    }

    private void checkConfigValue(Field field) {
        ConfigValue ann = field.getAnnotation(ConfigValue.class);
        if (ann == null) return;
        if (!context.containsKey(ann.value()) && ann.defaultValue().isEmpty()) {
            throw new RuntimeException("config missing: " + ann.value());
        }
    }

    private void checkKmsValue(Field field) {
        KmsValue ann = field.getAnnotation(KmsValue.class);
        if (ann == null) return;
        if (!context.containsKey(ann.value()) && ann.defaultValue().isEmpty()) {
            throw new RuntimeException("secure config missing: " + ann.value());
        }
    }
}