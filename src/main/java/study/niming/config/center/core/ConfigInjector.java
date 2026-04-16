package study.niming.config.center.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationContext;
import study.niming.config.center.annotation.ConfigValue;
import study.niming.config.center.annotation.KmsValue;
import study.niming.config.center.api.ConfigContext;
import study.niming.config.center.security.CekManager;

import java.lang.reflect.Field;

public class ConfigInjector {
    private final ConfigContext context;
    private final CekManager cekManager;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ConfigInjector(ConfigContext context, CekManager cekManager) {
        this.context = context;
        this.cekManager = cekManager;
    }

    public void inject(ApplicationContext ctx) {
        for (Object bean : ctx.getBeansOfType(Object.class).values()) {
            injectBean(bean);
        }
    }

    private void injectBean(Object bean) {
        Class<?> clazz = bean.getClass();
        for (Field field : clazz.getDeclaredFields()) {
            processConfig(bean, field);
            processKms(bean, field);
        }
    }

    private void processConfig(Object bean, Field field) {
        ConfigValue ann = field.getAnnotation(ConfigValue.class);
        if (ann == null) return;
        String v = context.get(ann.value());
        if (v == null) v = ann.defaultValue();
        setField(bean, field, v);
    }

    private void processKms(Object bean, Field field) {
        KmsValue ann = field.getAnnotation(KmsValue.class);
        if (ann == null) return;
        String cipher = context.get(ann.value());
        String v = cipher != null ? cekManager.decrypt(cipher) : ann.defaultValue();
        setField(bean, field, v);
    }

    private void setField(Object bean, Field field, String val) {
        try {
            field.setAccessible(true);
            if (val == null) return;
            Class<?> t = field.getType();
            if (t == String.class) {
                field.set(bean, val);
            } else if (t == Integer.class || t == int.class) {
                field.set(bean, Integer.valueOf(val));
            } else if (t == Long.class || t == long.class) {
                field.set(bean, Long.valueOf(val));
            } else if (t == Boolean.class || t == boolean.class) {
                field.set(bean, Boolean.valueOf(val));
            } else {
                Object obj = objectMapper.readValue(val, t);
                field.set(bean, obj);
            }
        } catch (Exception e) {
            // ignore
        }
    }
}