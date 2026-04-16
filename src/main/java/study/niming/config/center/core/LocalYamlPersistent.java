package study.niming.config.center.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import study.niming.config.center.api.ConfigPersistent;

import java.io.File;
import java.util.Collections;
import java.util.Map;

public class LocalYamlPersistent implements ConfigPersistent {
    private static final String PATH = "config-local.yml";
    private final ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());

    @Override
    public void save(Map<String, String> config) {
        try {
            yamlMapper.writeValue(new File(PATH), config);
        } catch (Exception e) {
            // ignore
        }
    }

    @Override
    public Map<String, String> load() {
        try {
            File f = new File(PATH);
            if (f.exists()) {
                return yamlMapper.readValue(f, Map.class);
            }
        } catch (Exception e) {
            // ignore
        }
        return Collections.emptyMap();
    }
}