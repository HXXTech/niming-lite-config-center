package niming.lite.config.center.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import niming.lite.config.center.common.Constants;
import niming.lite.config.center.common.model.AppRegistration;
import niming.lite.config.center.common.model.EnvInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 应用准入管理服务。
 * <p>
 * 负责在 DB0（系统保留库）中维护应用准入记录（{@code config-center:app:{namespace}}），
 * 提供注册、查询、禁用/启用等操作，并在注册时执行唯一性校验。
 * <p>
 * <b>准入记录数据结构</b>（存储在 DB0，不含 rootKeyContent）：
 * <pre>
 * [
 *   { "env": "prod",    "assignedDb": 1, "status": "active", "createdAt": "2025-01-01T00:00:00Z", "remark": "" },
 *   { "env": "staging", "assignedDb": 3, "status": "active", "createdAt": "2025-01-02T00:00:00Z", "remark": "" }
 * ]
 * </pre>
 * 每个 env 独立一条记录，各自有独立的 assignedDb、status、createdAt、remark。
 * namespace 从 Redis key 名（{@code config-center:app:{namespace}}）推断，不冗余存储。
 * <p>
 * <b>兼容旧格式</b>：读取时若发现旧格式（单个 Map 含 assignedDb + allowedEnvs），
 * 自动迁移为新数组格式并回写 Redis。
 * <p>
 * <b>DB 分配规则</b>：每个 env 独立分配 DB，assignedDb 必须属于该 env 在 env-db-mapping 中的列表。
 * <p>
 * <b>root.key 存储规则</b>：注册时每个 env 对应一个本地文件，命名为
 * {@code {namespace}-{env}-root.key}，存放在 {@code namespaceRootKeyDir} 目录下。
 * rootKeyContent 不写入 Redis，仅落本地磁盘。
 * <p>
 * <b>唯一性规则</b>：同一 namespace 在同一 env 下不可重复注册（active 状态）。
 * @author sanyecao
 */
public class AppAdminService {

    private static final Logger log = LoggerFactory.getLogger(AppAdminService.class);

    private final StringRedisTemplate systemRedisTemplate;
    private final ObjectMapper objectMapper;
    /** namespace 根密钥文件存放目录，由 ManagerProperties.namespaceRootKeyDir 注入 */
    private final String namespaceRootKeyDir;
    /** 管理端配置属性，用于查询 env 的可用 DB 列表 */
    private final ManagerProperties managerProperties;
    /** namespace 注册表，注册/删除/启禁后触发刷新（setter 注入，避免循环依赖） */
    private volatile NamespaceRegistry namespaceRegistry;

    public AppAdminService(StringRedisTemplate systemRedisTemplate,
                           ObjectMapper objectMapper,
                           String namespaceRootKeyDir,
                           ManagerProperties managerProperties) {
        this.systemRedisTemplate = systemRedisTemplate;
        this.objectMapper = objectMapper;
        this.namespaceRootKeyDir = (namespaceRootKeyDir != null) ? namespaceRootKeyDir.trim() : "";
        this.managerProperties = managerProperties;
    }

    /**
     * 设置 NamespaceRegistry 引用（由 RedisConfig 在 Bean 初始化后调用）。
     * 使用 setter 注入而非构造器注入，避免 AppAdminService ↔ NamespaceRegistry 循环依赖。
     */
    public void setNamespaceRegistry(NamespaceRegistry namespaceRegistry) {
        this.namespaceRegistry = namespaceRegistry;
    }

    // ── 注册应用 ──────────────────────────────────────────────────────────────

    /**
     * 注册新应用（粘贴模式）：接收 Base64 文本形式的根密钥，校验后写盘。
     *
     * @param namespace      应用命名空间（唯一标识）
     * @param assignedDb     调用方从 env 可用 DB 列表中选定的 DB 编号
     * @param allowedEnvs    允许接入的环境列表
     * @param rootKeyContent 根密钥内容（Base64 编码的 32 字节原始密钥）
     * @param remark         备注说明（可为空）
     * @return 注册结果，data 中含 savedKeyFiles（各 env 对应的文件路径列表）
     */
    public Map<String, Object> registerApp(String namespace, Map<String, Integer> envDbMap,
                                           String rootKeyContent, String remark) {
        // ── 参数校验 ──
        if (namespace == null || namespace.trim().isEmpty()) {
            return fail("namespace 不能为空");
        }
        namespace = namespace.trim();
        if (envDbMap == null || envDbMap.isEmpty()) {
            return fail("envDbMap 不能为空，至少需要指定一个环境");
        }
        for (Map.Entry<String, Integer> e : envDbMap.entrySet()) {
            if (e.getValue() == null || e.getValue() == 0) {
                return fail("env='" + e.getKey() + "' 的 assignedDb 不能为 0，DB0 为系统保留库");
            }
        }
        if (rootKeyContent == null || rootKeyContent.trim().isEmpty()) {
            return fail("rootKeyContent 不能为空，请提供 Base64 编码的 32 字节根密钥");
        }
        rootKeyContent = rootKeyContent.trim();

        // 校验 rootKeyContent 是合法的 Base64 且解码后为 32 字节，解码结果直接写盘
        byte[] rawKeyBytes;
        try {
            rawKeyBytes = Base64.getDecoder().decode(rootKeyContent);
            if (rawKeyBytes.length != 32) {
                return fail("rootKeyContent 解码后长度为 " + rawKeyBytes.length + " 字节，根密钥必须为 32 字节");
            }
        } catch (IllegalArgumentException e) {
            return fail("rootKeyContent 不是合法的 Base64 编码: " + e.getMessage());
        }

        return doRegisterApp(namespace, envDbMap, rawKeyBytes, remark);
    }

    /**
     * 注册新应用（文件上传模式）：直接接收原始文件字节写盘，兼容 Base64 文本和原始 32 字节二进制两种格式。
     *
     * @param namespace    应用命名空间
     * @param assignedDb   调用方从 env 可用 DB 列表中选定的 DB 编号
     * @param allowedEnvs  允许接入的环境列表
     * @param keyFileBytes 上传的 root.key 文件原始字节
     * @param remark       备注说明
     */
    public Map<String, Object> registerAppWithFileBytes(String namespace, Map<String, Integer> envDbMap,
                                                        byte[] keyFileBytes, String remark) {
        // ── 参数校验 ──
        if (namespace == null || namespace.trim().isEmpty()) {
            return fail("namespace 不能为空");
        }
        namespace = namespace.trim();
        if (envDbMap == null || envDbMap.isEmpty()) {
            return fail("envDbMap 不能为空，至少需要指定一个环境");
        }
        for (Map.Entry<String, Integer> e : envDbMap.entrySet()) {
            if (e.getValue() == null || e.getValue() == 0) {
                return fail("env='" + e.getKey() + "' 的 assignedDb 不能为 0，DB0 为系统保留库");
            }
        }
        if (keyFileBytes == null || keyFileBytes.length == 0) {
            return fail("root.key 文件内容不能为空");
        }

        // 校验文件内容有效性（原始 32 字节 或 Base64 解码后 32 字节），统一转为原始 32 字节写盘
        byte[] rawKeyBytes = tryDecodeKeyBytes(keyFileBytes);
        if (rawKeyBytes == null) {
            return fail("root.key 文件内容无效：既不是合法的 Base64 编码（解码后 32 字节），也不是原始 32 字节二进制");
        }

        return doRegisterApp(namespace, envDbMap, rawKeyBytes, remark);
    }

    /**
     * 为单个 env 自动分配 DB。
     * <p>
     * 策略：取该 env 对应的 DB 列表，用 namespace 的 MD5 最后一字节低 4 位对列表长度取模，
     * 确定首选 DB；若首选 DB 已被占用则顺序轮转；全部占用则按取模直接分配。
     *
     * @param namespace 应用命名空间
     * @param env       目标环境
     * @return 分配的 DB 编号，-1 表示该 env 无可用 DB 配置
     */
    public int autoAssignDbForEnv(String namespace, String env) {
        if (env == null || env.trim().isEmpty()) {
            return -1;
        }
        List<Integer> dbs = managerProperties.getDbsForEnv(env.trim());
        if (dbs.isEmpty()) {
            return -1;
        }

        // MD5 最后一字节低 4 位 → 0~15，对 DB 列表长度取模
        int modIndex = 0;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(namespace.getBytes(StandardCharsets.UTF_8));
            int lastNibble = digest[digest.length - 1] & 0x0F;
            modIndex = lastNibble % dbs.size();
        } catch (Exception ignored) {
            modIndex = Math.abs(namespace.hashCode()) % dbs.size();
        }

        // 查询当前 DB 占用情况，优先选空闲 DB
        Map<Integer, String> occupancy = getDbOccupancyForEnv(env.trim());
        for (int i = 0; i < dbs.size(); i++) {
            int idx = (modIndex + i) % dbs.size();
            int db = dbs.get(idx);
            if (occupancy.get(db) == null) {
                // 空闲，直接返回
                return db;
            }
        }
        // 全部占用：按 MD5 取模分配（同一 DB 允许多个应用共存）
        return dbs.get(modIndex);
    }

    /**
     * 为每个 env 独立自动分配 DB，返回 env → assignedDb 的有序映射。
     * <p>
     * 若某个 env 在 env-db-mapping 中无可用 DB 配置，则该 env 对应值为 -1。
     *
     * @param namespace   应用命名空间
     * @param allowedEnvs 允许的环境列表
     * @return 有序 Map：key 为 env，value 为分配的 DB 编号（-1 表示无配置）
     */
    public Map<String, Integer> autoAssignDbPerEnv(String namespace, List<String> allowedEnvs) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (allowedEnvs == null) {
            return result;
        }
        for (String env : allowedEnvs) {
            result.put(env, autoAssignDbForEnv(namespace, env));
        }
        return result;
    }

    /**
     * 兼容旧调用：取第一个 env 分配 DB。
     *
     * @deprecated 多 env 场景请改用 {@link #autoAssignDbPerEnv}
     */
    @Deprecated
    public int autoAssignDb(String namespace, List<String> allowedEnvs) {
        if (allowedEnvs == null || allowedEnvs.isEmpty()) {
            return -1;
        }
        return autoAssignDbForEnv(namespace, allowedEnvs.get(0));
    }

    /**
     * 注册核心逻辑（DB 归属校验 + 唯一性校验 + 写盘 + 写 Redis）。
     * <p>
     * 每个 env 独立一条记录，各自有独立的 assignedDb（由 envDbMap 提供）。
     * 若该 namespace 已有 active 的同名 env 条目，则拒绝注册。
     *
     * @param envDbMap key=env, value=该 env 分配的 DB 编号
     * @param keyBytes 待写入磁盘的字节
     */
    private Map<String, Object> doRegisterApp(String namespace, Map<String, Integer> envDbMap,
                                              byte[] keyBytes, String remark) {
        if (namespaceRootKeyDir.isEmpty()) {
            return fail("管理端未配置 namespace-root-key-dir，无法保存 root.key 文件。"
                    + "请在 application.yml 中设置 niming.lite.config.center.namespace-root-key-dir");
        }

        List<String> allowedEnvs = new ArrayList<>(envDbMap.keySet());

        // ── DB 归属校验：每个 env 的 assignedDb 必须属于该 env 在 env-db-mapping 中的列表 ──
        Map<String, List<Integer>> envDbMapping = managerProperties.getEnvDbMapping();
        if (envDbMapping != null && !envDbMapping.isEmpty()) {
            for (Map.Entry<String, Integer> entry : envDbMap.entrySet()) {
                String env = entry.getKey();
                int db = entry.getValue();
                List<Integer> validDbs = envDbMapping.get(env);
                if (validDbs == null || !validDbs.contains(db)) {
                    return fail("env='" + env + "' 的 assignedDb=" + db
                            + " 不在该 env 的可用 DB 列表 " + (validDbs != null ? validDbs : "[]")
                            + " 中，请重新分配。");
                }
            }
        }

        // ── 读取已有条目，按 env 做唯一性校验 ──
        List<Map<String, Object>> existingEntries = readEnvEntries(namespace);
        List<String> conflictEnvs = new ArrayList<>();
        for (String env : allowedEnvs) {
            for (Map<String, Object> e : existingEntries) {
                if (env.equalsIgnoreCase(String.valueOf(e.get("env")))
                        && "active".equalsIgnoreCase(String.valueOf(e.getOrDefault("status", "active")))) {
                    conflictEnvs.add(env);
                    break;
                }
            }
        }
        if (!conflictEnvs.isEmpty()) {
            return fail("注册失败：应用 '" + namespace + "' 在以下环境中已存在 active 记录: "
                    + conflictEnvs + "。如需修改，请先禁用该 env 的记录后重新注册。");
        }

        // ── 写本地 root.key 文件 ──
        List<String> savedFiles;
        try {
            savedFiles = writeRootKeyFileBytes(namespace, allowedEnvs, keyBytes);
        } catch (Exception e) {
            log.error("写入 root.key 文件失败: namespace={}", namespace, e);
            return fail("写入 root.key 文件失败: " + e.getMessage());
        }

        // ── 构建新条目并追加写入 Redis ──
        String now = Instant.now().toString();
        String remarkTrimmed = remark != null ? remark.trim() : "";
        List<Map<String, Object>> updatedEntries = new ArrayList<>(existingEntries);
        for (String env : allowedEnvs) {
            int assignedDb = envDbMap.get(env);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("env",        env);
            entry.put("assignedDb", assignedDb);
            entry.put("status",     "active");
            entry.put("createdAt",  now);
            entry.put("remark",     remarkTrimmed);
            updatedEntries.add(entry);
        }
        try {
            writeEnvEntries(namespace, updatedEntries);
            log.info("应用准入记录已写入: namespace={}, envDbMap={}, keyFiles={}",
                    namespace, envDbMap, savedFiles);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("namespace",    namespace);
            data.put("envDbMap",     envDbMap);
            data.put("addedEnvs",    allowedEnvs);
            data.put("savedKeyFiles", savedFiles);
            notifyRegistryRefresh();
            return ok("应用 '" + namespace + "' 注册成功，已添加环境: " + allowedEnvs, data);
        } catch (Exception e) {
            log.error("写入应用准入记录失败: namespace={}", namespace, e);
            return fail("写入准入记录失败: " + e.getMessage());
        }
    }

    /**
     * 查询指定 env 下各 DB 的占用情况。
     * 返回 Map：key 为 DB 编号，value 为占用该 DB 的 namespace（未占用则为 null）。
     *
     * @param envName 目标环境名
     * @return DB 占用情况 Map
     */
    public Map<Integer, String> getDbOccupancyForEnv(String envName) {
        List<Integer> dbs = managerProperties.getDbsForEnv(envName);
        Map<Integer, String> occupancy = new LinkedHashMap<>();
        for (Integer db : dbs) {
            // 默认未占用
            occupancy.put(db, null);
        }
        if (occupancy.isEmpty()) {
            return occupancy;
        }

        Set<String> keys = scanAppKeys();
        for (String key : keys) {
            String ns = key.startsWith(Constants.APP_REG_KEY_PREFIX) ? key.substring(Constants.APP_REG_KEY_PREFIX.length()) : key;
            List<Map<String, Object>> entries = readEnvEntries(ns);
            for (Map<String, Object> entry : entries) {
                String entryEnv = String.valueOf(entry.getOrDefault("env", ""));
                if (!envName.equalsIgnoreCase(entryEnv)) {
                    continue;
                }
                String status = String.valueOf(entry.getOrDefault("status", "active"));
                if (!"active".equalsIgnoreCase(status)) {
                    continue;
                }
                Object dbObj = entry.get("assignedDb");
                if (dbObj == null) {
                    continue;
                }
                int db = Integer.parseInt(String.valueOf(dbObj));
                if (occupancy.containsKey(db)) {
                    occupancy.put(db, ns);
                }
            }
        }
        return occupancy;
    }

    /**
     * 将原始字节直接写入本地文件，每个 env 对应一个文件。
     * 文件命名：{@code {namespaceRootKeyDir}/{namespace}-{env}-root.key}
     *
     * @return 已写入的文件绝对路径列表
     */
    private List<String> writeRootKeyFileBytes(String namespace, List<String> envs, byte[] keyBytes)
            throws IOException {
        Path dir = Paths.get(namespaceRootKeyDir);
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
        }
        List<String> savedFiles = new ArrayList<>();
        for (String env : envs) {
            String fileName = namespace + "-" + env + "-root.key";
            Path filePath = dir.resolve(fileName);
            Files.write(filePath, keyBytes,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
            savedFiles.add(filePath.toAbsolutePath().toString());
            log.info("root.key 文件已写入: {}", filePath.toAbsolutePath());
        }
        return savedFiles;
    }

    /**
     * 尝试将文件字节解析为有效的根密钥：
     * 1. 若字节本身就是 32 字节 → 直接返回
     * 2. 若字节是 Base64 文本且解码后为 32 字节 → 返回解码结果
     * 3. 否则返回 null（无效）
     */
    private byte[] tryDecodeKeyBytes(byte[] fileBytes) {
        if (fileBytes.length == 32) {
            return fileBytes;
        }
        try {
            // 去掉可能的换行/空白后尝试 Base64 解码
            String text = new String(fileBytes, StandardCharsets.UTF_8).trim();
            byte[] decoded = Base64.getDecoder().decode(text);
            if (decoded.length == 32) {
                return decoded;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ── 底层：SCAN 应用准入 Key ────────────────────────────────────────────

    /**
     * 扫描 DB0 中所有应用准入记录的 Key（{@code config-center:app:*}）。
     * <p>
     * 使用 {@code redisTemplate.execute(RedisCallback)} 执行 SCAN，
     * 由 Spring 统一管理连接的获取与归还，避免直接调用 {@code getConnection()} 造成连接泄漏。
     * SCAN 游标在 try-with-resources 中关闭，保证异常时也能正确释放。
     * <p>
     * 若 SCAN 失败则降级为 {@code KEYS} 命令（仅用于 DB0 少量 key 的管理场景，可接受）。
     *
     * @return 所有匹配的 Redis Key 集合
     */
    private Set<String> scanAppKeys() {
        Set<String> keys = new HashSet<>();
        try {
            systemRedisTemplate.execute(
                    (org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
                        org.springframework.data.redis.core.ScanOptions options =
                                org.springframework.data.redis.core.ScanOptions.scanOptions()
                                        .match(Constants.APP_REG_KEY_PREFIX + "*")
                                        .count(100)
                                        .build();
                        try (org.springframework.data.redis.core.Cursor<byte[]> cursor =
                                     connection.scan(options)) {
                            while (cursor.hasNext()) {
                                keys.add(new String(cursor.next()));
                            }
                        } catch (Exception e) {
                            throw new RuntimeException("SCAN 应用准入记录失败: " + e.getMessage(), e);
                        }
                        return null;
                    });
        } catch (Exception e) {
            log.warn("SCAN 应用准入记录失败，降级为 keys 命令: {}", e.getMessage());
            Set<String> fallback = systemRedisTemplate.keys(Constants.APP_REG_KEY_PREFIX + "*");
            if (fallback != null) {
                keys.addAll(fallback);
            }
        }
        return keys;
    }

    // ── 底层：读取 / 写入 env 条目数组 ──────────────────────────────────────

    /**
     * 从 Redis 读取指定 namespace 的 env 条目列表，并自动迁移旧格式。
     * <p>
     * 新格式使用 {@link AppRegistration} 模型（env-keyed 对象）。<br>
     * 旧数组格式 ({@code [{env, assignedDb, ...}]}) 自动迁移。<br>
     * 旧单 Map 格式 ({@code {assignedDb, allowedEnvs}}) 自动迁移。
     *
     * @return env 条目列表（可能为空），每项为 Map；不存在时返回空列表
     */
    public List<Map<String, Object>> readEnvEntries(String namespace) {
        String appKey = Constants.APP_REG_KEY_PREFIX + namespace;
        String rawJson = systemRedisTemplate.opsForValue().get(appKey);
        if (rawJson == null) {
            return new ArrayList<>();
        }
        try {
            rawJson = rawJson.trim();
            if (rawJson.startsWith("[")) {
                // 旧数组格式，自动迁移为 AppRegistration
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = objectMapper.readValue(rawJson, List.class);
                AppRegistration reg = new AppRegistration();
                for (Map<String, Object> e : list) {
                    String env = String.valueOf(e.get("env"));
                    EnvInfo info = buildEnvInfoFromMap(e);
                    reg.putEnv(env, info);
                }
                writeRegistration(namespace, reg);
                log.info("应用准入记录已自动迁移为 AppRegistration 格式: namespace={}", namespace);
                return buildEntryList(reg);
            }
            // AppRegistration 格式
            AppRegistration reg = objectMapper.readValue(rawJson, AppRegistration.class);
            if (reg == null) {
                return new ArrayList<>();
            }
            return buildEntryList(reg);
        } catch (Exception e) {
            // 兼容旧格式（单 Map）
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> old = objectMapper.readValue(rawJson, Map.class);
                List<Map<String, Object>> migrated = migrateOldFormat(namespace, old);
                AppRegistration reg = new AppRegistration();
                for (Map<String, Object> entry : migrated) {
                    String env = String.valueOf(entry.get("env"));
                    EnvInfo info = buildEnvInfoFromMap(entry);
                    reg.putEnv(env, info);
                }
                writeRegistration(namespace, reg);
                log.info("旧格式准入记录已迁移为 AppRegistration 格式: namespace={}", namespace);
                return migrated;
            } catch (Exception ex) {
                log.warn("解析应用准入记录失败: namespace={}, error={}", namespace, ex.getMessage());
                return new ArrayList<>();
            }
        }
    }

    /**
     * 将 env 条目 Map 转换为 EnvInfo 对象（不含 CEK）。
     */
    private EnvInfo buildEnvInfoFromMap(Map<String, Object> entry) {
        Integer assignedDb = entry.get("assignedDb") != null
                ? Integer.parseInt(String.valueOf(entry.get("assignedDb"))) : null;
        String status = String.valueOf(entry.getOrDefault("status", "active"));
        String createdAt = String.valueOf(entry.getOrDefault("createdAt", ""));
        String remark = String.valueOf(entry.getOrDefault("remark", ""));
        return new EnvInfo(assignedDb, status, createdAt, remark);
    }

    /**
     * 将旧格式（单 Map 含 assignedDb + allowedEnvs）迁移为新格式（env 条目数组）。
     * 旧格式中所有 env 共用同一个 assignedDb，迁移时每个 env 独立一条记录。
     */
    private List<Map<String, Object>> migrateOldFormat(String namespace, Map<String, Object> old) {
        List<Map<String, Object>> result = new ArrayList<>();
        Object dbObj = old.get("assignedDb");
        int assignedDb = dbObj != null ? Integer.parseInt(String.valueOf(dbObj)) : 0;
        String status = String.valueOf(old.getOrDefault("status", "active"));
        String createdAt = String.valueOf(old.getOrDefault("createdAt", Instant.now().toString()));
        String remark = String.valueOf(old.getOrDefault("remark", ""));
        Object envsObj = old.get("allowedEnvs");
        List<String> envs = new ArrayList<>();
        if (envsObj instanceof List) {
            for (Object o : (List<?>) envsObj) {
                envs.add(String.valueOf(o));
            }
        }
        if (envs.isEmpty()) {
            String inferredEnv = managerProperties.resolveEnvByDb(assignedDb);
            if (inferredEnv != null && !inferredEnv.isEmpty()) {
                envs.add(inferredEnv);
            }
        }
        for (String env : envs) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("env", env);
            entry.put("assignedDb", assignedDb);
            entry.put("status", status);
            entry.put("createdAt", createdAt);
            entry.put("remark", remark);
            result.add(entry);
        }
        log.info("旧格式迁移: namespace={}, assignedDb={}, envs={}", namespace, assignedDb, envs);
        return result;
    }

    /**
     * 将 AppRegistration 转换为 env 条目 Map 列表。
     */
    private List<Map<String, Object>> buildEntryList(AppRegistration reg) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, EnvInfo> e : reg.getEnvMap().entrySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("env", e.getKey());
            EnvInfo info = e.getValue();
            entry.put("assignedDb", info.getAssignedDb());
            entry.put("status", info.getStatus());
            entry.put("createdAt", info.getCreatedAt());
            entry.put("remark", info.getRemark());
            result.add(entry);
        }
        return result;
    }

    /**
     * 读取指定 namespace 的 AppRegistration（可能为 null）。
     */
    private AppRegistration readRegistration(String namespace) {
        String rawJson = systemRedisTemplate.opsForValue()
                .get(Constants.APP_REG_KEY_PREFIX + namespace);
        if (rawJson == null) {
            return null;
        }
        try {
            return objectMapper.readValue(rawJson.trim(), AppRegistration.class);
        } catch (Exception e) {
            log.warn("读取注册信息失败: namespace={}", namespace, e);
            return null;
        }
    }

    /**
     * 将 AppRegistration 写入 Redis。
     */
    private void writeRegistration(String namespace, AppRegistration reg) {
        try {
            systemRedisTemplate.opsForValue().set(
                    Constants.APP_REG_KEY_PREFIX + namespace,
                    objectMapper.writeValueAsString(reg));
        } catch (Exception e) {
            throw new RuntimeException("写入应用准入记录失败: " + e.getMessage(), e);
        }
    }

    /**
     * 将 env 条目列表写入 Redis，保留已有 CEK。
     */
    private void writeEnvEntries(String namespace, List<Map<String, Object>> entries) {
        try {
            // 先读已有 registration 保留 ceks
            AppRegistration reg = readRegistration(namespace);
            if (reg == null) {
                reg = new AppRegistration();
            }
            // 用 entries 更新 reg，保留已有 ceks
            for (Map<String, Object> entry : entries) {
                String env = String.valueOf(entry.get("env"));
                EnvInfo existing = reg.getEnv(env);
                EnvInfo info = buildEnvInfoFromMap(entry);
                if (existing != null && existing.getCeks() != null && !existing.getCeks().isEmpty()) {
                    info.setCeks(existing.getCeks());
                }
                reg.putEnv(env, info);
            }
            // 清理不在 entries 中的 env
            Set<String> newEnvNames = entries.stream()
                    .map(e -> String.valueOf(e.get("env"))).collect(Collectors.toSet());
            for (String envName : new ArrayList<>(reg.getEnvNames())) {
                if (!newEnvNames.contains(envName)) {
                    reg.getEnvMap().remove(envName);
                }
            }
            writeRegistration(namespace, reg);
        } catch (Exception e) {
            throw new RuntimeException("写入应用准入记录失败: " + e.getMessage(), e);
        }
    }

    // ── 查询应用列表 ──────────────────────────────────────────────────────────

    /**
     * 查询所有已注册应用的准入信息。
     * 返回列表，每项代表一个 namespace 下的一个 env 条目，附加 namespace 和 keyFileStatus 字段。
     */
    public List<Map<String, Object>> listApps() {
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> keys = scanAppKeys();

        for (String key : keys) {
            // 从 key 名推断 namespace
            String ns = key.startsWith(Constants.APP_REG_KEY_PREFIX) ? key.substring(Constants.APP_REG_KEY_PREFIX.length()) : key;
            List<Map<String, Object>> entries = readEnvEntries(ns);
            for (Map<String, Object> entry : entries) {
                Map<String, Object> view = new LinkedHashMap<>(entry);
                view.put("namespace", ns);
                String env = String.valueOf(entry.getOrDefault("env", ""));
                // 检查本地 root.key 文件是否存在
                boolean hasFile = false;
                if (!namespaceRootKeyDir.isEmpty() && !ns.isEmpty() && !env.isEmpty()) {
                    hasFile = Files.exists(Paths.get(namespaceRootKeyDir, ns + "-" + env + "-root.key"));
                }
                view.put("hasRootKey", hasFile);
                result.add(view);
            }
        }

        result.sort(Comparator
                .comparing((Map<String, Object> m) -> String.valueOf(m.getOrDefault("namespace", "")))
                .thenComparing(m -> String.valueOf(m.getOrDefault("env", ""))));
        return result;
    }

    // ── 查询单个应用 ──────────────────────────────────────────────────────────

    /**
     * 查询指定 namespace + env 的准入条目，并从本地文件读取 rootKeyContent。
     * 供 Starter 准入校验及 ConfigController 使用。
     *
     * @return 准入条目（含 namespace/rootKeyContent），不存在时返回 null
     */
    public Map<String, Object> getApp(String namespace, String env) {
        List<Map<String, Object>> entries = readEnvEntries(namespace);
        Map<String, Object> matched = null;
        for (Map<String, Object> e : entries) {
            if (env == null || env.isEmpty() || env.equals(String.valueOf(e.get("env")))) {
                matched = e;
                break;
            }
        }
        if (matched == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>(matched);
        result.put("namespace", namespace);
        // 从本地文件读取 rootKeyContent
        String targetEnv = String.valueOf(matched.getOrDefault("env", ""));
        if (!namespaceRootKeyDir.isEmpty() && !targetEnv.isEmpty()) {
            Path keyFile = Paths.get(namespaceRootKeyDir, namespace + "-" + targetEnv + "-root.key");
            if (Files.exists(keyFile)) {
                try {
                    String content = new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim();
                    result.put("rootKeyContent", content);
                    result.put("rootKeyFile", keyFile.toAbsolutePath().toString());
                } catch (Exception ex) {
                    log.warn("读取 root.key 文件失败: {}", keyFile, ex);
                }
            }
        }
        return result;
    }

    /**
     * 查询指定 namespace 的第一条准入记录（不含 rootKeyContent）。兼容旧调用方。
     */
    public Map<String, Object> getApp(String namespace) {
        return getApp(namespace, null);
    }

    // ── 禁用 / 启用应用 ───────────────────────────────────────────────────────

    /** 禁用指定 namespace 下所有 env 的记录 */
    public Map<String, Object> disableApp(String namespace) {
        return setEnvStatus(namespace, null, "disabled");
    }

    /** 启用指定 namespace 下所有 env 的记录 */
    public Map<String, Object> enableApp(String namespace) {
        return setEnvStatus(namespace, null, "active");
    }

    /**
     * 变更指定 namespace（可选指定 env）的状态。
     * env 为 null 时变更该 namespace 下所有条目。
     */
    public Map<String, Object> setEnvStatus(String namespace, String env, String newStatus) {
        List<Map<String, Object>> entries = readEnvEntries(namespace);
        if (entries.isEmpty()) {
            return fail("应用 '" + namespace + "' 不存在");
        }
        boolean changed = false;
        for (Map<String, Object> entry : entries) {
            if (env == null || env.isEmpty() || env.equals(String.valueOf(entry.get("env")))) {
                entry.put("status", newStatus);
                changed = true;
            }
        }
        if (!changed) {
            return fail("应用 '" + namespace + "' 中未找到 env='" + env + "' 的记录");
        }
        try {
            writeEnvEntries(namespace, entries);
            log.info("应用状态已变更: namespace={}, env={}, newStatus={}", namespace,
                    env != null ? env : "all", newStatus);
            notifyRegistryRefresh();
            return ok("应用 '" + namespace + "' 状态已变更为 " + newStatus, entries);
        } catch (Exception e) {
            return fail("变更应用状态失败: " + e.getMessage());
        }
    }

    // ── 删除应用 ──────────────────────────────────────────────────────────────

    /**
     * 删除指定 namespace 下指定 env 的准入记录（仅允许删除 disabled 状态的条目）。
     * <p>
     * 若 env 为 null 或空，则删除该 namespace 下所有 disabled 条目；
     * 若删除后该 namespace 下已无任何条目，则同时删除 Redis key。
     *
     * @param namespace 目标 namespace
     * @param env       目标环境（可为 null，null 时删除所有 disabled 条目）
     * @return 操作结果
     */
    public Map<String, Object> deleteApp(String namespace, String env) {
        List<Map<String, Object>> entries = readEnvEntries(namespace);
        if (entries.isEmpty()) {
            return fail("应用 '" + namespace + "' 不存在");
        }

        List<Map<String, Object>> toDelete = new ArrayList<>();
        for (Map<String, Object> entry : entries) {
            boolean envMatch = env == null || env.isEmpty()
                    || env.equals(String.valueOf(entry.get("env")));
            boolean isDisabled = "disabled".equalsIgnoreCase(
                    String.valueOf(entry.getOrDefault("status", "")));
            if (envMatch && isDisabled) {
                toDelete.add(entry);
            }
        }

        if (toDelete.isEmpty()) {
            String envDesc = (env != null && !env.isEmpty()) ? " env='" + env + "'" : "";
            return fail("应用 '" + namespace + "'" + envDesc + " 下无 disabled 状态的记录可删除，"
                    + "仅允许删除已禁用的记录");
        }

        List<Map<String, Object>> remaining = new ArrayList<>(entries);
        remaining.removeAll(toDelete);

        try {
            if (remaining.isEmpty()) {
                // 所有条目均已删除，直接删除 Redis key
                systemRedisTemplate.delete(Constants.APP_REG_KEY_PREFIX + namespace);
                log.info("应用准入记录已全部删除，Redis key 已移除: namespace={}", namespace);
            } else {
                writeEnvEntries(namespace, remaining);
                log.info("应用准入记录已删除部分条目: namespace={}, deletedEnvs={}",
                        namespace, toDelete.stream()
                                .map(m -> String.valueOf(m.get("env")))
                                .collect(java.util.stream.Collectors.toList()));
            }
            List<String> deletedEnvs = toDelete.stream()
                    .map(m -> String.valueOf(m.get("env")))
                    .collect(java.util.stream.Collectors.toList());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("namespace",    namespace);
            data.put("deletedEnvs",  deletedEnvs);
            data.put("remaining",    remaining.size());
            notifyRegistryRefresh();
            return ok("应用 '" + namespace + "' 已删除环境: " + deletedEnvs, data);
        } catch (Exception e) {
            log.error("删除应用准入记录失败: namespace={}", namespace, e);
            return fail("删除准入记录失败: " + e.getMessage());
        }
    }

    // ── 工具方法 ──────────────────────────────────────────────────────────────

    /** 通知 NamespaceRegistry 刷新映射（注册/删除/启禁成功后调用） */
    private void notifyRegistryRefresh() {
        if (namespaceRegistry != null) {
            try {
                namespaceRegistry.refresh();
            } catch (Exception e) {
                log.warn("NamespaceRegistry 刷新失败: {}", e.getMessage());
            }
        }
    }

    private Map<String, Object> ok(String message, Object data) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("message", message);
        resp.put("data", data);
        return resp;
    }

    private Map<String, Object> fail(String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", false);
        resp.put("message", message);
        return resp;
    }
}
