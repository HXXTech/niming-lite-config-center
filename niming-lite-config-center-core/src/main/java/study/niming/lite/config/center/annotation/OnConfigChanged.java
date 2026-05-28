package study.niming.lite.config.center.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 配置变更回调注解，标注在无参方法上。
 * <p>
 * 当 {@link #keys()} 中任意一个配置 Key 发生变更时（Redis Keyspace 通知或定时同步），
 * 配置中心会在完成字段注入后自动调用该方法，适合用于重建依赖配置的客户端对象。
 *
 * @author sanyecao
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface OnConfigChanged {

    /**
     * 触发回调的配置 Key 列表（不含 namespace 前缀）。
     * 任意一个 key 变更时均会触发该方法。
     */
    String[] keys();
}
