package study.niming.config.center.mock;

import org.springframework.context.annotation.Import;
import java.lang.annotation.*;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
//@Import(MockConfigAutoConfiguration.class)
public @interface EnableMockConfigCenter {
}