package study.niming.config.center.actuator;

import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import study.niming.config.center.api.ConfigContext;

import java.util.HashMap;
import java.util.Map;

@Endpoint(id = "config-center")
public class ConfigCenterHealthEndpoint {
    private final ConfigContext context;

    public ConfigCenterHealthEndpoint(ConfigContext context) {
        this.context = context;
    }

    @ReadOperation
    public Map<String, Object> health() {
        Map<String, Object> map = new HashMap<>();
        map.put("status", "UP");
        map.put("configCount", context.getAll().size());
        return map;
    }
}