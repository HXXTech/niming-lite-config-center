package niming.lite.config.center.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import niming.lite.config.center.common.ConfigMeta;
import niming.lite.config.center.common.DataType;
import niming.lite.config.center.security.AesSecureTool;
import niming.lite.config.center.security.CekManager;
import niming.lite.config.center.security.CekStore;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 配置管理 REST API。
 * <p>
 * 管理后台启动时不绑定固定 DB，通过 {@link MultiDbRedisManager} 跨 DB 聚合查询，
 * 运维人员无需在启动时指定 DB，可直接查看所有 DB 中的配置。
 * <p>
 * 写操作（新增/编辑/删除/加密）需要指定目标 DB，通过请求体或路径参数中的 {@code db} 字段传入。
 *
 * @author sanyecao
 */
@RestController
@RequestMapping("/api")
public class ConfigController {

    private static final Logger log = LoggerFactory.getLogger(ConfigController.class);

    private final StringRedisTemplate redisTemplate;
    private final MultiDbRedisManager multiDbManager;
    private final ManagerProperties properties;
    private final AppAdminService appAdminService;
    private final NamespaceRegistry namespaceRegistry;

    /** 按 "ns:env" 缓存的 CekManager，避免同 namespace 下重复构建 */
    private final ConcurrentHashMap<String, CekManager> cekManagerCache = new ConcurrentHashMap<>();

    private final ObjectMapper objectMapper;

    public ConfigController(@Qualifier("managerRedisTemplate") StringRedisTemplate redisTemplate,
                            MultiDbRedisManager multiDbManager,
                            ManagerProperties properties,
                            AppAdminService appAdminService,
                            NamespaceRegistry namespaceRegistry,
                            ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.multiDbManager = multiDbManager;
        this.properties = properties;
        this.appAdminService = appAdminService;
        this.namespaceRegistry = namespaceRegistry;
        this.objectMapper = objectMapper;
    }

    // ── 上下文（namespace / env）切换 ─────────────────────────────────────────

    @GetMapping("/context")
    public ResponseEntity<Map<String, Object>> getContext() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("namespace", properties.getNamespace());
        data.put("env", properties.getEnv());
        data.put("scanDbs", multiDbManager.getScanDbs());
        return ok(data);
    }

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
        data.put("scanDbs", multiDbManager.getScanDbs());
        return ok(data);
    }

    // ── 配置列表（跨 DB 聚合）────────────────────────────────────────────────

    /**
     * 获取指定 DB + namespace + env 下的配置列表（精准 SCAN，按需加载）。
     * <p>
     * 必须传入 {@code db}、{@code namespace}、{@code env} 三个参数，
     * 后端只 SCAN 对应前缀的 key，不再全量扫描所有 DB。
     * <p>
     * 返回的每条记录包含：
     * <ul>
     *   <li>{@code db}        — Redis DB 编号</li>
     *   <li>{@code prefix}    — key 前缀（namespace:env: 或 namespace:）</li>
     *   <li>{@code shortKey}  — 去掉前缀后的短 key</li>
     *   <li>{@code key}       — 完整 key</li>
     *   <li>其余 ConfigMeta 字段</li>
     * </ul>
     */
    @GetMapping("/configs")
    public ResponseEntity<Map<String, Object>> listConfigs(
            @RequestParam int db,
            @RequestParam String namespace,
            @RequestParam String env) {
        try {
            String prefix = properties.buildKeyPrefix(namespace, env);
            List<Map<String, Object>> configs = new ArrayList<>();

            List<String> keys = multiDbManager.scanInDb(db, prefix + "*");
            for (String fullKey : keys) {
                // 跳过非 String 类型
                String keyType = multiDbManager.typeOfKey(db, fullKey);
                if (!"string".equals(keyType)) {
                    log.debug("跳过非 String 类型 key: DB={}, key={}, type={}", db, fullKey, keyType);
                    continue;
                }
                String rawJson = multiDbManager.getFromDb(db, fullKey);
                ConfigMeta meta;
                try {
                    meta = ConfigMeta.parse(rawJson);
                } catch (Exception e) {
                    log.warn("key [{}] DB={} 非 ConfigMeta 格式，按裸字符串处理", fullKey, db);
                    meta = new ConfigMeta(rawJson, DataType.STRING, "⚠️ 旧格式（非 ConfigMeta）", false);
                }
                Map<String, Object> view = buildConfigView(db, fullKey, meta);
                // 附加前缀 / 短 key 信息
                view.put("prefix", prefix);
                String shortKey = fullKey.startsWith(prefix) ? fullKey.substring(prefix.length()) : fullKey;
                view.put("shortKey", shortKey);
                configs.add(view);
            }

            configs.sort(Comparator.comparing(m -> String.valueOf(m.get("shortKey"))));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("db", db);
            result.put("namespace", namespace);
            result.put("env", env);
            result.put("prefix", prefix);
            result.put("total", configs.size());
            result.put("items", configs);
            return ok(result);
        } catch (Exception e) {
            log.error("获取配置列表失败 DB={} namespace={} env={}", db, namespace, env, e);
            return error("获取配置列表失败: " + e.getMessage());
        }
    }

    /**
     * 获取单个配置（需指定 db）。
     */
    @GetMapping("/configs/{db}/{key:.+}")
    public ResponseEntity<Map<String, Object>> getConfig(@PathVariable int db,
                                                          @PathVariable String key) {
        try {
            String rawJson = multiDbManager.getFromDb(db, key);
            if (rawJson == null) {
                return error("配置不存在");
            }
            ConfigMeta meta = ConfigMeta.parse(rawJson);
            return ok(buildConfigView(db, key, meta));
        } catch (Exception e) {
            return error("获取配置失败: " + e.getMessage());
        }
    }

    /**
     * 按配置 key 搜索配置（支持精确匹配和模糊匹配）。
     * <p>
     * 参数：
     * <ul>
     *   <li>{@code key}        — 搜索关键词（必填）；支持精确匹配或通配符（如 {@code *secret*}）</li>
     *   <li>{@code db}         — 限定搜索的 Redis DB 编号（可选，不传则搜索所有业务 DB）</li>
     *   <li>{@code namespace}  — 限定 namespace（可选，用于构建 key 前缀缩小范围）</li>
     *   <li>{@code env}        — 限定环境（可选，配合 namespace 使用）</li>
     * </ul>
     * <p>
     * 匹配规则：
     * <ul>
     *   <li>包含 {@code *} 通配符：按 SCAN 模式匹配（如 {@code *secret*}）</li>
     *   <li>不含通配符：先尝试精确匹配（{@code namespace:env:key} 或 {@code namespace:key}），
     *       同时做子串模糊搜索</li>
     * </ul>
     */
    @GetMapping("/configs/search")
    public ResponseEntity<Map<String, Object>> searchConfigs(
            @RequestParam String key,
            @RequestParam(required = false) Integer db,
            @RequestParam(required = false) String namespace,
            @RequestParam(required = false) String env) {
        try {
            if (key == null || key.trim().isEmpty()) {
                return error("key 不能为空");
            }
            key = key.trim();

            // 确定搜索的 DB 列表
            List<Integer> searchDbs;
            if (db != null) {
                searchDbs = Collections.singletonList(parseDb(db));
            } else {
                searchDbs = new ArrayList<>(multiDbManager.getScanDbs());
                searchDbs.remove(Integer.valueOf(0)); // 排除 DB0
            }

            // 构建 SCAN 模式
            boolean hasWildcard = key.contains("*");
            String scanPattern;
            if (hasWildcard) {
                // 用户自己指定了通配符模式
                if (namespace != null && !namespace.isEmpty()) {
                    String prefix = properties.buildKeyPrefix(namespace, env);
                    scanPattern = prefix + key;
                } else {
                    scanPattern = key;
                }
            } else {
                // 不含通配符：做子串模糊搜索
                if (namespace != null && !namespace.isEmpty()) {
                    String prefix = properties.buildKeyPrefix(namespace, env);
                    scanPattern = prefix + "*" + key + "*";
                } else {
                    scanPattern = "*" + key + "*";
                }
            }

            List<Map<String, Object>> configs = new ArrayList<>();

            for (int searchDb : searchDbs) {
                List<String> matchedKeys = multiDbManager.scanInDb(searchDb, scanPattern);
                for (String fullKey : matchedKeys) {
                    // 跳过非 String 类型
                    String keyType = multiDbManager.typeOfKey(searchDb, fullKey);
                    if (!"string".equals(keyType)) {
                        continue;
                    }
                    String rawJson = multiDbManager.getFromDb(searchDb, fullKey);
                    ConfigMeta meta;
                    try {
                        meta = ConfigMeta.parse(rawJson);
                    } catch (Exception e) {
                        meta = new ConfigMeta(rawJson, DataType.STRING, "⚠️ 旧格式", false);
                    }
                    Map<String, Object> view = buildConfigView(searchDb, fullKey, meta);

                    // 附加 namespace 和 env 信息
                    String resolvedEnv = properties.resolveEnvByDb(searchDb);
                    view.put("env", resolvedEnv);
                    // 从 key 中提取 namespace（第一段冒号前）
                    if (fullKey.contains(":")) {
                        view.put("namespace", fullKey.substring(0, fullKey.indexOf(':')));
                        view.put("shortKey", fullKey.substring(fullKey.indexOf(':') + 1));
                    } else {
                        view.put("shortKey", fullKey);
                    }

                    configs.add(view);
                }
            }

            configs.sort(Comparator
                    .comparing((Map<String, Object> m) -> String.valueOf(m.getOrDefault("db", 0)))
                    .thenComparing(m -> String.valueOf(m.get("key"))));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("query", key);
            result.put("pattern", scanPattern);
            result.put("total", configs.size());
            result.put("items", configs);
            return ok(result);
        } catch (Exception e) {
            log.error("搜索配置失败, key={}", key, e);
            return error("搜索配置失败: " + e.getMessage());
        }
    }

    // ── 配置写操作（需指定 db）───────────────────────────────────────────────

    /**
     * 新增或更新配置。
     * <p>
     * 请求体字段：
     * <ul>
     *   <li>{@code db}        — 目标 Redis DB 编号（必填）</li>
     *   <li>{@code key}       — 配置键；可传完整 Redis key，或仅传业务 shortKey（推荐）</li>
     *   <li>{@code namespace} — key 为 shortKey 时必填，用于后端自动拼装完整 key</li>
     *   <li>{@code env}       — 目标环境（可选，仅用于日志与 CEK/DB 解析）</li>
     *   <li>{@code value}     — 配置值（必填）</li>
     *   <li>{@code type}      — 数据类型，默认 STRING</li>
     *   <li>{@code desc}      — 配置说明（可选）</li>
     *   <li>{@code encrypted} — 是否加密存储（可选，默认 false）</li>
     * </ul>
     */
    @PostMapping("/configs/save")
    public ResponseEntity<Map<String, Object>> setConfig(@RequestBody Map<String, Object> body) {
        try {
            int db = parseDb(body.get("db"));
            if (db == 0) {
                return error("DB0 为系统保留库，不允许写入业务配置");
            }
            String key = resolveFullConfigKey(body);
            String value = parseRequiredString(body, "value");

            DataType type = DataType.STRING;
            Object typeObj = body.get("type");
            if (typeObj != null) {
                try {
                    type = DataType.valueOf(typeObj.toString().toUpperCase());
                } catch (IllegalArgumentException e) {
                    return error("不支持的数据类型: " + typeObj);
                }
            }

            String desc = body.containsKey("desc") ? (String) body.get("desc") : null;
            boolean encrypted = Boolean.parseBoolean(String.valueOf(body.getOrDefault("encrypted", "false")));

            if (!encrypted && !type.isValid(value)) {
                return error(String.format("配置值 [%s] 与声明类型 [%s] 不匹配", value, type));
            }

            String storedValue = value;
            if (encrypted) {
                // 按 key 所在的 db + namespace + env 选取对应的 CekManager，
                // 保证加密和解密使用同一个 CEK（避免跨 namespace/DB 时密钥不匹配）
                String ns  = parseNsFromKey(key);
                String env = parseEnvFromKey(key, db);
                CekManager targetCekManager = getCekManagerForNamespace(ns, env);
                byte[] cek = null;
                try {
                    cek = targetCekManager.getCurrentCek();
                    storedValue = AesSecureTool.encrypt(value, cek);
                } finally {
                    if (cek != null) {
                        Arrays.fill(cek, (byte) 0);
                    }
                }
            }

            String oldJson = multiDbManager.getFromDb(db, key);
            ConfigMeta oldMeta = ConfigMeta.parse(oldJson);
            ConfigMeta meta = new ConfigMeta(storedValue, type, desc, encrypted);
            meta.withNextVersion(oldMeta);

            multiDbManager.setToDb(db, key, meta.toJson());
            log.info("配置已更新: DB={}, key={}, type={}, encrypted={}, version={}", db, key, type, encrypted, meta.getVersion());
            return ok("配置已保存");
        } catch (Exception e) {
            return error("保存配置失败: " + e.getMessage());
        }
    }

    /**
     * 删除配置（需指定 db）。
     */
    @PostMapping("/configs/delete")
    public ResponseEntity<Map<String, Object>> deleteConfig(@RequestBody Map<String, Object> body) {
        try {
            int db = parseDb(body.get("db"));
            if (db == 0) {
                return error("DB0 为系统保留库，不允许删除业务配置");
            }
            String key = resolveFullConfigKey(body);
            boolean deleted = multiDbManager.deleteFromDb(db, key);
            if (deleted) {
                log.info("配置已删除: DB={}, key={}", db, key);
                return ok("配置已删除");
            } else {
                return error("配置不存在");
            }
        } catch (Exception e) {
            return error("删除配置失败: " + e.getMessage());
        }
    }

    // ── 批量删除配置 ──────────────────────────────────────────────────────────

    /**
     * 批量删除配置。
     * <p>
     * 请求体：
     * <pre>
     * {
     *   "db":   1,                                  // 目标 DB（不能为 0）
     *   "keys": ["ns:env:key1", "ns:env:key2"]      // 完整 key 列表
     * }
     * </pre>
     * 返回每条 key 的删除结果。
     */
    @PostMapping("/configs/batch-delete")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> batchDeleteConfigs(@RequestBody Map<String, Object> body) {
        try {
            int db = parseDb(body.get("db"));
            if (db == 0) {
                return error("DB0 为系统保留库，不允许删除业务配置");
            }
            Object keysObj = body.get("keys");
            if (!(keysObj instanceof List)) {
                return error("缺少 keys 字段或格式不正确");
            }
            List<?> rawKeys = (List<?>) keysObj;
            if (rawKeys.isEmpty()) {
                return error("待删除 key 列表不能为空");
            }
            List<Map<String, Object>> succeeded = new java.util.ArrayList<>();
            List<Map<String, Object>> failed = new java.util.ArrayList<>();
            for (Object kObj : rawKeys) {
                String key = String.valueOf(kObj).trim();
                try {
                    boolean deleted = multiDbManager.deleteFromDb(db, key);
                    if (deleted) {
                        Map<String, Object> item = new java.util.LinkedHashMap<>();
                        item.put("key", key);
                        succeeded.add(item);
                    } else {
                        Map<String, Object> item = new java.util.LinkedHashMap<>();
                        item.put("key", key);
                        item.put("reason", "配置不存在");
                        failed.add(item);
                    }
                } catch (Exception e) {
                    Map<String, Object> item = new java.util.LinkedHashMap<>();
                    item.put("key", key);
                    item.put("reason", e.getMessage());
                    failed.add(item);
                }
            }
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("succeeded", succeeded);
            data.put("failed", failed);
            data.put("totalSuccess", succeeded.size());
            data.put("totalFailed", failed.size());
            return ok(data);
        } catch (Exception e) {
            return error("批量删除配置失败: " + e.getMessage());
        }
    }

    // ── 批量复制 ──────────────────────────────────────────────────────────────

    /**
     * 批量复制配置到指定 DB / namespace / env。
     * <p>
     * 请求体：
     * <pre>
     * {
     *   "keys":      ["ns:env:key1", "ns:env:key2"],  // 源 key 列表（完整 key）
     *   "sourceDb":  0,                                // 源 DB
     *   "targetDb":  1,                                // 目标 DB
     *   "targetNamespace": "new-app",                  // 目标 namespace
     *   "targetEnv":       "test",                     // 目标 env
     *   "conflict":  "skip" | "overwrite"              // 冲突策略，默认 skip
     * }
     * </pre>
     * 返回每条 key 的复制结果（copied / skipped / failed）。
     */
    @PostMapping("/configs/copy")
    public ResponseEntity<Map<String, Object>> copyConfigs(@RequestBody Map<String, Object> body) {
        try {
            int sourceDb = parseDb(body.get("sourceDb"));
            int targetDb = parseDb(body.get("targetDb"));
            String targetNamespace = parseRequiredString(body, "targetNamespace");
            String targetEnv       = parseRequiredString(body, "targetEnv");
            String conflict = body.containsKey("conflict")
                    ? String.valueOf(body.get("conflict")).toLowerCase() : "skip";
            if (!conflict.equals("skip") && !conflict.equals("overwrite")) {
                return error("conflict 只支持 skip 或 overwrite");
            }

            Object keysObj = body.get("keys");
            if (!(keysObj instanceof List)) {
                return error("keys 必须为数组");
            }
            @SuppressWarnings("unchecked")
            List<String> keys = (List<String>) keysObj;
            if (keys.isEmpty()) {
                return error("keys 不能为空");
            }

            String targetPrefix = properties.buildKeyPrefix(targetNamespace, targetEnv);

            int copied = 0, skipped = 0, failed = 0;
            List<Map<String, Object>> results = new ArrayList<>();

            for (String srcKey : keys) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("sourceKey", srcKey);
                try {
                    // 读取源配置
                    String rawJson = multiDbManager.getFromDb(sourceDb, srcKey);
                    if (rawJson == null) {
                        r.put("status", "failed");
                        r.put("reason", "源 key 不存在");
                        failed++;
                        results.add(r);
                        continue;
                    }
                    ConfigMeta srcMeta = ConfigMeta.parse(rawJson);

                    // 计算目标 key：取源 key 中去掉源 namespace 前缀后的短 key
                    // 源 key 格式可能是 namespace:key 或 key（不含冒号）
                    String shortKey = srcKey;
                    int colonCount = 0;
                    for (char c : srcKey.toCharArray()) {
                        if (c == ':') {
                            colonCount++;
                        }
                    }
                    if (colonCount >= 1) {
                        // 去掉第一段（namespace），兼容 namespace:key 和 namespace:env:key 两种格式
                        int first = srcKey.indexOf(':');
                        shortKey = srcKey.substring(first + 1);
                    }
                    String targetKey = targetPrefix + shortKey;
                    r.put("targetKey", targetKey);

                    // 冲突检测
                    if ("skip".equals(conflict)) {
                        String existing = multiDbManager.getFromDb(targetDb, targetKey);
                        if (existing != null) {
                            r.put("status", "skipped");
                            r.put("reason", "目标 key 已存在（skip 策略）");
                            skipped++;
                            results.add(r);
                            continue;
                        }
                    }

                    // 写入目标（版本从 1 重新开始，updatedBy 标记为 copy）
                    // 加密配置：用源 CEK 解密，再用目标 CEK 重加密，保证目标环境可正常解密
                    String targetValue = srcMeta.getValue();
                    boolean targetEncrypted = srcMeta.isEncrypted();
                    if (srcMeta.isEncrypted()) {
                        String cipherText = resolveCipherText(srcMeta.getValue());
                        if (cipherText != null && AesSecureTool.isCipherText(cipherText)) {
                            try {
                                String srcNs  = parseNsFromKey(srcKey);
                                String srcEnv = properties.resolveEnvByDb(sourceDb);
                                CekManager srcCekMgr  = getCekManagerForNamespace(srcNs, srcEnv);
                                CekManager tgtCekMgr  = getCekManagerForNamespace(targetNamespace, targetEnv);
                                byte[] tgtCek = null;
                                try {
                                    String plainText = srcCekMgr.decryptWithFallback(cipherText);
                                    tgtCek = tgtCekMgr.getCurrentCek();
                                    targetValue = AesSecureTool.encrypt(plainText, tgtCek);
                                    log.debug("复制加密配置已重加密: {} -> {}", srcKey, targetKey);
                                } finally {
                                    if (tgtCek != null) {
                                        Arrays.fill(tgtCek, (byte) 0);
                                    }
                                }
                            } catch (Exception ex) {
                                log.warn("复制加密配置重加密失败 key={}，将保留原密文: {}", srcKey, ex.getMessage());
                            }
                        }
                    }

                    ConfigMeta targetMeta = new ConfigMeta(
                            targetValue,
                            srcMeta.getType() != null ? srcMeta.getType() : DataType.STRING,
                            srcMeta.getDesc(),
                            targetEncrypted
                    );
                    // 若目标已有记录（overwrite 策略），版本递增
                    String existingJson = multiDbManager.getFromDb(targetDb, targetKey);
                    ConfigMeta existingMeta = existingJson != null ? ConfigMeta.parse(existingJson) : null;
                    targetMeta.withNextVersion(existingMeta);

                    multiDbManager.setToDb(targetDb, targetKey, targetMeta.toJson());
                    r.put("status", "copied");
                    copied++;
                    log.info("配置已复制: {} DB{}:{} -> DB{}:{}", conflict, sourceDb, srcKey, targetDb, targetKey);
                } catch (Exception e) {
                    r.put("status", "failed");
                    r.put("reason", e.getMessage());
                    failed++;
                    log.warn("复制配置失败: DB{}:{} -> DB{}: {}", sourceDb, srcKey, targetDb, e.getMessage());
                }
                results.add(r);
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("copied",  copied);
            data.put("skipped", skipped);
            data.put("failed",  failed);
            data.put("total",   keys.size());
            data.put("results", results);
            return ok(data);
        } catch (Exception e) {
            log.error("批量复制配置失败", e);
            return error("批量复制失败: " + e.getMessage());
        }
    }

    // ── 加密工具 ──────────────────────────────────────────────────────────────

    /**
     * 加密工具：将明文加密为密文，使用指定应用（db + namespace）对应的 CEK。
     * <p>
     * 请求体字段：
     * <ul>
     *   <li>{@code namespace} — 目标 namespace（必填）</li>
     *   <li>{@code env}       — 目标环境（可选）；用于精确匹配 root.key 文件，
     *                           单机模式下若不传则按 DB 编号反查 env-db-mapping 自动推断</li>
     *   <li>{@code db}        — 目标 Redis DB 编号（可选）；若不传则自动从准入记录读取 assignedDb；
     *                           可先调用 {@code GET /admin/app/db-occupancy?env=xxx} 查询该 env 下各 DB 的占用情况</li>
     *   <li>{@code plainText} — 待加密的明文（必填）</li>
     * </ul>
     * 返回的密文与 {@code /api/configs/encrypt} 写入的密文使用同一套 CEK，
     * 应用端可正常解密。
     */
    @PostMapping("/encrypt")
    public ResponseEntity<Map<String, Object>> encrypt(@RequestBody Map<String, Object> body) {
        try {
            String namespace = body.containsKey("namespace")
                    ? String.valueOf(body.get("namespace")).trim()
                    : properties.getNamespace();
            if (namespace.isEmpty()) {
                return error("namespace 不能为空");
            }
            String env = body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null;
            String plainText = body.containsKey("plainText") ? String.valueOf(body.get("plainText")) : null;
            if (plainText == null || plainText.isEmpty()) {
                return error("plainText 不能为空");
            }
            // db 可选：不传时自动从准入记录读取 assignedDb（按 namespace+env 精确匹配）
            Integer dbParam = body.containsKey("db") ? parseDb(body.get("db")) : null;
            int db = resolveTargetDb(dbParam, namespace, env);

            CekManager targetCekManager = getCekManagerForNamespace(namespace, env);
            byte[] cek = null;
            try {
                cek = targetCekManager.getCurrentCek();
                String cipherText = AesSecureTool.encrypt(plainText, cek);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("cipherText", cipherText);
                data.put("db", db);
                data.put("namespace", namespace);
                data.put("cekVersion", targetCekManager.getCurrentVersion());
                return ok(data);
            } finally {
                if (cek != null) {
                    Arrays.fill(cek, (byte) 0);
                }
            }
        } catch (Exception e) {
            return error("加密失败: " + e.getMessage());
        }
    }

    /**
     * 解密工具接口：输入密文字符串，使用指定 namespace+env 的 CEK（从最新版本开始回退）解密，返回明文。
     * <ul>
     *   <li>{@code namespace} — 应用 namespace（必填）</li>
     *   <li>{@code env}       — 环境（可选）</li>
     *   <li>{@code cipherText}— 待解密的密文字符串（必填）</li>
     * </ul>
     */
    @PostMapping("/decrypt")
    public ResponseEntity<Map<String, Object>> decrypt(@RequestBody Map<String, Object> body) {
        try {
            String namespace = body.containsKey("namespace")
                    ? String.valueOf(body.get("namespace")).trim() : properties.getNamespace();
            if (namespace.isEmpty()) {
                return error("namespace 不能为空");
            }
            String env        = body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null;
            String cipherText = body.containsKey("cipherText") ? String.valueOf(body.get("cipherText")).trim() : null;
            if (cipherText == null || cipherText.isEmpty()) {
                return error("cipherText 不能为空");
            }
            if (!AesSecureTool.isCipherText(cipherText)) {
                return error("输入内容不是有效密文格式");
            }

            int db = resolveTargetDb(null, namespace, env);
            CekManager targetCekManager = getCekManagerForNamespace(namespace, env);
            try {
                String plainText = targetCekManager.decryptWithFallback(cipherText);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("plainText",   plainText);
                data.put("namespace",   namespace);
                data.put("db",          db);
                data.put("cekVersion",  targetCekManager.getCurrentVersion());
                log.info("解密工具调用: namespace={}, env={}, db={}", namespace, env, db);
                return ok(data);
            } catch (AesSecureTool.AesException e) {
                return error("解密失败: " + e.getMessage());
            }
        } catch (Exception e) {
            return error("解密失败: " + e.getMessage());
        }
    }

    /**
     * 解密指定 DB + key 的密文，返回明文。
     */
    @PostMapping("/configs/decrypt")
    public ResponseEntity<Map<String, Object>> decryptConfig(@RequestBody Map<String, Object> body) {
        try {
            int db = parseDb(body.get("db"));
            String key = resolveFullConfigKey(body);
            String rawJson = multiDbManager.getFromDb(db, key);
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
            try {
                // 从 key 中提取 namespace + env，按 db+namespace+env 选对应 CekManager
                String ns  = parseNsFromKey(key);
                String env = parseEnvFromKey(key, db);
                CekManager targetCekManager = getCekManagerForNamespace(ns, env);
                String plainText = targetCekManager.decryptWithFallback(cipherText);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("key", key);
                data.put("db", db);
                data.put("plainText", plainText);
                data.put("cipherText", cipherText);
                data.put("cekVersion", targetCekManager.getCurrentVersion());
                log.info("配置已解密查看: DB={}, key={}, ns={}", db, key, ns);
                return ok(data);
            } catch (AesSecureTool.AesException e) {
                log.warn("解密失败 DB={}, key={}: {}", db, key, e.getMessage());
                return error("解密失败: " + e.getMessage());
            }
        } catch (Exception e) {
            return error("解密失败: " + e.getMessage());
        }
    }

    /**
     * 加密明文并直接写入指定 DB。
     */
    @PostMapping("/configs/encrypt")
    public ResponseEntity<Map<String, Object>> encryptAndSave(@RequestBody Map<String, Object> body) {
        try {
            int db = parseDb(body.get("db"));
            if (db == 0) {
                return error("DB0 为系统保留库，不允许写入业务配置");
            }
            String key = resolveFullConfigKey(body);
            String plainText = parseRequiredString(body, "plainText");

            // 按 key 所在的 db + namespace + env 选取对应的 CekManager，
            // 保证加密和解密使用同一个 CEK（避免跨 namespace/DB 时密钥不匹配）
            String ns  = parseNsFromKey(key);
            String env = parseEnvFromKey(key, db);
            CekManager targetCekManager = getCekManagerForNamespace(ns, env);
            byte[] cek = null;
            try {
                cek = targetCekManager.getCurrentCek();
                String cipherText = AesSecureTool.encrypt(plainText, cek);

                String oldJson = multiDbManager.getFromDb(db, key);
                ConfigMeta oldMeta = ConfigMeta.parse(oldJson);

                DataType type = DataType.STRING;
                Object typeObj = body.get("type");
                if (typeObj != null) {
                    try { type = DataType.valueOf(typeObj.toString().toUpperCase()); } catch (Exception ignored) {}
                } else if (oldMeta != null && oldMeta.getType() != null) {
                    type = oldMeta.getType();
                }
                String desc = body.containsKey("desc") ? (String) body.get("desc")
                        : oldMeta != null ? oldMeta.getDesc() : null;

                ConfigMeta meta = new ConfigMeta(cipherText, type, desc, true);
                meta.withNextVersion(oldMeta);
                multiDbManager.setToDb(db, key, meta.toJson());
                log.info("加密配置已保存: DB={}, key={}, version={}", db, key, meta.getVersion());
                return ok("加密配置已保存");
            } finally {
                if (cek != null) {
                    Arrays.fill(cek, (byte) 0);
                }
            }
        } catch (Exception e) {
            return error("加密并保存失败: " + e.getMessage());
        }
    }

    // ── CEK 管理 ──────────────────────────────────────────────────────────────

    /**
     * 查询指定应用（db + namespace）的当前 CEK 版本。
     * <p>
     * 查询参数：
     * <ul>
     *   <li>{@code namespace} — 目标 namespace（可选，默认取全局配置）</li>
     *   <li>{@code db}        — 目标 Redis DB 编号（可选）；若不传且传了 namespace，
     *                           会自动从准入记录读取 assignedDb；均不传则默认为 DB0</li>
     *   <li>{@code env}       — 目标环境（可选）；用于精确匹配 root.key 文件</li>
     * </ul>
     */
    @GetMapping("/cek/version")
    public ResponseEntity<Map<String, Object>> getCekVersion(
            @RequestParam(required = false) Integer db,
            @RequestParam(required = false) String namespace,
            @RequestParam(required = false) String env) {
        String targetNs = (namespace != null && !namespace.trim().isEmpty())
                ? namespace.trim() : properties.getNamespace();
        String targetEnv = (env != null && !env.trim().isEmpty()) ? env.trim() : null;
        int targetDb = resolveTargetDb(db, targetNs, targetEnv);
        CekManager targetCekManager = getCekManagerForNamespace(targetNs, targetEnv);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("db", targetDb);
        data.put("namespace", targetNs);
        data.put("currentVersion", targetCekManager.getCurrentVersion());
        return ok(data);
    }

    /**
     * 初始化指定应用（db + namespace）的 CEK（不存在时自动生成）。
     * <p>
     * 请求体字段：
     * <ul>
     *   <li>{@code namespace} — 目标 namespace（可选，默认取全局配置）</li>
     *   <li>{@code db}        — 目标 Redis DB 编号（可选）；若不传且传了 namespace，
     *                           会自动从准入记录读取 assignedDb；均不传则默认为 DB0</li>
     *   <li>{@code env}       — 目标环境（可选）；用于精确匹配 root.key 文件</li>
     * </ul>
     */
    @PostMapping("/cek/init")
    public ResponseEntity<Map<String, Object>> initCek(@RequestBody(required = false) Map<String, Object> body) {
        try {
            String targetNs = (body != null && body.containsKey("namespace"))
                    ? String.valueOf(body.get("namespace")).trim() : properties.getNamespace();
            if (targetNs.isEmpty()) {
                targetNs = properties.getNamespace();
            }
            String targetEnv = (body != null && body.containsKey("env"))
                    ? String.valueOf(body.get("env")).trim() : null;
            Integer dbParam = (body != null && body.containsKey("db")) ? parseDb(body.get("db")) : null;
            int targetDb = resolveTargetDb(dbParam, targetNs, targetEnv);
            CekManager targetCekManager = getCekManagerForNamespace(targetNs, targetEnv);
            targetCekManager.initIfAbsent();
            return ok("CEK 初始化完成，DB=" + targetDb + ", namespace=" + targetNs
                    + ", 版本: " + targetCekManager.getCurrentVersion());
        } catch (Exception e) {
            return error("CEK 初始化失败: " + e.getMessage());
        }
    }

    /**
     * 轮转指定应用（namespace + env）的 CEK：生成新版本 CEK，版本号 +1。
     * <p>
     * 旧版本 CEK 在过渡期内（最多 2 个旧版本）仍可解密，新写入的配置将使用新版本 CEK 加密。
     * <p>
     * 请求体字段：
     * <ul>
     *   <li>{@code namespace}  — 目标 namespace（必填）</li>
     *   <li>{@code env}        — 目标环境（可选）</li>
     *   <li>{@code db}         — 目标 Redis DB 编号（可选，不传自动从准入记录读取）</li>
     *   <li>{@code reEncrypt}  — 是否重新加密该 namespace+env 下所有已加密配置（可选，默认 false）；
     *                            为 true 时，新 CEK 与所有重加密后的配置通过 Pipeline 一并写入 Redis</li>
     * </ul>
     */
    @PostMapping("/cek/rotate")
    public ResponseEntity<Map<String, Object>> rotateCek(@RequestBody Map<String, Object> body) {
        try {
            String namespace = parseRequiredString(body, "namespace");
            String env = body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null;
            Integer dbParam = body.containsKey("db") ? parseDb(body.get("db")) : null;
            boolean reEncrypt = Boolean.TRUE.equals(body.get("reEncrypt"))
                    || "true".equalsIgnoreCase(String.valueOf(body.getOrDefault("reEncrypt", "false")));
            int db = resolveTargetDb(dbParam, namespace, env);

            // ── 1. 用旧 CEK 解密所有加密配置（reEncrypt=true 时提前收集，避免新 CEK 写入后无法解密）──
            // key → 新密文 JSON
            Map<String, String> reEncryptedEntries = new LinkedHashMap<>();
            int reEncryptCount = 0;
            if (reEncrypt) {
                CekManager oldCekManager = getCekManagerForNamespace(namespace, env);
                String prefix = namespace + ":" + (env != null ? env + ":" : "");
                List<String> encryptedKeys = multiDbManager.scanInDb(db, prefix + "*");
                for (String fullKey : encryptedKeys) {
                    // 跳过 CEK 自身的 key
                    if (fullKey.contains(":cek:")) {
                        continue;
                    }
                    String rawJson = multiDbManager.getFromDb(db, fullKey);
                    if (rawJson == null) {
                        continue;
                    }
                    ConfigMeta meta;
                    try { meta = ConfigMeta.parse(rawJson); } catch (Exception ex) { continue; }
                    if (meta == null || !meta.isEncrypted()) {
                        continue;
                    }
                    // 用旧 CEK 解密
                    byte[] oldCek = null;
                    try {
                        String plainText = oldCekManager.decryptWithFallback(meta.getValue());
                        // 暂存明文，等新 CEK 生成后再加密
                        reEncryptedEntries.put(fullKey, plainText);
                    } catch (Exception ex) {
                        log.warn("CEK 轮转：跳过无法解密的 key={}, error={}", fullKey, ex.getMessage());
                    } finally {
                        if (oldCek != null) {
                            Arrays.fill(oldCek, (byte) 0);
                        }
                    }
                }
            }

            // ── 2. 生成新版本 CEK 并写入 Redis ──
            CekManager targetCekManager = getCekManagerForNamespace(namespace, env);
            int oldVersion = targetCekManager.getCurrentVersion();
            int newVersion = oldVersion + 1;
            targetCekManager.generateAndStoreCek(newVersion);

            // ── 3. 用新 CEK 重新加密，与新 CEK 一并 pipeline 写入 ──
            if (reEncrypt && !reEncryptedEntries.isEmpty()) {
                // 更新 currentVersion，使 getCek(newVersion) 可用
                targetCekManager.setCurrentVersion(newVersion);
                Map<String, String> pipelineEntries = new LinkedHashMap<>();
                byte[] newCek = null;
                try {
                    newCek = targetCekManager.getCurrentCek();
                    for (Map.Entry<String, String> e : reEncryptedEntries.entrySet()) {
                        String newCipherText = AesSecureTool.encrypt(e.getValue(), newCek);
                        // 读取原始 meta，替换 value
                        String rawJson = multiDbManager.getFromDb(db, e.getKey());
                        ConfigMeta meta = rawJson != null ? ConfigMeta.parse(rawJson) : new ConfigMeta();
                        if (meta == null) {
                            meta = new ConfigMeta();
                        }
                        meta.setValue(newCipherText);
                        meta.setEncrypted(true);
                        meta.setUpdatedAt(System.currentTimeMillis());
                        meta.setUpdatedBy("cek-rotate");
                        meta.setVersion(meta.getVersion() + 1);
                        pipelineEntries.put(e.getKey(), meta.toJson());
                        reEncryptCount++;
                    }
                } finally {
                    if (newCek != null) {
                        Arrays.fill(newCek, (byte) 0);
                    }
                }
                // pipeline 批量写入所有重加密配置（新 CEK 已在 generateAndStoreCek 中写入）
                if (!pipelineEntries.isEmpty()) {
                    multiDbManager.pipelinedSetToDb(db, pipelineEntries);
                    log.info("CEK 轮转：重加密配置已 pipeline 写入，count={}, namespace={}, env={}, db={}",
                            reEncryptCount, namespace, env, db);
                }
            } else {
                // 不重加密，直接更新 currentVersion
                targetCekManager.setCurrentVersion(newVersion);
            }

            // ── 4. 清除 cekManagerCache，下次重新构建 ──
            String cacheKey = namespace + ":" + (env != null ? env : "");
            cekManagerCache.remove(cacheKey);

            log.info("CEK 轮转完成: namespace={}, env={}, db={}, {} -> {}, reEncrypt={}, reEncryptCount={}",
                    namespace, env, db, oldVersion, newVersion, reEncrypt, reEncryptCount);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("namespace",      namespace);
            data.put("env",            env);
            data.put("db",             db);
            data.put("oldVersion",     oldVersion);
            data.put("newVersion",     newVersion);
            data.put("reEncrypt",      reEncrypt);
            data.put("reEncryptCount", reEncryptCount);
            return ok(data);
        } catch (Exception e) {
            log.error("CEK 轮转失败: namespace={}", body.get("namespace"), e);
            return error("CEK 轮转失败: " + e.getMessage());
        }
    }

    // ── 导航树（db → 应用列表，含在线/离线状态）─────────────────────────────

    /**
     * 返回导航树，供前端左侧面板渲染。
     * <p>
     * 数据来源：
     * <ol>
     *   <li>注册表（config-center:registry:*）— 标记为 online=true</li>
     *   <li>SCAN 各 DB 自动发现的 namespace:env: 前缀 — 标记为 online=false（离线应用）</li>
     * </ol>
     * 返回结构：
     * <pre>
     * {
     *   "dbs": [
     *     {
     *       "db": 0,
     *       "apps": [
     *         { "namespace": "default", "env": "prod", "online": true,
     *           "instanceCount": 2, "lastHeartbeat": 1234567890, "configCount": 15 }
     *       ]
     *     }
     *   ],
     *   "matrix": {
     *     "namespaces": ["default","myapp"],
     *     "envs": ["prod","staging"],
     *     "cells": { "default:prod": {"db":0,"count":15,"online":true}, ... }
     *   }
     * }
     * </pre>
     */
    @GetMapping("/nav")
    public ResponseEntity<Map<String, Object>> getNav() {
        try {
            // key = "db:namespace:env"
            Map<String, NavEntry> entryMap = new LinkedHashMap<>();

            // 预加载所有应用准入记录（DB0），用于查询 assignedDb
            // 新格式：每个 env 独立一条记录，key = "namespace:env", value = assignedDb
            // 同时保留 namespace 级别的映射（取第一条 active 记录），供两段格式 key 回退使用
            // "namespace:env" -> assignedDb
            // namespace -> assignedDb (首条)
            Map<String, Integer> nsEnvAssignedDb = new HashMap<>(32);
            Map<String, Integer> nsAssignedDb    = new HashMap<>(32);
            try {
                appAdminService.listApps().forEach(m -> {
                    String ns  = String.valueOf(m.getOrDefault("namespace", ""));
                    String env = String.valueOf(m.getOrDefault("env", ""));
                    Object dbObj = m.get("assignedDb");
                    if (!ns.isEmpty() && dbObj != null) {
                        int db = Integer.parseInt(String.valueOf(dbObj));
                        if (!env.isEmpty()) {
                            nsEnvAssignedDb.put(ns + ":" + env, db);
                        }
                        // 只记录第一条
                        nsAssignedDb.putIfAbsent(ns, db);
                    }
                });
            } catch (Exception ex) {
                log.warn("预加载应用准入记录失败，将回退到注册记录所在 DB: {}", ex.getMessage());
            }

            // ① 从注册表读取应用实例（注册记录存在 DB0，只扫描 DB0）
            // 在线判断：online 字段为 true 且 lastHeartbeat 距今 ≤ 90 秒
            final long nowMs = System.currentTimeMillis();
            final long offlineThresholdMs = 90_000L;
            List<String> registryKeys = multiDbManager.scanInDb(0, "config-center:registry:*");
            for (String fullKey : registryKeys) {
                String rawJson = multiDbManager.getFromDb(0, fullKey);
                if (rawJson == null) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> info = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(rawJson, Map.class);
                    String ns  = String.valueOf(info.getOrDefault("namespace", ""));
                    String env = String.valueOf(info.getOrDefault("env", ""));
                    if (ns.isEmpty() || env.isEmpty()) {
                        continue;
                    }

                    // 从准入记录取 assignedDb：优先按 namespace:env 精确匹配，回退到 namespace 首条
                    Integer assignedDb = nsEnvAssignedDb.getOrDefault(ns + ":" + env, nsAssignedDb.get(ns));
                    if (assignedDb == null || assignedDb == 0) {
                        continue;
                    }

                    // 判断该实例是否在线：online 字段为 true 且心跳未超时
                    Object hbObj = info.get("lastHeartbeat");
                    long hbLong = hbObj != null ? Long.parseLong(String.valueOf(hbObj)) : 0L;
                    boolean onlineFlag = Boolean.TRUE.equals(info.get("online"))
                            || "true".equalsIgnoreCase(String.valueOf(info.get("online")));
                    boolean heartbeatFresh = (nowMs - hbLong) <= offlineThresholdMs;
                    boolean instanceOnline = onlineFlag && heartbeatFresh;

                    String mapKey = assignedDb + ":" + ns + ":" + env;
                    NavEntry entry = entryMap.computeIfAbsent(mapKey,
                            k -> new NavEntry(assignedDb, ns, env));
                    entry.instanceCount++;
                    if (hbLong > entry.lastHeartbeat) {
                        entry.lastHeartbeat = hbLong;
                    }
                    // 只要有一个实例在线，整个 entry 就标记为在线
                    if (instanceOnline) {
                        entry.online = true;
                    }

                    // 收集实例信息（ip / instanceId / lastHeartbeat / online）
                    Map<String, Object> inst = new LinkedHashMap<>();
                    inst.put("instanceId",    info.getOrDefault("instanceId", ""));
                    inst.put("ip",            info.getOrDefault("ip", ""));
                    inst.put("lastHeartbeat", hbObj);
                    inst.put("online",        instanceOnline);
                    entry.instances.add(inst);
                } catch (Exception e) {
                    log.warn("解析注册记录失败 key={}: {}", fullKey, e.getMessage());
                }
            }

            // ② 从 NamespaceRegistry 补充离线应用（无需 SCAN，直接由 DB0 注册信息驱动）
            Map<Integer, Set<String>> dbToNamespaces = namespaceRegistry.getDbToNamespaces();
            for (Map.Entry<Integer, Set<String>> dbEntry : dbToNamespaces.entrySet()) {
                int currentDb = dbEntry.getKey();
                if (currentDb == 0) {
                    continue;
                }
                for (String ns : dbEntry.getValue()) {
                    String env = properties.resolveEnvByDb(currentDb);
                    if (env == null || env.isEmpty()) {
                        continue;
                    }
                    String mapKey = currentDb + ":" + ns + ":" + env;
                    entryMap.computeIfAbsent(mapKey, k -> new NavEntry(currentDb, ns, env));
                }
            }

            // ③ 统计每个 entry 的配置数量（精准扫描目标 DB）
            for (NavEntry entry : entryMap.values()) {
                String prefix = properties.buildKeyPrefix(entry.namespace, entry.env);
                entry.configCount = multiDbManager.scanInDb(entry.db, prefix + "*").size();
            }

            // ④ 按 db 分组，构建导航树（排除 DB0）
            Map<Integer, List<Map<String, Object>>> dbGroups = new LinkedHashMap<>();
            for (int db : multiDbManager.getScanDbs()) {
                // DB0 不显示在导航树
                if (db == 0) {
                    continue;
                }
                dbGroups.put(db, new ArrayList<>());
            }
            for (NavEntry e : entryMap.values()) {
                // 不展示 DB0 的 entry
                if (e.db == 0) {
                    continue;
                }
                dbGroups.computeIfAbsent(e.db, k -> new ArrayList<>()).add(e.toMap());
            }

            List<Map<String, Object>> dbs = new ArrayList<>();
            for (Map.Entry<Integer, List<Map<String, Object>>> g : dbGroups.entrySet()) {
                Map<String, Object> dbNode = new LinkedHashMap<>();
                dbNode.put("db", g.getKey());
                List<Map<String, Object>> apps = g.getValue();
                apps.sort(Comparator.comparing(a -> String.valueOf(a.get("namespace"))));
                dbNode.put("apps", apps);
                dbs.add(dbNode);
            }

            // ⑤ 构建关系矩阵（排除 DB0 的 entry）
            Set<String> namespaceSet = new LinkedHashSet<>();
            Set<String> envSet = new LinkedHashSet<>();
            for (NavEntry e : entryMap.values()) {
                if (e.db == 0) {
                    continue;
                }
                namespaceSet.add(e.namespace);
                envSet.add(e.env);
            }
            Map<String, Object> cells = new LinkedHashMap<>();
            for (NavEntry e : entryMap.values()) {
                if (e.db == 0) {
                    continue;
                }
                String cellKey = e.namespace + ":" + e.env;
                // 同一 namespace:env 可能在多个 DB，取 configCount 最大的那个
                @SuppressWarnings("unchecked")
                Map<String, Object> existing = (Map<String, Object>) cells.get(cellKey);
                if (existing == null || e.configCount > (int) existing.get("configCount")) {
                    cells.put(cellKey, e.toMap());
                }
            }
            Map<String, Object> matrix = new LinkedHashMap<>();
            matrix.put("namespaces", new ArrayList<>(namespaceSet));
            matrix.put("envs", new ArrayList<>(envSet));
            matrix.put("cells", cells);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("dbs", dbs);
            result.put("matrix", matrix);
            return ok(result);
        } catch (Exception e) {
            log.error("获取导航树失败", e);
            return error("获取导航树失败: " + e.getMessage());
        }
    }

    /** 导航树节点内部数据结构 */
    private static class NavEntry {
        int db; String namespace; String env;
        boolean online = false; int instanceCount = 0;
        long lastHeartbeat = 0; int configCount = 0;
        /** 在线实例列表，每项含 instanceId / ip / lastHeartbeat */
        List<Map<String, Object>> instances = new ArrayList<>();
        NavEntry(int db, String namespace, String env) {
            this.db = db; this.namespace = namespace; this.env = env;
        }
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("db", db); m.put("namespace", namespace); m.put("env", env);
            m.put("online", online); m.put("instanceCount", instanceCount);
            m.put("lastHeartbeat", lastHeartbeat > 0 ? lastHeartbeat : null);
            m.put("configCount", configCount);
            m.put("instances", instances);
            return m;
        }
    }

    // ── 应用注册列表（跨 DB 聚合）────────────────────────────────────────────

    @GetMapping("/registry")
    public ResponseEntity<Map<String, Object>> listRegistry() {
        try {
            Map<String, Map<String, Object>> groupMap = new LinkedHashMap<>();

            // 注册记录统一存在 DB0，只需扫描 DB0
            List<String> registryKeys = multiDbManager.scanInDb(0, "config-center:registry:*");
            for (String fullKey : registryKeys) {
                String rawJson = multiDbManager.getFromDb(0, fullKey);
                if (rawJson == null) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> info = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(rawJson, Map.class);
                    String env       = String.valueOf(info.getOrDefault("env", ""));
                    String namespace = String.valueOf(info.getOrDefault("namespace", ""));
                    String groupKey  = "0:" + env + ":" + namespace;

                    groupMap.compute(groupKey, (k, existing) -> {
                        if (existing == null) {
                            Map<String, Object> group = new LinkedHashMap<>();
                            group.put("db", 0);
                            group.put("env", env);
                            group.put("namespace", namespace);
                            group.put("instanceCount", 1);
                            group.put("lastHeartbeat", info.get("lastHeartbeat"));
                            group.put("instances", new ArrayList<>(
                                    Collections.singletonList(buildInstanceView(info))));
                            return group;
                        } else {
                            int count = (int) existing.get("instanceCount");
                            existing.put("instanceCount", count + 1);
                            Object newHb = info.get("lastHeartbeat");
                            Object oldHb = existing.get("lastHeartbeat");
                            if (newHb != null && (oldHb == null ||
                                    Long.parseLong(String.valueOf(newHb)) > Long.parseLong(String.valueOf(oldHb)))) {
                                existing.put("lastHeartbeat", newHb);
                            }
                            @SuppressWarnings("unchecked")
                            List<Object> instances = (List<Object>) existing.get("instances");
                            instances.add(buildInstanceView(info));
                            return existing;
                        }
                    });
                } catch (Exception e) {
                    log.warn("解析注册记录失败，key={}: {}", fullKey, e.getMessage());
                }
            }

            List<Map<String, Object>> result = new ArrayList<>(groupMap.values());
            result.sort(Comparator
                    .comparingInt((Map<String, Object> g) -> (int) g.get("db"))
                    .thenComparing(g -> String.valueOf(g.get("namespace")))
            );
            return ok(result);
        } catch (Exception e) {
            log.error("获取应用注册列表失败", e);
            return error("获取应用注册列表失败: " + e.getMessage());
        }
    }

    // ── 健康检查 ──────────────────────────────────────────────────────────────

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        try {
            // 用 DB 0 做连通性探测
            multiDbManager.getFromDb(0, "__health_check__");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "UP");
            data.put("redis", "connected");
            data.put("namespace", properties.getNamespace());
            data.put("env", properties.getEnv());
            data.put("scanDbs", multiDbManager.getScanDbs());
            data.put("cekVersion", properties.getCek().getCurrentVersion());
            return ok(data);
        } catch (Exception e) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "DOWN");
            data.put("redis", "disconnected");
            data.put("error", e.getMessage());
            return ResponseEntity.status(503).body(data);
        }
    }

    // ── 应用准入管理（Admin）────────────────────────────────────────────────

    /**
     * 返回 env-db-mapping 中配置的所有 env 名称列表，供前端下拉框使用。
     */
    @GetMapping("/admin/app/envs")
    public ResponseEntity<Map<String, Object>> getEnvList() {
        try {
            List<String> envs = new ArrayList<>(properties.getEnvDbMapping().keySet());
            Collections.sort(envs);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("envs", envs);
            return ok(result);
        } catch (Exception e) {
            return error("获取 env 列表失败: " + e.getMessage());
        }
    }

    /**
     * 预览自动分配 DB：根据 namespace + allowedEnvs 计算将分配的 DB 编号。
     * <p>
     * 查询参数：
     * <ul>
     *   <li>{@code namespace}   — 应用命名空间（必填）</li>
     *   <li>{@code allowedEnvs} — 允许的环境，逗号分隔（必填）</li>
     * </ul>
     */
    @GetMapping("/admin/app/auto-assign-db")
    public ResponseEntity<Map<String, Object>> previewAutoAssignDb(
            @RequestParam String namespace,
            @RequestParam String allowedEnvs) {
        try {
            if (namespace == null || namespace.trim().isEmpty()) {
                return error("namespace 不能为空");
            }
            if (allowedEnvs == null || allowedEnvs.trim().isEmpty()) {
                return error("allowedEnvs 不能为空");
            }
            List<String> envList = Arrays.stream(allowedEnvs.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (envList.isEmpty()) {
                return error("allowedEnvs 格式不正确");
            }
            // 每个 env 独立分配 DB
            Map<String, Integer> envDbMap = appAdminService.autoAssignDbPerEnv(namespace.trim(), envList);
            List<String> noConfig = envDbMap.entrySet().stream()
                    .filter(e -> e.getValue() < 0)
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());
            if (!noConfig.isEmpty()) {
                return error("以下 env 在 env-db-mapping 中无可用 DB 配置: " + noConfig);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("namespace", namespace.trim());
            result.put("envDbMap",  envDbMap);
            return ok(result);
        } catch (Exception e) {
            return error("预览自动分配 DB 失败: " + e.getMessage());
        }
    }

    /**
     * 查询指定 env 下各 DB 的占用情况，供注册应用时选择 DB 使用。
     * <p>
     * 返回该 env 在 env-db-mapping 中配置的全部 DB，以及每个 DB 当前被哪个应用占用（null 表示空闲）。
     * <p>
     * 示例响应：
     * <pre>
     * {
     *   "env": "test",
     *   "dbOccupancy": {
     *     "4": null,           // 空闲，可分配
     *     "5": "order-service" // 已被 order-service 占用
     *   }
     * }
     * </pre>
     */
    @GetMapping("/admin/app/db-occupancy")
    public ResponseEntity<Map<String, Object>> getDbOccupancy(@RequestParam String env) {
        try {
            List<Integer> dbs = properties.getDbsForEnv(env);
            if (dbs.isEmpty()) {
                return error("env='" + env + "' 在 env-db-mapping 中不存在，请检查管理端配置");
            }
            Map<Integer, String> occupancy = appAdminService.getDbOccupancyForEnv(env);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("env", env);
            result.put("dbOccupancy", occupancy);
            return ok(result);
        } catch (Exception e) {
            return error("查询 DB 占用情况失败: " + e.getMessage());
        }
    }

    /**
     * 生成 Root Key：用用户提供的指纹字符串 + 随机熵，通过 HKDF 派生 32 字节根密钥，以 Base64 返回。
     * <p>
     * 不存盘，仅返回给前端，由用户自行保存后再粘贴到注册表单。
     * <ul>
     *   <li>{@code fingerprint} — 用户自定义指纹（可选，如项目名/负责人/备注等），用于增加可追溯性</li>
     * </ul>
     */
    @PostMapping("/admin/app/gen-rootkey")
    public ResponseEntity<Map<String, Object>> genRootKey(@RequestBody(required = false) Map<String, Object> body) {
        try {
            String fingerprint = (body != null && body.containsKey("fingerprint"))
                    ? String.valueOf(body.get("fingerprint")).trim() : "";

            // 1. 生成 32 字节随机 IKM（主熵源）
            byte[] ikm = new byte[32];
            new java.security.SecureRandom().nextBytes(ikm);

            // 2. salt = SHA-256(指纹)，若指纹为空则用全零 salt
            byte[] salt;
            if (!fingerprint.isEmpty()) {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                salt = md.digest(fingerprint.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } else {
                // all-zero salt
            salt = new byte[32];
            }

            // 3. HKDF-Extract: PRK = HMAC-SHA256(salt, ikm)
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(salt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);

            // 4. HKDF-Expand: OKM = HMAC-SHA256(PRK, info || 0x01)，取前 32 字节
            byte[] info = "niming-rootkey".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            mac.init(new javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 0x01);
            // HmacSHA256 输出恰好 32 字节
            byte[] okm = mac.doFinal();

            String rootKeyBase64 = Base64.getEncoder().encodeToString(okm);

            // 安全清零中间值
            Arrays.fill(ikm,  (byte) 0);
            Arrays.fill(prk,  (byte) 0);
            Arrays.fill(okm,  (byte) 0);

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("rootKeyBase64", rootKeyBase64);
            data.put("fingerprint",   fingerprint.isEmpty() ? null : fingerprint);
            log.info("生成 Root Key，指纹: {}", fingerprint.isEmpty() ? "(无)" : fingerprint);
            return ok(data);
        } catch (Exception e) {
            return error("生成 Root Key 失败: " + e.getMessage());
        }
    }

    /**
     * 注册新应用（或为已有应用追加新 env）。
     * <p>
     * 请求体字段：
     * <ul>
     *   <li>{@code namespace}      — 应用命名空间（必填）</li>
     *   <li>{@code assignedDb}     — 从该 env 可用 DB 列表中选定的 DB 编号，不能为 0（必填）；
     *                                可先调用 {@code GET /admin/app/db-occupancy?env=xxx} 查询空闲 DB</li>
     *   <li>{@code allowedEnvs}    — 允许接入的环境列表，如 ["prod","staging"]（必填）；
     *                                assignedDb 必须属于其中某个 env</li>
     *   <li>{@code rootKeyContent} — Base64 编码的 32 字节根密钥（必填）</li>
     *   <li>{@code remark}         — 备注说明（可选）</li>
     * </ul>
     */
    @PostMapping("/admin/app/register")
    public ResponseEntity<Map<String, Object>> registerApp(@RequestBody Map<String, Object> body) {
        try {
            String namespace = parseRequiredString(body, "namespace");
            String rootKeyContent = parseRequiredString(body, "rootKeyContent");
            String remark = body.containsKey("remark") ? String.valueOf(body.get("remark")) : "";

            Object envsObj = body.get("allowedEnvs");
            if (!(envsObj instanceof List)) {
                return error("allowedEnvs 必须为数组，如 [\"prod\",\"staging\"]");
            }
            @SuppressWarnings("unchecked")
            List<String> allowedEnvs = (List<String>) envsObj;

            // 每个 env 独立分配 DB：优先使用前端传入的 envDbMap，否则自动分配
            Map<String, Integer> envDbMap;
            if (body.containsKey("envDbMap") && body.get("envDbMap") instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> raw = (Map<String, Object>) body.get("envDbMap");
                envDbMap = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : raw.entrySet()) {
                    envDbMap.put(e.getKey(), Integer.parseInt(String.valueOf(e.getValue())));
                }
            } else {
                envDbMap = appAdminService.autoAssignDbPerEnv(namespace, allowedEnvs);
                List<String> noConfig = envDbMap.entrySet().stream()
                        .filter(e -> e.getValue() < 0).map(Map.Entry::getKey)
                        .collect(Collectors.toList());
                if (!noConfig.isEmpty()) {
                    return error("以下 env 在 env-db-mapping 中无可用 DB 配置: " + noConfig);
                }
            }

            Map<String, Object> result = appAdminService.registerApp(namespace, envDbMap, rootKeyContent, remark);
            if (Boolean.TRUE.equals(result.get("success"))) {
                // 注册成功后为每个 env 初始化 CEK
                Map<String, Object> data = result.get("data") != null
                        ? new LinkedHashMap<>((Map<String, Object>) result.get("data"))
                        : new LinkedHashMap<>();
                int cekVersion = initCekForEnvs(namespace, envDbMap);
                data.put("cekVersion", cekVersion);
                return ok(data);
            } else {
                return error(String.valueOf(result.get("message")));
            }
        } catch (Exception e) {
            return error("注册应用失败: " + e.getMessage());
        }
    }

    /**
     * 注册新应用（文件上传模式，multipart/form-data）。
     * <p>
     * 表单字段：
     * <ul>
     *   <li>{@code namespace}   — 应用命名空间（必填）</li>
     *   <li>{@code assignedDb}  — 从该 env 可用 DB 列表中选定的 DB 编号，不能为 0（必填）；
     *                             可先调用 {@code GET /admin/app/db-occupancy?env=xxx} 查询空闲 DB；
     *                             assignedDb 必须属于 allowedEnvs 中某个 env 在 env-db-mapping 中的列表</li>
     *   <li>{@code allowedEnvs} — 允许接入的环境，逗号分隔，如 {@code prod,staging}（必填）；
     *                             assignedDb 必须属于其中某个 env</li>
     *   <li>{@code rootKeyFile} — root.key 文件（必填，直接存盘，兼容原始 32 字节二进制和 Base64 文本两种格式）</li>
     *   <li>{@code remark}      — 备注说明（可选）</li>
     * </ul>
     */
    @PostMapping(value = "/admin/app/register-upload", consumes = "multipart/form-data")
    public ResponseEntity<Map<String, Object>> registerAppMultipart(
            @RequestParam String namespace,
            @RequestParam(required = false, defaultValue = "-1") int assignedDb,
            @RequestParam String allowedEnvs,
            @RequestParam org.springframework.web.multipart.MultipartFile rootKeyFile,
            @RequestParam(required = false, defaultValue = "") String remark) {
        try {
            if (rootKeyFile == null || rootKeyFile.isEmpty()) {
                return error("rootKeyFile 不能为空");
            }
            List<String> envList = Arrays.stream(allowedEnvs.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (envList.isEmpty()) {
                return error("allowedEnvs 不能为空");
            }

            byte[] keyBytes = rootKeyFile.getBytes();
            // 每个 env 独立分配 DB
            Map<String, Integer> envDbMap = appAdminService.autoAssignDbPerEnv(namespace, envList);
            List<String> noConfig = envDbMap.entrySet().stream()
                    .filter(e -> e.getValue() < 0).map(Map.Entry::getKey)
                    .collect(Collectors.toList());
            if (!noConfig.isEmpty()) {
                return error("以下 env 在 env-db-mapping 中无可用 DB 配置: " + noConfig);
            }
            Map<String, Object> result = appAdminService.registerAppWithFileBytes(namespace, envDbMap, keyBytes, remark);
            if (Boolean.TRUE.equals(result.get("success"))) {
                // 注册成功后为每个 env 初始化 CEK
                Map<String, Object> data = result.get("data") != null
                        ? new LinkedHashMap<>((Map<String, Object>) result.get("data"))
                        : new LinkedHashMap<>();
                int cekVersion = initCekForEnvs(namespace, envDbMap);
                data.put("cekVersion", cekVersion);
                return ok(data);
            } else {
                return error(String.valueOf(result.get("message")));
            }
        } catch (Exception e) {
            return error("注册应用失败: " + e.getMessage());
        }
    }

    /**
     * 查询所有已注册应用的准入信息（脱敏，不含 rootKeyContent）。
     */
    @GetMapping("/admin/app/list")
    public ResponseEntity<Map<String, Object>> listApps() {
        try {
            List<Map<String, Object>> apps = appAdminService.listApps();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("total", apps.size());
            result.put("items", apps);
            return ok(result);
        } catch (Exception e) {
            log.error("查询应用准入列表失败", e);
            return error("查询应用列表失败: " + e.getMessage());
        }
    }

    /**
     * 禁用指定应用（将 status 置为 disabled）。
     * <p>
     * 请求体字段：{@code namespace}（必填）、{@code env}（可选，不传则禁用所有 env）。
     */
    @PostMapping("/admin/app/disable")
    public ResponseEntity<Map<String, Object>> disableApp(@RequestBody Map<String, Object> body) {
        try {
            String namespace = parseRequiredString(body, "namespace");
            String env = body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null;
            Map<String, Object> result = (env != null && !env.isEmpty())
                    ? appAdminService.setEnvStatus(namespace, env, "disabled")
                    : appAdminService.disableApp(namespace);
            if (Boolean.TRUE.equals(result.get("success"))) {
                return ok(result.get("data") != null ? result.get("data") : result.get("message"));
            } else {
                return error(String.valueOf(result.get("message")));
            }
        } catch (Exception e) {
            return error("禁用应用失败: " + e.getMessage());
        }
    }

    /**
     * 启用指定应用（将 status 置为 active）。
     * <p>
     * 请求体字段：{@code namespace}（必填）、{@code env}（可选，不传则启用所有 env）。
     */
    @PostMapping("/admin/app/enable")
    public ResponseEntity<Map<String, Object>> enableApp(@RequestBody Map<String, Object> body) {
        try {
            String namespace = parseRequiredString(body, "namespace");
            String env = body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null;
            Map<String, Object> result = (env != null && !env.isEmpty())
                    ? appAdminService.setEnvStatus(namespace, env, "active")
                    : appAdminService.enableApp(namespace);
            if (Boolean.TRUE.equals(result.get("success"))) {
                return ok(result.get("data") != null ? result.get("data") : result.get("message"));
            } else {
                return error(String.valueOf(result.get("message")));
            }
        } catch (Exception e) {
            return error("启用应用失败: " + e.getMessage());
        }
    }

    /**
     * 删除指定应用的准入记录（仅允许删除 disabled 状态的条目）。
     * <p>
     * 请求体字段：{@code namespace}（必填）、{@code env}（可选，不传则删除所有 disabled 条目）。
     * 安全限制：只有 disabled 状态的记录才可删除，active 记录需先禁用再删除。
     */
    @PostMapping("/admin/app/delete")
    public ResponseEntity<Map<String, Object>> deleteApp(@RequestBody Map<String, Object> body) {
        try {
            String namespace = parseRequiredString(body, "namespace");
            String env = body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null;
            Map<String, Object> result = appAdminService.deleteApp(namespace, env);
            if (Boolean.TRUE.equals(result.get("success"))) {
                return ok(result.get("data") != null ? result.get("data") : result.get("message"));
            } else {
                return error(String.valueOf(result.get("message")));
            }
        } catch (Exception e) {
            return error("删除应用失败: " + e.getMessage());
        }
    }

    // ── root.key 导出 ─────────────────────────────────────────────────────────

    /**
     * 批量删除应用准入记录（仅允许删除 disabled 状态的条目）。
     * <p>
     * 请求体字段：{@code items}（必填），数组，每项包含 {@code namespace}（必填）和 {@code env}（可选）。
     */
    @PostMapping("/admin/app/batch-delete")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> batchDeleteApps(@RequestBody Map<String, Object> body) {
        try {
            Object itemsObj = body.get("items");
            if (!(itemsObj instanceof List)) {
                return error("缺少 items 字段或格式不正确");
            }
            List<Map<String, String>> items = new java.util.ArrayList<>();
            for (Object o : (List<?>) itemsObj) {
                if (o instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    Map<String, String> item = new java.util.LinkedHashMap<>();
                    item.put("namespace", m.get("namespace") != null ? String.valueOf(m.get("namespace")).trim() : null);
                    item.put("env", m.get("env") != null ? String.valueOf(m.get("env")).trim() : null);
                    items.add(item);
                }
            }
            Map<String, Object> result = appAdminService.batchDeleteApps(items);
            if (Boolean.TRUE.equals(result.get("success"))) {
                return ok(result.get("data") != null ? result.get("data") : result.get("message"));
            } else {
                return error(String.valueOf(result.get("message")));
            }
        } catch (Exception e) {
            return error("批量删除应用失败: " + e.getMessage());
        }
    }

    /**
     * 导出指定应用某个 env 的 root.key 文件。
     * <p>
     * 请求参数：{@code namespace}（必填）、{@code env}（必填）。
     * 响应为文件附件，Content-Disposition: attachment; filename={namespace}-{env}-root.key
     */
    @GetMapping("/admin/app/export-key")
    public ResponseEntity<?> exportRootKey(
            @RequestParam String namespace,
            @RequestParam String env) {
        try {
            if (namespace == null || namespace.trim().isEmpty()) {
                return error("namespace 不能为空");
            }
            if (env == null || env.trim().isEmpty()) {
                return error("env 不能为空");
            }
            namespace = namespace.trim();
            env = env.trim();

            String namespaceRootKeyDir = properties.getNamespaceRootKeyDir();
            if (namespaceRootKeyDir == null || namespaceRootKeyDir.trim().isEmpty()) {
                return error("管理端未配置 namespace-root-key-dir，无法导出 root.key 文件");
            }

            java.nio.file.Path keyFile = java.nio.file.Paths.get(namespaceRootKeyDir.trim(),
                    namespace + "-" + env + "-root.key");
            if (!java.nio.file.Files.exists(keyFile)) {
                return error("root.key 文件不存在: " + keyFile.toAbsolutePath());
            }
            byte[] content = java.nio.file.Files.readAllBytes(keyFile);
            String fileName = namespace + "-" + env + "-root.key";

            return ResponseEntity.ok()
                    .header("Content-Disposition", "attachment; filename=\"" + fileName + "\"")
                    .header("Content-Type", "application/octet-stream")
                    .header("Content-Length", String.valueOf(content.length))
                    .body(content);
        } catch (Exception e) {
            log.error("导出 root.key 失败: namespace={}, env={}", namespace, env, e);
            return error("导出 root.key 失败: " + e.getMessage());
        }
    }

    // ── CEK 按 namespace 动态获取 ────────────────────────────────────────────

    /**
     * 注册成功后为指定 namespace 的每个 env 初始化 CEK（若已存在则跳过）。
     *
     * @return 初始化后的 CEK 版本号（取最后一个成功 env 的版本）
     */
    private int initCekForEnvs(String namespace, Map<String, Integer> envDbMap) {
        int version = properties.getCek().getCurrentVersion();
        for (Map.Entry<String, Integer> entry : envDbMap.entrySet()) {
            String env = entry.getKey();
            try {
                CekManager cm = getCekManagerForNamespace(namespace, env);
                cm.initIfAbsent();
                version = cm.getCurrentVersion();
                log.info("CEK 初始化完成: namespace={}, env={}, version={}", namespace, env, version);
            } catch (Exception e) {
                log.warn("CEK 初始化失败: namespace={}, env={}, error={}", namespace, env, e.getMessage());
            }
        }
        return version;
    }

    /**
     * 根据 db + namespace + env 获取对应的 CekManager。
     * <p>
     * 每个 namespace 的 CEK 与业务配置存储在同一 Redis DB 中，
     * 不同 namespace 可能分布在不同 DB（如 mail-box:cek:1 在 DB5）。
     * 使用 {@link MultiDbCekStoreAdapter} 确保读取 CEK 时切换到正确的 DB。
     * <p>
     * 结果按 "db:namespace:env" 缓存，避免重复构建。
     *
     * @param db        CEK 所在的 Redis DB 编号
     * @param namespace 目标 namespace
     * @param env       目标环境（如 prod、staging），用于精确匹配 root.key 文件
     * @return 对应的 CekManager
     */
    private CekManager getCekManagerForNamespace(String namespace, String env) {
        String cacheKey = namespace + ":" + (env != null ? env : "");
        return cekManagerCache.computeIfAbsent(cacheKey, k -> {
            String rootKeyPath = properties.resolveRootKeyPath(namespace, env);
            RegistrationCekStore store = new RegistrationCekStore(redisTemplate, objectMapper, namespace, env);
            int detectedVersion = store.getMaxVersion();
            if (detectedVersion <= 0) {
                detectedVersion = properties.getCek().getCurrentVersion();
            }
            return new CekManager(store, namespace, detectedVersion, rootKeyPath);
        });
    }

    /**
     * 从完整 Redis key 中解析 namespace（第一段冒号前）。
     * 例如："mail-box:prod:jwt.secret" → "mail-box"
     */
    private String parseNsFromKey(String key) {
        if (key == null || !key.contains(":")) {
            return properties.getNamespace();
        }
        return key.substring(0, key.indexOf(':'));
    }

    /**
     * 将前端传入的配置 key 解析为完整 Redis key。
     * <p>
     * 为了让 namespace / env 对用户透明，管理端允许前端只传业务 shortKey，
     * 后端在拿到 namespace 后自动拼成 {@code namespace:shortKey}。
     * 若调用方本身已传完整 key（包含冒号），则原样返回，兼容旧调用方式。
     */
    private String resolveFullConfigKey(Map<String, Object> body) {
        String rawKey = parseRequiredString(body, "key");
        if (rawKey.contains(":")) {
            return rawKey;
        }
        String namespace = body.containsKey("namespace")
                ? String.valueOf(body.get("namespace")).trim()
                : properties.getNamespace();
        if (namespace == null || namespace.isEmpty()) {
            throw new IllegalArgumentException("namespace 不能为空");
        }
        return properties.buildKeyPrefix(namespace, body.containsKey("env") ? String.valueOf(body.get("env")).trim() : null)
                + rawKey;
    }

    /**
     * 根据 key 所在的 DB 编号反查对应的 env 名称。
     * <p>
     * key 格式固定为 {@code namespace:shortKey}，不含 env 段，靠 DB 编号反查 {@link ManagerProperties#resolveEnvByDb(int)}。
     *
     * @param key 完整 Redis key（未使用，保留参数以兼容调用方）
     * @param db  key 所在的 Redis DB 编号
     * @return 对应的 env 名称
     */
    @SuppressWarnings("PMD.UnusedFormalParameter")
    private String parseEnvFromKey(String key, int db) {
        return properties.resolveEnvByDb(db);
    }

    /**
     * 从配置值中提取实际密文，兼容历史数据中的嵌套 JSON 编码。
     * <p>
     * 正常情况：value 直接是密文（{@code v1:...}），原样返回。
     * 历史异常：value 被二次 JSON 编码（如 {@code {"value":"v1:..."}}），
     * 递归解析 ConfigMeta 直到取出真正的密文。
     *
     * @param value 从 ConfigMeta 中取出的 value 字段
     * @return 实际密文字符串，无法解析时返回原值
     */
    private String resolveCipherText(String value) {
        if (value == null) {
            return null;
        }
        String current = value;
        // 递归解包：最多 3 层，防止死循环
        for (int i = 0; i < 3; i++) {
            if (AesSecureTool.isCipherText(current)) {
                return current;
            }
            if (current.trim().startsWith("{")) {
                try {
                    ConfigMeta inner = ConfigMeta.parse(current);
                    if (inner != null && inner.getValue() != null
                            && !inner.getValue().equals(current)
                            && AesSecureTool.isCipherText(inner.getValue())) {
                        current = inner.getValue();
                        continue;
                    }
                } catch (Exception ignored) {}
            }
            break;
        }
        return current;
    }

    // ── 工具方法 ──────────────────────────────────────────────────────────────

    /**
     * 解析目标 DB 编号。
     * <p>
     * 若调用方已明确传入 {@code db}，则直接使用；
     * 否则按 namespace + env 从准入记录精确查找 {@code assignedDb}；
     * env 为 null 时取该 namespace 的第一条记录；
     * 若准入记录不存在或无 assignedDb，则回退到 DB0。
     *
     * @param db        调用方传入的 DB 编号（可为 null）
     * @param namespace 目标 namespace，用于查询准入记录
     * @param env       目标环境（可为 null，null 时取第一条）
     * @return 最终使用的 DB 编号
     */
    private int resolveTargetDb(Integer db, String namespace, String env) {
        if (db != null) {
            return db;
        }
        // 尝试从准入记录读取 assignedDb
        try {
            Map<String, Object> appInfo = appAdminService.getApp(namespace, env);
            if (appInfo != null && appInfo.containsKey("assignedDb")) {
                Object dbObj = appInfo.get("assignedDb");
                if (dbObj instanceof Number) {
                    return ((Number) dbObj).intValue();
                }
            }
        } catch (Exception e) {
            log.debug("从准入记录读取 assignedDb 失败，回退到 DB0: namespace={}, env={}, error={}", namespace, env, e.getMessage());
        }
        return 0;
    }

    private Map<String, Object> buildConfigView(int db, String fullKey, ConfigMeta meta) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("db", db);
        view.put("key", fullKey);
        if (meta != null) {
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

    private Map<String, Object> buildInstanceView(Map<String, Object> info) {
        Object hbObj = info.get("lastHeartbeat");
        long hbLong = hbObj != null ? Long.parseLong(String.valueOf(hbObj)) : 0L;
        boolean onlineFlag = Boolean.TRUE.equals(info.get("online"))
                || "true".equalsIgnoreCase(String.valueOf(info.get("online")));
        boolean heartbeatFresh = (System.currentTimeMillis() - hbLong) <= 90_000L;
        boolean instanceOnline = onlineFlag && heartbeatFresh;

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("instanceId",    info.getOrDefault("instanceId", ""));
        view.put("ip",            info.getOrDefault("ip", ""));
        view.put("lastHeartbeat", hbObj);
        view.put("online",        instanceOnline);
        return view;
    }

    private int parseDb(Object dbObj) {
        if (dbObj == null) {
            throw new IllegalArgumentException("db 不能为空");
        }
        try {
            int db = Integer.parseInt(String.valueOf(dbObj));
            if (db < 0 || db >= 16) {
                throw new IllegalArgumentException("db 取值范围为 0~15，当前值: " + db);
            }
            return db;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("db 必须为整数: " + dbObj);
        }
    }

    private String parseRequiredString(Map<String, Object> body, String field) {
        Object val = body.get(field);
        if (val == null || String.valueOf(val).trim().isEmpty()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        return String.valueOf(val).trim();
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
