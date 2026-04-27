package study.niming.lite.config.center.api;

/**
 * 配置上下文接口，提供主动查询配置的能力。
 */
public interface ConfigContext {

    String get(String key);

    String get(String key, String defaultValue);

    String getSecure(String key);

    String getSecure(String key, String defaultValue);

    boolean exists(String key);
}
