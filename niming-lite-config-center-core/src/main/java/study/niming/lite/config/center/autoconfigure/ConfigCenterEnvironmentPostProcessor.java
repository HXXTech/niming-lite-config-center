package study.niming.lite.config.center.autoconfigure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.annotation.EagerValue;
import study.niming.lite.config.center.common.ConfigMeta;
import study.niming.lite.config.center.security.AesSecureTool;
import study.niming.lite.config.center.security.CekManager;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 优先配置加载处理器。
 * <p>
 * 在 Spring {@code prepareEnvironment()} 阶段（Bean 初始化之前）执行，
 * 扫描 classpath 中所有标注了 {@link EagerValue} 的字段，
 * 同步从 Redis（或本地缓存）拉取对应配置，注册到 Spring {@code Environment}。
 */
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class ConfigCenterEnvironmentPostProcessor implements EnvironmentPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(ConfigCenterEnvironmentPostProcessor.class);

    public static final String PROPERTY_SOURCE_NAME = "configCenterEagerProperties";

    private static final String PLAIN_FILE  = "config-plain.yml";
    private static final String SECURE_FILE = "config-secure.yml";

    private static final int DEFAULT_EAGER_TIMEOUT_MS = 5000;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                       SpringApplication application) {
        String enabled = environment.getProperty("niming.lite.config.center.enabled", "true");
        if ("false".equalsIgnoreCase(enabled)) {
            log.debug("配置中心已禁用，跳过 EagerValue 优先加载");
            return;
        }

        EagerLoadConfig cfg = EagerLoadConfig.from(environment);
        if (cfg.namespace == null || cfg.namespace.trim().isEmpty()
                || "null".equalsIgnoreCase(cfg.namespace.trim())) {
            log.debug("niming.lite.niming.lite.config.center.namespace 未配置，跳过 EagerValue 优先加载");
            return;
        }

        Set<EagerKeyMeta> eagerKeys = scanEagerKeys(application);

        String eagerKeysConfig = environment.getProperty("niming.lite.config.center.eager-keys", "");
        if (!eagerKeysConfig.trim().isEmpty()) {
            for (String entry : eagerKeysConfig.split(",")) {
                entry = entry.trim();
                if (entry.isEmpty()) continue;
                boolean encrypted = entry.endsWith(":encrypted");
                String key = encrypted ? entry.substring(0, entry.length() - ":encrypted".length()) : entry;
                eagerKeys.add(new EagerKeyMeta(key, "", encrypted));
            }
        }

        if (eagerKeys.isEmpty()) {
            log.debug("未发现 @EagerValue 注解且 niming.lite.config.center.eager-keys 未配置，跳过优先加载");
            return;
        }

        log.info("发现 {} 个 EagerValue 配置项，开始优先加载...", eagerKeys.size());

        Map<String, Object> eagerProps = loadEagerProperties(cfg, eagerKeys);

        MutablePropertySources propertySources = environment.getPropertySources();
        MapPropertySource eagerSource = new MapPropertySource(PROPERTY_SOURCE_NAME, eagerProps);
        if (propertySources.contains("systemEnvironment")) {
            propertySources.addAfter("systemEnvironment", eagerSource);
        } else {
            propertySources.addFirst(eagerSource);
        }

        log.info("EagerValue 优先加载完成，共注册 {} 个配置项到 Spring Environment", eagerProps.size());
    }

    // ── 扫描 @EagerValue ──────────────────────────────────────────────────────

    private Set<EagerKeyMeta> scanEagerKeys(SpringApplication application) {
        Set<EagerKeyMeta> result = new HashSet<>();
        Set<Object> sources = application.getAllSources();

        for (Object source : sources) {
            if (!(source instanceof Class)) continue;
            Class<?> mainClass = (Class<?>) source;
            String basePackage = mainClass.getPackage() != null
                    ? mainClass.getPackage().getName() : "";
            scanPackage(basePackage, result);
        }
        return result;
    }

    private void scanPackage(String basePackage, Set<EagerKeyMeta> result) {
        String packagePath = basePackage.replace('.', '/');
        ClassLoader cl = Thread.currentThread().getContextClassLoader();

        try {
            java.util.Enumeration<java.net.URL> resources = cl.getResources(packagePath);
            while (resources.hasMoreElements()) {
                java.net.URL url = resources.nextElement();
                if ("file".equals(url.getProtocol())) {
                    scanDirectory(new java.io.File(url.toURI()), basePackage, result, cl);
                } else if ("jar".equals(url.getProtocol())) {
                    scanJar(url, packagePath, result, cl);
                }
            }
        } catch (Exception e) {
            log.warn("扫描 @EagerValue 时出现异常，包={}, 原因: {}", basePackage, e.getMessage());
        }
    }

    private void scanDirectory(java.io.File dir, String packageName,
                               Set<EagerKeyMeta> result, ClassLoader cl) {
        if (!dir.exists() || !dir.isDirectory()) return;
        java.io.File[] files = dir.listFiles();
        if (files == null) return;
        for (java.io.File file : files) {
            if (file.isDirectory()) {
                scanDirectory(file, packageName + "." + file.getName(), result, cl);
            } else if (file.getName().endsWith(".class")) {
                String className = packageName + "."
                        + file.getName().substring(0, file.getName().length() - 6);
                inspectClass(className, result, cl);
            }
        }
    }

    private void scanJar(java.net.URL url, String packagePath,
                         Set<EagerKeyMeta> result, ClassLoader cl) {
        try {
            String jarPath = url.getPath();
            int bangIdx = jarPath.indexOf('!');
            if (bangIdx > 0) jarPath = jarPath.substring(0, bangIdx);
            jarPath = jarPath.replace("file:", "");
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarPath)) {
                java.util.Enumeration<java.util.jar.JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith(packagePath) && name.endsWith(".class")) {
                        String className = name.replace('/', '.').substring(0, name.length() - 6);
                        inspectClass(className, result, cl);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("扫描 JAR 包时出现异常: {}", e.getMessage());
        }
    }

    private void inspectClass(String className, Set<EagerKeyMeta> result, ClassLoader cl) {
        try {
            Class<?> clazz = cl.loadClass(className);
            for (java.lang.reflect.Field field : getAllFields(clazz)) {
                EagerValue ann = field.getAnnotation(EagerValue.class);
                if (ann != null) {
                    result.add(new EagerKeyMeta(ann.value(), ann.defaultValue(), ann.encrypted()));
                    log.debug("发现 @EagerValue: class={}, field={}, key={}",
                            clazz.getSimpleName(), field.getName(), ann.value());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private java.lang.reflect.Field[] getAllFields(Class<?> clazz) {
        java.util.List<java.lang.reflect.Field> fields = new java.util.ArrayList<>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            fields.addAll(Arrays.asList(current.getDeclaredFields()));
            current = current.getSuperclass();
        }
        return fields.toArray(new java.lang.reflect.Field[0]);
    }

    // ── 加载配置值 ────────────────────────────────────────────────────────────

    private Map<String, Object> loadEagerProperties(EagerLoadConfig cfg,
                                                     Set<EagerKeyMeta> eagerKeys) {
        Map<String, Object> result = new LinkedHashMap<>();

        StringRedisTemplate redisTemplate = null;
        CekManager cekManager = null;
        LettuceConnectionFactory connectionFactory = null;
        try {
            connectionFactory = buildRedisConnection(cfg);
            redisTemplate = new StringRedisTemplate(connectionFactory);
            // 使用 RedisCekStore 适配 CekManager（方案 B）
            RedisCekStore cekStore = new RedisCekStore(redisTemplate);
            cekManager = new CekManager(cekStore, cfg.namespace, cfg.cekVersion);
            log.info("EagerValue 加载：Redis 连接成功 {}:{}", cfg.redisHost, cfg.redisPort);
        } catch (Exception e) {
            log.warn("EagerValue 加载：Redis 连接失败，将降级到本地缓存。原因: {}", e.getMessage());
        }

        Map<String, String> localPlain  = loadLocalYaml(cfg.cacheDir, PLAIN_FILE,  cfg.namespace);
        Map<String, String> localSecure = loadLocalYaml(cfg.cacheDir, SECURE_FILE, cfg.namespace);

        List<String> missingKeys = new ArrayList<>();

        for (EagerKeyMeta meta : eagerKeys) {
            String value = null;

            if (redisTemplate != null) {
                try {
                    String redisKey = buildRedisKey(cfg, meta.key);
                    String raw = redisTemplate.opsForValue().get(redisKey);
                    if (raw != null) {
                        ConfigMeta cm = ConfigMeta.parse(raw);
                        value = (cm != null) ? cm.getValue() : null;
                    }
                } catch (Exception e) {
                    log.warn("EagerValue 从 Redis 读取失败，key={}, 原因: {}", meta.key, e.getMessage());
                }
            }

            if (value == null) value = localSecure.get(meta.key);
            if (value == null) value = localPlain.get(meta.key);

            if (value == null) {
                if (meta.defaultValue != null && !meta.defaultValue.isEmpty()) {
                    value = meta.defaultValue;
                    log.debug("EagerValue key={} 使用默认值", meta.key);
                } else {
                    missingKeys.add(meta.key);
                    continue;
                }
            }

            if (meta.encrypted && AesSecureTool.isCipherText(value)) {
                if (cekManager != null) {
                    try {
                        value = cekManager.decryptWithFallback(value);
                    } catch (Exception e) {
                        log.error("EagerValue 解密失败，key={}，启动将失败", meta.key);
                        missingKeys.add(meta.key + " (解密失败: " + e.getMessage() + ")");
                        continue;
                    }
                } else {
                    log.error("EagerValue key={} 为加密配置，但 Redis 不可用无法获取 CEK，启动将失败", meta.key);
                    missingKeys.add(meta.key + " (Redis 不可用，无法解密)");
                    continue;
                }
            }

            result.put(meta.key, value);
            log.info("EagerValue 加载成功: key={}", meta.key);
        }

        if (connectionFactory != null) {
            try { connectionFactory.destroy(); } catch (Exception ignored) { }
        }

        if (!missingKeys.isEmpty()) {
            throw new IllegalStateException(
                    "配置中心 EagerValue 优先加载失败，以下配置项缺失或无法解密，应用无法启动：\n  - "
                    + String.join("\n  - ", missingKeys)
                    + "\n请检查 Redis 连接和配置项是否正确写入。");
        }

        return result;
    }

    // ── 工具方法 ──────────────────────────────────────────────────────────────

    private LettuceConnectionFactory buildRedisConnection(EagerLoadConfig cfg) {
        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration(
                cfg.redisHost, cfg.redisPort);
        redisConfig.setDatabase(cfg.redisDb);
        if (cfg.redisPassword != null && !cfg.redisPassword.isEmpty()) {
            redisConfig.setPassword(cfg.redisPassword);
        }
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(cfg.eagerTimeoutMs))
                .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(redisConfig, clientConfig);
        factory.afterPropertiesSet();
        return factory;
    }

    private String buildRedisKey(EagerLoadConfig cfg, String key) {
        if (cfg.clusterMode) {
            return cfg.env + ":" + cfg.namespace + ":" + key;
        }
        return cfg.namespace + ":" + key;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> loadLocalYaml(String cacheDir, String fileName, String namespace) {
        Map<String, String> result = new HashMap<>();
        Path filePath = Paths.get(cacheDir, fileName);
        if (!Files.exists(filePath)) {
            return result;
        }
        try (InputStream is = Files.newInputStream(filePath)) {
            org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
            Map<String, Object> data = yaml.load(is);
            if (data == null) return result;
            Object nsObj = data.get(namespace);
            if (!(nsObj instanceof Map)) return result;
            Map<String, Object> nsMap = (Map<String, Object>) nsObj;
            for (Map.Entry<String, Object> entry : nsMap.entrySet()) {
                if (entry.getValue() != null) {
                    result.put(entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
        } catch (IOException e) {
            log.warn("读取本地缓存文件失败: {}, 原因: {}", filePath, e.getMessage());
        }
        return result;
    }

    // ── 内部数据类 ────────────────────────────────────────────────────────────

    private static class EagerKeyMeta {
        final String key;
        final String defaultValue;
        final boolean encrypted;

        EagerKeyMeta(String key, String defaultValue, boolean encrypted) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.encrypted = encrypted;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof EagerKeyMeta)) return false;
            return key.equals(((EagerKeyMeta) o).key);
        }

        @Override
        public int hashCode() { return key.hashCode(); }
    }

    private static class EagerLoadConfig {
        String redisHost;
        int    redisPort;
        String redisPassword;
        int    redisDb;
        boolean clusterMode;
        String env;
        String namespace;
        int    cekVersion;
        int    eagerTimeoutMs;
        String cacheDir;

        static EagerLoadConfig from(ConfigurableEnvironment env) {
            EagerLoadConfig cfg = new EagerLoadConfig();
            cfg.redisHost     = env.getProperty("niming.lite.config.center.redis-host", "127.0.0.1");
            cfg.redisPort     = Integer.parseInt(env.getProperty("niming.lite.config.center.redis-port", "6379"));
            cfg.redisPassword = env.getProperty("niming.lite.config.center.redis-password", "");
            cfg.clusterMode   = Boolean.parseBoolean(env.getProperty("niming.lite.config.center.cluster-mode", "false"));
            cfg.env           = env.getProperty("niming.lite.config.center.env",
                                    env.getProperty("spring.profiles.active", "prod"));
            cfg.namespace     = env.getProperty("niming.lite.config.center.namespace",
                                    env.getProperty("spring.application.name", ""));
            cfg.cekVersion    = Integer.parseInt(
                                    env.getProperty("niming.lite.config.center.cek.current-version", "1"));
            cfg.eagerTimeoutMs = Integer.parseInt(
                                    env.getProperty("niming.lite.config.center.eager-timeout-ms",
                                        String.valueOf(DEFAULT_EAGER_TIMEOUT_MS)));
            cfg.cacheDir      = env.getProperty("user.home",
                                    System.getProperty("user.home")) + "/.niming-lite-config-center/cache";

            String explicitDb = env.getProperty("niming.lite.config.center.redis-db");
            if (explicitDb != null && !explicitDb.isEmpty()) {
                cfg.redisDb = Integer.parseInt(explicitDb);
            } else {
                String mappedDb = env.getProperty("niming.lite.config.center.env-db-mapping." + cfg.env);
                cfg.redisDb = (mappedDb != null && !mappedDb.isEmpty())
                        ? Integer.parseInt(mappedDb) : 0;
            }
            return cfg;
        }
    }
}
