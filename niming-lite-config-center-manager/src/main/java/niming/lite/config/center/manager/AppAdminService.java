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

/**
 * 应用准入管理服务。
 * <p>
 * 负责在 DB0（系统保留库）中维护应用准入记录（{@code config-center:app:{namespace}}），
 * 提供注册、查询、禁用/启用等操作，并在注册时执行唯一性校验。
 * <p>
 * <b>准入记录数据结构</b>（{@link AppRegistration}，存储在 DB0，不含 rootKeyContent）：
 * <pre>
 * {
 *   "prod":    { "assignedDb": 1, "status": "active", "createdAt": "...", "remark": "", "ceks": [...] },
 *   "staging": { "assignedDb": 3, "status": "active", "createdAt": "...", "remark": "", "ceks": [...] }
 * }
 * </pre>
 * 每个 env 作为顶层 key，值为 {@link EnvInfo}，各自有独立的 assignedDb、status、ceks 等。
 * namespace 从 Redis key 名推断，不冗余存储。读取时自动兼容旧格式并迁移。
 * <p>
 * <b>DB 分配规则</b>：每个 env 独立分配 DB，assignedDb 必须属于该 env 在 env-db-mapping 中的列表。
 * <p>
 * <b>root.key 存储规则</b>：注册时每个 env 对应一个本地文件 {@code {namespace}-{env}-root.key}，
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

        // ── 读取已有注册信息，按 env 做唯一性校验 ──
        AppRegistration existing = readRegistration(namespace);
        List<String> conflictEnvs = new ArrayList<>();
        for (String env : allowedEnvs) {
            EnvInfo info = (existing != null) ? existing.getEnv(env) : null;
            if (info != null && "active".equalsIgnoreCase(info.getStatus())) {
                conflictEnvs.add(env);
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

        // ── 构建 EnvInfo 并追加到 AppRegistration ──
        String now = Instant.now().toString();
        String remarkTrimmed = remark != null ? remark.trim() : "";
        AppRegistration reg = (existing != null) ? existing : new AppRegistration();
        for (String env : allowedEnvs) {
            int assignedDb = envDbMap.get(env);
            EnvInfo info = new EnvInfo(assignedDb, "active", now, remarkTrimmed);
            reg.putEnv(env, info);
        }
        try {
            writeRegistration(namespace, reg);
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
            AppRegistration reg = readRegistration(ns);
            if (reg == null) {
                continue;
            }
            EnvInfo info = reg.getEnv(envName);
            if (info == null || !"active".equalsIgnoreCase(info.getStatus())) {
                continue;
            }
            Integer db = info.getAssignedDb();
            if (db != null && occupancy.containsKey(db)) {
                occupancy.put(db, ns);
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

    // ── 底层：读取 / 写入注册信息 ────────────────────────────────────────────

    /**
     * 读取指定 namespace 的 AppRegistration（可能为 null）。
     * <p>
     * 自动兼容并迁移旧格式：
     * <ul>
     *   <li>旧数组格式 {@code [{env, assignedDb, ...}]} → 自动迁移</li>
     *   <li>旧单 Map 格式 {@code {assignedDb, allowedEnvs}} → 自动迁移</li>
     * </ul>
     */
    private AppRegistration readRegistration(String namespace) {
        String rawJson = systemRedisTemplate.opsForValue()
                .get(Constants.APP_REG_KEY_PREFIX + namespace);
        if (rawJson == null) {
            return null;
        }
        try {
            String trimmed = rawJson.trim();
            if (trimmed.startsWith("[")) {
                // 旧数组格式，自动迁移为 AppRegistration
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = objectMapper.readValue(trimmed, List.class);
                AppRegistration reg = new AppRegistration();
                for (Map<String, Object> e : list) {
                    String env = String.valueOf(e.get("env"));
                    EnvInfo info = buildEnvInfoFromMap(e);
                    reg.putEnv(env, info);
                }
                writeRegistration(namespace, reg);
                log.info("应用准入记录已自动迁移为 AppRegistration 格式: namespace={}", namespace);
                return reg;
            }
            // 尝试 AppRegistration 格式
            return objectMapper.readValue(trimmed, AppRegistration.class);
        } catch (Exception e) {
            // 兼容旧格式（单 Map 含 assignedDb + allowedEnvs）
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> old = objectMapper.readValue(rawJson.trim(), Map.class);
                AppRegistration reg = migrateOldSingleMap(old);
                writeRegistration(namespace, reg);
                log.info("旧格式准入记录已迁移为 AppRegistration 格式: namespace={}", namespace);
                return reg;
            } catch (Exception ex) {
                log.warn("解析应用准入记录失败: namespace={}, error={}", namespace, ex.getMessage());
                return null;
            }
        }
    }

    /**
     * 将旧格式（单 Map 含 assignedDb + allowedEnvs）迁移为 AppRegistration。
     * 旧格式中所有 env 共用同一个 assignedDb，迁移时每个 env 独立一条记录。
     */
    private AppRegistration migrateOldSingleMap(Map<String, Object> old) {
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
        AppRegistration reg = new AppRegistration();
        for (String env : envs) {
            reg.putEnv(env, new EnvInfo(assignedDb, status, createdAt, remark));
        }
        return reg;
    }

    /**
     * 将旧数组格式中的 env 条目 Map 转换为 EnvInfo 对象（迁移辅助，不含 CEK）。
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

    // ── 查询应用列表 ──────────────────────────────────────────────────────────

    /**
     * 查询所有已注册应用的准入信息。
     * 返回列表，每项代表一个 namespace 下的一个 env 条目，附加 namespace 和 keyFileStatus 字段。
     */
    public List<Map<String, Object>> listApps() {
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> keys = scanAppKeys();

        for (String key : keys) {
            String ns = key.startsWith(Constants.APP_REG_KEY_PREFIX) ? key.substring(Constants.APP_REG_KEY_PREFIX.length()) : key;
            AppRegistration reg = readRegistration(ns);
            if (reg == null) {
                continue;
            }
            for (Map.Entry<String, EnvInfo> e : reg.getEnvMap().entrySet()) {
                String env = e.getKey();
                EnvInfo info = e.getValue();
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("namespace", ns);
                view.put("env", env);
                view.put("assignedDb", info.getAssignedDb());
                view.put("status", info.getStatus());
                view.put("createdAt", info.getCreatedAt());
                view.put("remark", info.getRemark());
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
        AppRegistration reg = readRegistration(namespace);
        if (reg == null) {
            return null;
        }
        String matchedEnv = null;
        EnvInfo matchedInfo = null;
        if (env != null && !env.isEmpty()) {
            matchedInfo = reg.getEnv(env);
            matchedEnv = env;
        } else {
            // env 为空时取第一个
            for (Map.Entry<String, EnvInfo> e : reg.getEnvMap().entrySet()) {
                matchedEnv = e.getKey();
                matchedInfo = e.getValue();
                break;
            }
        }
        if (matchedInfo == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("namespace", namespace);
        result.put("env", matchedEnv);
        result.put("assignedDb", matchedInfo.getAssignedDb());
        result.put("status", matchedInfo.getStatus());
        result.put("createdAt", matchedInfo.getCreatedAt());
        result.put("remark", matchedInfo.getRemark());
        // 从本地文件读取 rootKeyContent
        if (!namespaceRootKeyDir.isEmpty() && matchedEnv != null && !matchedEnv.isEmpty()) {
            Path keyFile = Paths.get(namespaceRootKeyDir, namespace + "-" + matchedEnv + "-root.key");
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
        AppRegistration reg = readRegistration(namespace);
        if (reg == null || reg.isEmpty()) {
            return fail("应用 '" + namespace + "' 不存在");
        }
        boolean changed = false;
        if (env != null && !env.isEmpty()) {
            EnvInfo info = reg.getEnv(env);
            if (info != null) {
                info.setStatus(newStatus);
                changed = true;
            }
        } else {
            for (EnvInfo info : reg.getEnvMap().values()) {
                info.setStatus(newStatus);
                changed = true;
            }
        }
        if (!changed) {
            return fail("应用 '" + namespace + "' 中未找到 env='" + env + "' 的记录");
        }
        try {
            writeRegistration(namespace, reg);
            log.info("应用状态已变更: namespace={}, env={}, newStatus={}", namespace,
                    env != null ? env : "all", newStatus);
            notifyRegistryRefresh();
            return ok("应用 '" + namespace + "' 状态已变更为 " + newStatus, null);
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
        AppRegistration reg = readRegistration(namespace);
        if (reg == null || reg.isEmpty()) {
            return fail("应用 '" + namespace + "' 不存在");
        }

        List<String> toDelete = new ArrayList<>();
        for (Map.Entry<String, EnvInfo> e : reg.getEnvMap().entrySet()) {
            boolean envMatch = env == null || env.isEmpty() || env.equals(e.getKey());
            boolean isDisabled = "disabled".equalsIgnoreCase(e.getValue().getStatus());
            if (envMatch && isDisabled) {
                toDelete.add(e.getKey());
            }
        }

        if (toDelete.isEmpty()) {
            String envDesc = (env != null && !env.isEmpty()) ? " env='" + env + "'" : "";
            return fail("应用 '" + namespace + "'" + envDesc + " 下无 disabled 状态的记录可删除，"
                    + "仅允许删除已禁用的记录");
        }

        try {
            for (String envName : toDelete) {
                reg.getEnvMap().remove(envName);
            }
            if (reg.isEmpty()) {
                systemRedisTemplate.delete(Constants.APP_REG_KEY_PREFIX + namespace);
                log.info("应用准入记录已全部删除，Redis key 已移除: namespace={}", namespace);
            } else {
                writeRegistration(namespace, reg);
                log.info("应用准入记录已删除部分条目: namespace={}, deletedEnvs={}", namespace, toDelete);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("namespace",    namespace);
            data.put("deletedEnvs",  toDelete);
            data.put("remaining",    reg.getEnvMap().size());
            notifyRegistryRefresh();
            return ok("应用 '" + namespace + "' 已删除环境: " + toDelete, data);
        } catch (Exception e) {
            log.error("删除应用准入记录失败: namespace={}", namespace, e);
            return fail("删除准入记录失败: " + e.getMessage());
        }
    }

    // ── 批量删除 ──────────────────────────────────────────────────────────────

    /**
     * 批量删除应用准入记录。
     * <p>
     * 逐项调用 {@link #deleteApp}，汇总成功与失败结果。
     *
     * @param items 待删除条目列表，每项包含 {@code namespace}（必填）和 {@code env}（可选）
     * @return 批量操作结果
     */
    public Map<String, Object> batchDeleteApps(List<Map<String, String>> items) {
        if (items == null || items.isEmpty()) {
            return fail("批量删除列表不能为空");
        }
        List<Map<String, Object>> succeeded = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        for (Map<String, String> item : items) {
            String namespace = item.get("namespace");
            String env = item.get("env");
            Map<String, Object> result = deleteApp(namespace, env);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("namespace", namespace);
            entry.put("env", env);
            if (Boolean.TRUE.equals(result.get("success"))) {
                entry.put("deletedEnvs", result.get("data") instanceof Map
                        ? ((Map<?, ?>) result.get("data")).get("deletedEnvs") : null);
                succeeded.add(entry);
            } else {
                entry.put("reason", result.get("message"));
                failed.add(entry);
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("succeeded", succeeded);
        data.put("failed", failed);
        data.put("totalSuccess", succeeded.size());
        data.put("totalFailed", failed.size());
        String msg = "批量删除完成：成功 " + succeeded.size() + " 项";
        if (!failed.isEmpty()) {
            msg += "，失败 " + failed.size() + " 项";
        }
        return ok(msg, data);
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
