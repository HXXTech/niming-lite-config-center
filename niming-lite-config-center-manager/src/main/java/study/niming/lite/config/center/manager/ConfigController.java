package study.niming.lite.config.center.manager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import study.niming.lite.config.center.common.ConfigMeta;
import study.niming.lite.config.center.common.DataType;
import study.niming.lite.config.center.security.AesSecureTool;
import study.niming.lite.config.center.security.CekManager;

import java.util.*;

/**
 * 配置管理 REST API。
 * <p>
 * 提供配置的增删改查、加密/解密、CEK 管理、上下文切换等接口。
 * Redis 中每个 Key 对应的 Value 均为 {@link ConfigMeta} 序列化后的 JSON。
 * <p>
 * 认证默认关闭，生产环境建议通过网络层（VPN/防火墙）限制访问。
 */
@RestController
@RequestMapping("/api")
public class ConfigController {

    private static final Logger log = LoggerFactory.getLogger(ConfigController.class);

    private final StringRedisTemplate redisTemplate;
    private final ManagerProperties properties;
    private final CekManager cekManager;

    public ConfigController(@Qualifier("managerRedisTemplate") StringRedisTemplate redisTemplate,
                            ManagerProperties properties,
                            CekManager cekManager) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.cekManager = cekManager;
    }

    // ── 上下文（namespace / env）切换 ─────────────────────────────────────────

    /**
     * 获取当前上下文（namespace、env、clusterMode）。
     */
    @GetMapping("/context")
    public ResponseEntity<Map<String, Object>> getContext() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("namespace", properties.getNamespace());
        data.put("env", properties.getEnv());
        data.put("clusterMode", properties.isClusterMode());
        return ok(data);
    }

    /**
     * 切换上下文（namespace 和/或 env）。
     * <p>
     * 支持字段：namespace、env。切换后立即生效，无需重启。
     */
    @PostMapping("/context")
    public ResponseEntity<Map<String, Object>> switchContext(@RequestBody Map<String, String> body) {
        String namespace = body.get("namespace");
        String env = body.get("env");

        if (namespace != null) {
            namespace = namespace.trim();
            if (namespace.isEmpty()) {
                return error("namespace 不能为空");
            }
            String old = properties.getNamespace();
            properties.setNamespace(namespace);
            log.info("namespace 已切换: {} -> {}", old, namespace);
        }

        if (env != null) {
            env = env.trim();
            if (env.isEmpty()) {
                return error("env 不能为空");
            }
            String old = properties.getEnv();
            properties.setEnv(env);
            log.info("env 已切换: {} -> {}", old, env);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("namespace", properties.getNamespace());
        data.put("env", properties.getEnv());
        data.put("clusterMode", properties.isClusterMode());
        return ok(data);
    }

    // ── 配置 CRUD ─────────────────────────────────────────────────────────────

    /**
     * 获取所有配置（当前 namespace 下），返回结构化 ConfigMeta 列表。
     * <p>
     * 使用 {@code SCAN} 游标迭代替代 {@code KEYS *}，避免在配置项较多时阻塞 Redis 主线程。
     * {@code SCAN} 每次迭代返回少量结果，对 Redis 的影响分散到多次网络往返，
     * 不会产生单次长时间阻塞。
     */
    @GetMapping("/configs")
    public ResponseEntity<Map<String, Object>> listConfigs() {
        try {
            String pattern = properties.buildRedisKey("*");
            // SCAN 游标迭代：每批最多扫描 100 个 slot，不阻塞 Redis 主线程
            org.springframework.data.redis.core.ScanOptions scanOptions =
                    org.springframework.data.redis.core.ScanOptions.scanOptions()
                            .match(pattern)
                            .count(100)
                            .build();

            Set<String> keys = new java.util.LinkedHashSet<>();
            try (org.springframework.data.redis.core.Cursor<String> cursor =
                         redisTemplate.scan(scanOptions)) {
                while (cursor.hasNext()) {
                    keys.add(cursor.next());
                }
            }

            List<String> sortedKeys = new ArrayList<>(keys);
            Collections.sort(sortedKeys);

            List<Map<String, Object>> configs = new ArrayList<>();
            for (String fullKey : sortedKeys) {
                String shortKey = stripNamespacePrefix(fullKey);
                // 跳过 CEK 等系统内部 key
                if (shortKey.startsWith("cek:")) {
                    continue;
                }
                String rawJson = redisTemplate.opsForValue().get(fullKey);
                ConfigMeta meta;
                try {
                    meta = ConfigMeta.parse(rawJson);
                } catch (Exception parseEx) {
                    // 旧格式裸字符串：包装为 STRING 类型的 ConfigMeta，标注来源
                    log.warn("key [{}] 非 ConfigMeta 格式，按裸字符串处理: {}", fullKey, parseEx.getMessage());
                    meta = new ConfigMeta(rawJson, DataType.STRING, "⚠️ 旧格式（非 ConfigMeta）", false);
                }
                configs.add(buildConfigView(shortKey, meta));
            }
            return ok(configs);
        } catch (Exception e) {
            log.error("获取配置列表失败", e);
            return error("获取配置列表失败: " + e.getMessage());
        }
    }

    /**
     * 获取单个配置，返回结构化 ConfigMeta。
     */
    @GetMapping("/configs/{key:.+}")
    public ResponseEntity<Map<String, Object>> getConfig(@PathVariable String key) {
        try {
            String fullKey = properties.buildRedisKey(key);
            String rawJson = redisTemplate.opsForValue().get(fullKey);
            if (rawJson == null) {
                return ResponseEntity.notFound().build();
            }
            ConfigMeta meta = ConfigMeta.parse(rawJson);
            return ok(buildConfigView(key, meta));
        } catch (Exception e) {
            return error("获取配置失败: " + e.getMessage());
        }
    }

    /**
     * 新增或更新配置。
     * <p>
     * 请求体字段：
     * <ul>
     *   <li>{@code key}       — 配置键（必填）</li>
     *   <li>{@code value}     — 配置值（必填）</li>
     *   <li>{@code type}      — 数据类型，见 {@link DataType}，默认 STRING</li>
     *   <li>{@code desc}      — 配置说明（可选）</li>
     *   <li>{@code encrypted} — 是否加密存储，{@code true} 时自动加密 value（可选，默认 false）</li>
     * </ul>
     */
    @PostMapping("/configs/save")
    public ResponseEntity<Map<String, Object>> setConfig(@RequestBody Map<String, Object> body) {
        try {
            String key = (String) body.get("key");
            if (key == null || key.trim().isEmpty()) {
                return error("key 不能为空");
            }
            key = key.trim();

            String value = (String) body.get("value");
            if (value == null) {
                return error("value 不能为空");
            }

            // 解析 type
            DataType type = DataType.STRING;
            Object typeObj = body.get("type");
            if (typeObj != null) {
                try {
                    type = DataType.valueOf(typeObj.toString().toUpperCase());
                } catch (IllegalArgumentException e) {
                    return error("不支持的数据类型: " + typeObj + "，可选值: " + Arrays.toString(DataType.values()));
                }
            }

            // 解析 desc
            String desc = body.containsKey("desc") ? (String) body.get("desc") : null;

            // 解析 encrypted
            boolean encrypted = false;
            Object encObj = body.get("encrypted");
            if (encObj != null) {
                encrypted = Boolean.parseBoolean(encObj.toString());
            }

            // 类型校验（加密配置跳过，因为 value 此时还是明文）
            if (!encrypted && !type.isValid(value)) {
                return error(String.format("配置值 [%s] 与声明类型 [%s] 不匹配，写入被拒绝", value, type));
            }

            // 若需要加密，先加密 value
            String storedValue = value;
            if (encrypted) {
                byte[] cek = null;
                try {
                    cek = cekManager.getCurrentCek();
                    storedValue = AesSecureTool.encrypt(value, cek);
                } finally {
                    if (cek != null) Arrays.fill(cek, (byte) 0);
                }
            }

            // 读取旧版本（用于版本号自增）
            String fullKey = properties.buildRedisKey(key);
            String oldJson = redisTemplate.opsForValue().get(fullKey);
            ConfigMeta oldMeta = ConfigMeta.parse(oldJson);

            // 构建新 ConfigMeta
            ConfigMeta meta = new ConfigMeta(storedValue, type, desc, encrypted);
            meta.withNextVersion(oldMeta);

            redisTemplate.opsForValue().set(fullKey, meta.toJson());
            log.info("配置已更新: namespace={}, key={}, type={}, encrypted={}, version={}",
                    properties.getNamespace(), key, type, encrypted, meta.getVersion());
            return ok("配置已保存");
        } catch (Exception e) {
            return error("保存配置失败: " + e.getMessage());
        }
    }

    /**
     * 删除配置。
     */
    @PostMapping("/configs/{key:.+}/delete")
    public ResponseEntity<Map<String, Object>> deleteConfig(@PathVariable String key) {
        try {
            String fullKey = properties.buildRedisKey(key);
            Boolean deleted = redisTemplate.delete(fullKey);
            if (Boolean.TRUE.equals(deleted)) {
                log.info("配置已删除: namespace={}, key={}", properties.getNamespace(), key);
                return ok("配置已删除");
            } else {
                return ResponseEntity.notFound().build();
            }
        } catch (Exception e) {
            return error("删除配置失败: " + e.getMessage());
        }
    }

    // ── 加密工具 ──────────────────────────────────────────────────────────────

    /**
     * 加密明文，返回密文（不写入 Redis）。
     */
    @PostMapping("/encrypt")
    public ResponseEntity<Map<String, Object>> encrypt(@RequestBody Map<String, String> body) {
        try {
            String plainText = body.get("plainText");
            if (plainText == null || plainText.isEmpty()) {
                return error("plainText 不能为空");
            }
            byte[] cek = null;
            try {
                cek = cekManager.getCurrentCek();
                String cipherText = AesSecureTool.encrypt(plainText, cek);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("cipherText", cipherText);
                data.put("cekVersion", cekManager.getCurrentVersion());
                return ok(data);
            } finally {
                if (cek != null) Arrays.fill(cek, (byte) 0);
            }
        } catch (Exception e) {
            return error("加密失败: " + e.getMessage());
        }
    }

    /**
     * 解密指定 key 的密文，返回明文（不修改 Redis）。
     */
    @PostMapping("/configs/{key:.+}/decrypt")
    public ResponseEntity<Map<String, Object>> decryptConfig(@PathVariable String key) {
        try {
            String fullKey = properties.buildRedisKey(key);
            String rawJson = redisTemplate.opsForValue().get(fullKey);
            if (rawJson == null) {
                return error("key 不存在");
            }
            ConfigMeta meta = ConfigMeta.parse(rawJson);
            if (meta == null || !meta.isEncrypted()) {
                return error("该配置不是密文，无需解密");
            }
            String cipherText = meta.getValue();
            if (!AesSecureTool.isCipherText(cipherText)) {
                return error("该配置不是密文，无需解密");
            }
            byte[] cek = null;
            try {
                cek = cekManager.getCurrentCek();
                String plainText = AesSecureTool.decrypt(cipherText, cek);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("key", key);
                data.put("plainText", plainText);
                data.put("cekVersion", cekManager.getCurrentVersion());
                log.info("配置已解密查看: namespace={}, key={}", properties.getNamespace(), key);
                return ok(data);
            } finally {
                if (cek != null) Arrays.fill(cek, (byte) 0);
            }
        } catch (Exception e) {
            return error("解密失败: " + e.getMessage());
        }
    }

    /**
     * 获取密文原文（不解密，仅返回 Redis 中存储的密文字符串）。
     */
    @GetMapping("/configs/{key:.+}/ciphertext")
    public ResponseEntity<Map<String, Object>> getCipherText(@PathVariable String key) {
        try {
            String fullKey = properties.buildRedisKey(key);
            String rawJson = redisTemplate.opsForValue().get(fullKey);
            if (rawJson == null) {
                return error("key 不存在");
            }
            ConfigMeta meta = ConfigMeta.parse(rawJson);
            if (meta == null || !meta.isEncrypted()) {
                return error("该配置不是密文");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("key", key);
            data.put("cipherText", meta.getValue());
            return ok(data);
        } catch (Exception e) {
            return error("获取密文失败: " + e.getMessage());
        }
    }

    /**
     * 加密明文并直接写入 Redis（更新 ConfigMeta）。
     */
    @PostMapping("/configs/encrypt")
    public ResponseEntity<Map<String, Object>> encryptAndSave(@RequestBody Map<String, Object> body) {
        try {
            String key = (String) body.get("key");
            if (key == null || key.trim().isEmpty()) {
                return error("key 不能为空");
            }
            key = key.trim();

            String plainText = (String) body.get("plainText");
            if (plainText == null || plainText.isEmpty()) {
                return error("plainText 不能为空");
            }
            byte[] cek = null;
            try {
                cek = cekManager.getCurrentCek();
                String cipherText = AesSecureTool.encrypt(plainText, cek);
                String fullKey = properties.buildRedisKey(key);

                // 读取旧版本
                String oldJson = redisTemplate.opsForValue().get(fullKey);
                ConfigMeta oldMeta = ConfigMeta.parse(oldJson);

                // 优先使用请求中传入的 type/desc，否则保留旧值
                DataType type = DataType.STRING;
                Object typeObj = body.get("type");
                if (typeObj != null) {
                    try { type = DataType.valueOf(typeObj.toString().toUpperCase()); } catch (Exception ignored) {}
                } else if (oldMeta != null && oldMeta.getType() != null) {
                    type = oldMeta.getType();
                }
                String desc = body.containsKey("desc") ? (String) body.get("desc")
                        : (oldMeta != null ? oldMeta.getDesc() : null);

                ConfigMeta meta = new ConfigMeta(cipherText, type, desc, true);
                meta.withNextVersion(oldMeta);

                redisTemplate.opsForValue().set(fullKey, meta.toJson());
                log.info("加密配置已保存: namespace={}, key={}, version={}", properties.getNamespace(), key, meta.getVersion());
                return ok("加密配置已保存");
            } finally {
                if (cek != null) Arrays.fill(cek, (byte) 0);
            }
        } catch (Exception e) {
            return error("加密并保存失败: " + e.getMessage());
        }
    }

    // ── CEK 管理 ──────────────────────────────────────────────────────────────

    /**
     * 查询当前 CEK 版本。
     */
    @GetMapping("/cek/version")
    public ResponseEntity<Map<String, Object>> getCekVersion() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("currentVersion", cekManager.getCurrentVersion());
        return ok(data);
    }

    /**
     * 初始化 CEK（若不存在则生成）。
     */
    @PostMapping("/cek/init")
    public ResponseEntity<Map<String, Object>> initCek() {
        try {
            cekManager.initIfAbsent();
            return ok("CEK 初始化完成，版本: " + cekManager.getCurrentVersion());
        } catch (Exception e) {
            return error("CEK 初始化失败: " + e.getMessage());
        }
    }

    // ── 健康检查 ──────────────────────────────────────────────────────────────

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        try {
            redisTemplate.opsForValue().get("__health_check__");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "UP");
            data.put("redis", "connected");
            data.put("namespace", properties.getNamespace());
            data.put("env", properties.getEnv());
            data.put("cekVersion", cekManager.getCurrentVersion());
            return ok(data);
        } catch (Exception e) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "DOWN");
            data.put("redis", "disconnected");
            data.put("error", e.getMessage());
            return ResponseEntity.status(503).body(data);
        }
    }

    // ── 工具方法 ──────────────────────────────────────────────────────────────

    /**
     * 将 ConfigMeta 转换为前端展示用的 Map，隐藏密文 value，暴露 encrypted 标志。
     */
    private Map<String, Object> buildConfigView(String key, ConfigMeta meta) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("key", key);
        if (meta != null) {
            // 密文不直接展示 value，前端通过 /decrypt 或 /ciphertext 接口获取
            view.put("value", meta.isEncrypted() ? null : meta.getValue());
            view.put("type", meta.getType() != null ? meta.getType().name() : DataType.STRING.name());
            view.put("desc", meta.getDesc());
            view.put("encrypted", meta.isEncrypted());
            view.put("version", meta.getVersion());
            view.put("updatedAt", meta.getUpdatedAt());
            view.put("updatedBy", meta.getUpdatedBy());
        }
        return view;
    }

    private String stripNamespacePrefix(String fullKey) {
        String prefix = properties.isClusterMode()
                ? properties.getEnv() + ":" + properties.getNamespace() + ":"
                : properties.getNamespace() + ":";
        return fullKey.startsWith(prefix) ? fullKey.substring(prefix.length()) : fullKey;
    }

    private ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("data", data);
        return ResponseEntity.ok(resp);
    }

    private ResponseEntity<Map<String, Object>> error(String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", false);
        resp.put("message", message);
        return ResponseEntity.badRequest().body(resp);
    }
}
