package study.niming.config.center.annotation;

import java.lang.annotation.*;

@Target({ElementType.FIELD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface KmsValue {
    String value();
    String defaultValue() default "";
}