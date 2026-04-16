package study.niming.config.center.api;

import java.util.Map;

public interface ConfigPersistent {
    void save(Map<String, String> config);
    Map<String, String> load();
}