package study.niming.config.center.api;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ConfigContext {
    private final ConcurrentHashMap<String, String> data = new ConcurrentHashMap<>();

    public String get(String key) {
        return data.get(key);
    }

    public void put(String key, String value) {
        data.put(key, value);
    }

    public void putAll(Map<String, String> map) {
        data.putAll(map);
    }

    public boolean containsKey(String key) {
        return data.containsKey(key);
    }

    public Map<String, String> getAll() {
        return new ConcurrentHashMap<>(data);
    }

    public void clear() {
        data.clear();
    }
}