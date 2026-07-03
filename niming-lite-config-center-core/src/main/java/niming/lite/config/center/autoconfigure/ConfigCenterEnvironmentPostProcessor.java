package niming.lite.config.center.autoconfigure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import niming.lite.config.center.annotation.EagerValue;
import niming.lite.config.center.common.ConfigMeta;
import niming.lite.config.center.common.Constants;
import niming.lite.config.center.security.AesSecureTool;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 优先配置加载处理器。
 * <p>
 * 在 Spring {@code prepareEnvironment()} 阶段（Bean 初始化之前）执行，
 * 扫描 classpath 中所有标注了 {@link EagerValue} 的字段，
 * 同步从 Redis（或本地缓存）拉取对应配置，注册到 Spring {@code Environment}。
 *
 * @author sanyecao
 */
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class ConfigCenterEnvironmentPostProcessor implements EnvironmentPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(ConfigCenterEnvironmentPostProcessor.class);

    public static final String PROPERTY_SOURCE_NAME = "configCenterEagerProperties";

    private static final int DEFAULT_EAGER_TIMEOUT_MS = 5000;

    private static final String FALSE_STRING = "false";
    private static final String SYSTEM_ENVIRONMENT = "systemEnvironment";
    private static final String PROTOCOL_NESTED = "nested";
    private static final String PROTOCOL_NESTED_COLON = "nested:";
    private static final String RESP_OK_PREFIX = "+";
    private static final String RESP_ERR_PREFIX = "-";
    private static final String RESP_BULK_PREFIX = "$";
    private static final String RESP_NIL = "$-1";
    private static final String JSON_ARRAY_START = "[";
    private static final String JSON_OBJECT_START = "{";
    private static final String STAR = "*";
    private static final String CRLF = "\r\n";

    /** 负号字符，用于解析 JSON 负数 */
    private static final char CHAR_MINUS = '-';
    private static final String RESP_GET_ERROR_PREFIX = "Redis GET 错误: ";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                       SpringApplication application) {
        String enabled = environment.getProperty("niming.lite.config.center.enabled", "true");
        if (FALSE_STRING.equalsIgnoreCase(enabled)) {
            log.debug("配置中心已禁用，跳过 EagerValue 优先加载");
            return;
        }

        EagerLoadConfig cfg = EagerLoadConfig.from(environment);
        if (cfg.namespace == null || cfg.namespace.trim().isEmpty()
                || "null".equalsIgnoreCase(cfg.namespace.trim())) {
            log.debug("niming.lite.config.center.namespace 未配置，跳过 EagerValue 优先加载");
            return;
        }

        Set<EagerKeyMeta> eagerKeys = scanEagerKeys(application);

        String eagerKeysConfig = environment.getProperty("niming.lite.config.center.eager-keys", "");
        if (!eagerKeysConfig.trim().isEmpty()) {
            for (String entry : eagerKeysConfig.split(",")) {
                entry = entry.trim();
                if (entry.isEmpty()) {
                    continue;
                }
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
        if (propertySources.contains(SYSTEM_ENVIRONMENT)) {
            propertySources.addAfter(SYSTEM_ENVIRONMENT, eagerSource);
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
            if (!(source instanceof Class)) {
                continue;
            }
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
                String protocol = url.getProtocol();
                if ("file".equals(protocol)) {
                    scanDirectory(new java.io.File(url.toURI()), basePackage, result, cl);
                } else if ("jar".equals(protocol)) {
                    scanJar(url, packagePath, result, cl);
                } else if (PROTOCOL_NESTED.equals(protocol)) {
                    // Spring Boot 3.x fat jar 中的嵌套 jar 协议
                    // 直接传入原始 URL，由 scanJar 的情形 A（nested: 分支）处理
                    scanJar(url, packagePath, result, cl);
                }
            }
        } catch (Exception e) {
            log.warn("扫描 @EagerValue 时出现异常，包={}, 原因: {}", basePackage, e.getMessage());
        }
    }

    private void scanDirectory(java.io.File dir, String packageName,
                               Set<EagerKeyMeta> result, ClassLoader cl) {
        if (!dir.exists() || !dir.isDirectory()) {
            return;
        }
        java.io.File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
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
            String urlStr = url.toString();
            // ── 情形 A：jar:nested:/outer.jar/!inner.jar!/pkg  (Spring Boot 3 fat jar 嵌套子模块)
            // 需要：打开 outer.jar，读取 inner.jar entry 的字节流，再用 JarInputStream 遍历
            if (urlStr.contains(PROTOCOL_NESTED_COLON)) {
                // urlStr 格式: jar:nested:/path/outer.jar/!BOOT-INF/lib/inner.jar!/com/foo
                //          或: jar:nested:/path/outer.jar/!BOOT-INF/classes/!/com/foo
                // 去掉 "jar:" 前缀，得到 nested:/path/outer.jar/!...
                String nestedPart = urlStr.startsWith("jar:") ? urlStr.substring(4) : urlStr;
                // 去掉 "nested:" 前缀，得到 /path/outer.jar/!BOOT-INF/lib/inner.jar!/com/foo
                String withoutScheme = nestedPart.substring(PROTOCOL_NESTED_COLON.length());

                // 第一个 /! 之前是 outer jar 路径
                int firstSep = withoutScheme.indexOf("/!");
                if (firstSep < 0) {
                    return;
                }
                String outerJarPath = withoutScheme.substring(0, firstSep);
                // 第一个 /! 之后是 "BOOT-INF/lib/inner.jar!/com/foo" 或 "BOOT-INF/classes/!/com/foo"
                // 跳过 "/!"
                String rest = withoutScheme.substring(firstSep + 2);

                try (java.util.jar.JarFile outerJar = new java.util.jar.JarFile(outerJarPath)) {
                    // 判断是 BOOT-INF/classes 目录还是嵌套 jar
                    int innerSep = rest.indexOf("!/");
                    if (innerSep < 0) {
                        // 没有 !/ 分隔符，说明是 BOOT-INF/classes 目录
                        // 直接遍历 outer jar 里以 BOOT-INF/classes/packagePath 开头的 .class 条目
                        String classesPrefix = rest.endsWith("/") ? rest : rest + "/";
                        String fullPrefix = classesPrefix + packagePath;
                        java.util.Enumeration<java.util.jar.JarEntry> entries = outerJar.entries();
                        while (entries.hasMoreElements()) {
                            String name = entries.nextElement().getName();
                            if (name.startsWith(fullPrefix) && name.endsWith(".class")) {
                                // 去掉 BOOT-INF/classes/ 前缀，得到 com/foo/Bar.class
                                String relative = name.substring(classesPrefix.length());
                                String className = relative.replace('/', '.').substring(0, relative.length() - 6);
                                inspectClass(className, result, cl);
                            }
                        }
                    } else {
                        // 有 !/ 分隔符，innerJarEntry 是嵌套 jar 的路径
                        // BOOT-INF/lib/inner.jar
                        String innerJarEntry = rest.substring(0, innerSep);
                        java.util.jar.JarEntry innerEntry = outerJar.getJarEntry(innerJarEntry);
                        if (innerEntry != null) {
                            try (InputStream is = outerJar.getInputStream(innerEntry);
                                 java.util.jar.JarInputStream jis = new java.util.jar.JarInputStream(is)) {
                                java.util.jar.JarEntry entry;
                                while ((entry = jis.getNextJarEntry()) != null) {
                                    String name = entry.getName();
                                    if (name.startsWith(packagePath) && name.endsWith(".class")) {
                                        String className = name.replace('/', '.').substring(0, name.length() - 6);
                                        inspectClass(className, result, cl);
                                    }
                                }
                            }
                        }
                    }
                }
                return;
            }
            // ── 情形 B：普通 jar:file:/path/outer.jar!/pkg  (非 fat jar 或 exploded 部署)
            java.net.URLConnection conn = url.openConnection();
            if (conn instanceof java.net.JarURLConnection) {
                java.net.JarURLConnection jarConn = (java.net.JarURLConnection) conn;
                try (java.util.jar.JarFile jar = jarConn.getJarFile()) {
                    java.util.Enumeration<java.util.jar.JarEntry> entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        String name = entries.nextElement().getName();
                        if (name.startsWith(packagePath) && name.endsWith(".class")) {
                            String className = name.replace('/', '.').substring(0, name.length() - 6);
                            inspectClass(className, result, cl);
                        }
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
        } catch (ClassNotFoundException | LinkageError ignored) {
            // 类加载失败（依赖缺失、版本冲突等）属于正常情况，静默跳过。
            // LinkageError 已覆盖其子类 NoClassDefFoundError，无需单独列出。
            // 注意：不捕获 Error 基类，避免吞掉 OutOfMemoryError / StackOverflowError 等 JVM 级错误
        }
    }

    /**
     * 字段列表缓存：Class → 该类及其所有父类（不含 Object）的全部声明字段。
     * <p>
     * {@link niming.lite.config.center.core.ReflectionUtils} 是 package-private，
     * 无法在此包中直接调用，因此在本类内部维护独立缓存，避免每次扫描都重复遍历类层次结构。
     */
    private static final ConcurrentHashMap<Class<?>, java.lang.reflect.Field[]> EAGER_FIELD_CACHE
            = new ConcurrentHashMap<>();

    /**
     * 获取指定类及其所有父类（不含 {@link Object}）声明的全部字段，结果被缓存。
     * <p>
     * 相比原先每次都重新遍历类层次结构，缓存版本在 classpath 扫描阶段（同一个类可能被多次检查）
     * 可显著减少短命对象的产生。
     */
    private static java.lang.reflect.Field[] getAllFields(Class<?> clazz) {
        return EAGER_FIELD_CACHE.computeIfAbsent(clazz, c -> {
            List<java.lang.reflect.Field> fields = new ArrayList<>();
            Class<?> current = c;
            while (current != null && current != Object.class) {
                fields.addAll(Arrays.asList(current.getDeclaredFields()));
                current = current.getSuperclass();
            }
            return fields.toArray(new java.lang.reflect.Field[0]);
        });
    }

    // ── 加载配置值 ────────────────────────────────────────────────────────────

    private Map<String, Object> loadEagerProperties(EagerLoadConfig cfg,
                                                     Set<EagerKeyMeta> eagerKeys) {
        Map<String, Object> result = new LinkedHashMap<>();

        // EnvironmentPostProcessor 阶段 Lettuce 等第三方库可能尚未被 ClassLoader 加载，
        // 改用原生 Socket 直接发送 Redis RESP 协议命令，零依赖。
        RawRedisClient rawRedis = null;
        // RawCekDecryptor 同样基于 RawRedisClient，零依赖 Spring Bean，
        // 可在此阶段完成加密配置的 CEK 读取与解密。
        RawCekDecryptor rawCekDecryptor = null;
        try {
            try {
                rawRedis = new RawRedisClient(cfg.redisHost, cfg.redisPort,
                        cfg.redisUsername, cfg.redisPassword, cfg.redisDb, cfg.eagerTimeoutMs);
                rawCekDecryptor = new RawCekDecryptor(rawRedis, cfg.namespace, cfg.cekVersion, cfg.redisDb);
                log.info("EagerValue 加载：Redis 原生连接成功 {}:{}/db{}",
                        cfg.redisHost, cfg.redisPort, cfg.redisDb);
            } catch (Exception e) {
                log.warn("EagerValue 加载：Redis 连接失败，将降级到本地缓存。原因: {}", e.getMessage());
            }

            Map<String, String> localPlain  = loadLocalYaml(cfg.cacheDir, Constants.PLAIN_CACHE_FILE_NAME,  cfg.namespace);
            Map<String, String> localSecure = loadLocalYaml(cfg.cacheDir, Constants.SECURE_CACHE_FILE_NAME, cfg.namespace);

            loadEagerKeyValues(cfg, eagerKeys, localPlain, localSecure, rawRedis, rawCekDecryptor, result);

            return result;
        } finally {
            // 清零 CEK 内存缓存，减少密钥在内存中的暴露时间
            if (rawCekDecryptor != null) {
                rawCekDecryptor.wipe();
            }
            if (rawRedis != null) {
                try { rawRedis.close(); } catch (Exception ignored) { }
            }
            // 清零 Redis 密码 char[]，减少密码在内存中的暴露时间
            if (cfg.redisPassword != null) {
                Arrays.fill(cfg.redisPassword, '\0');
            }
        }
    }

    /**
     * 遍历所有 EagerKey，从 Redis / 本地缓存 / 默认值加载配置，
     * 加密项调用 CekDecryptor 解密，缺失项抛出 IllegalStateException。
     */
    private void loadEagerKeyValues(EagerLoadConfig cfg, Set<EagerKeyMeta> eagerKeys,
                                     Map<String, String> localPlain, Map<String, String> localSecure,
                                     RawRedisClient rawRedis, RawCekDecryptor rawCekDecryptor,
                                     Map<String, Object> result) {
        List<String> missingKeys = new ArrayList<>();

        for (EagerKeyMeta meta : eagerKeys) {
            String value = null;

            if (rawRedis != null) {
                try {
                    String redisKey = buildRedisKey(cfg, meta.key);
                    String raw = rawRedis.get(redisKey);
                    if (raw != null) {
                        ConfigMeta cm = ConfigMeta.parse(raw);
                        value = (cm != null) ? cm.getValue() : null;
                    }
                } catch (Exception e) {
                    log.warn("EagerValue 从 Redis 读取失败，key={}, 原因: {}", meta.key, e.getMessage());
                }
            }

            if (meta.encrypted) {
                if (value == null) {
                    value = localSecure.get(meta.key);
                }
            } else {
                if (value == null) {
                    value = localSecure.get(meta.key);
                }
                if (value == null) {
                    value = localPlain.get(meta.key);
                }
            }

            if (value == null) {
                if (meta.defaultValue != null && !meta.defaultValue.isEmpty()) {
                    value = meta.defaultValue;
                    log.debug("EagerValue key={} 使用默认值", meta.key);
                } else {
                    missingKeys.add(meta.key);
                    continue;
                }
            }

            if (meta.encrypted) {
                if (!AesSecureTool.isCipherText(value)) {
                    log.error("EagerValue key={} 标注了 encrypted=true，但读取到的值不是合法密文，启动将失败", meta.key);
                    missingKeys.add(meta.key + " (加密配置格式非法：期望密文)");
                    continue;
                }
                if (rawCekDecryptor != null) {
                    try {
                        value = rawCekDecryptor.decrypt(value);
                    } catch (Exception e) {
                        log.error("EagerValue 解密失败，key={}，启动将失败", meta.key);
                        missingKeys.add(meta.key + " (解密失败: " + e.getMessage() + ")");
                        continue;
                    }
                } else {
                    log.error("EagerValue key={} 标注了 encrypted=true，但 Redis 连接不可用，无法读取 CEK 完成解密。", meta.key);
                    missingKeys.add(meta.key + " (加密配置解密失败：Redis 不可用，无法读取 CEK)");
                    continue;
                }
            }

            result.put(meta.key, value);
            log.info("EagerValue 加载成功: key={}", meta.key);
        }

        if (!missingKeys.isEmpty()) {
            throw new IllegalStateException(
                    "配置中心 EagerValue 优先加载失败，以下配置项缺失或无法解密，应用无法启动：\n  - "
                    + String.join("\n  - ", missingKeys)
                    + "\n请检查 Redis 连接和配置项是否正确写入。");
        }
    }

    // ── 工具方法 ──────────────────────────────────────────────────────────────

    /**
     * 原生 Socket Redis 客户端，仅支持 SELECT、AUTH、GET 命令。
     * 使用 RESP（Redis Serialization Protocol）协议，零第三方依赖。
     * <p>
     * 注意：直接操作字节流，避免 BufferedReader 字节/字符混用导致的协议错乱。
     */
    private static class RawRedisClient implements java.io.Closeable {
        private final Socket socket;
        private final OutputStream out;
        private final InputStream rawIn;

        /**
         * @param host      Redis 主机
         * @param port      Redis 端口
         * @param username  Redis 用户名（Redis 6+ ACL，传 null 或空字符串则退化为无用户名的 AUTH password）
         * @param password  Redis 密码（char[] 以减少内存驻留，使用后由调用方清零）
         * @param db        目标 DB 编号
         * @param timeoutMs 连接与读取超时（毫秒）
         */
        RawRedisClient(String host, int port, String username, char[] password, int db, int timeoutMs)
                throws Exception {
            socket = new Socket();
            socket.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            out   = socket.getOutputStream();
            rawIn = socket.getInputStream();
            if (password != null && password.length > 0) {
                // 将 char[] 转为 UTF-8 字节流发送 AUTH 命令，发完立即清零临时字节数组
                byte[] pwdBytes = new String(password).getBytes(StandardCharsets.UTF_8);
                try {
                    boolean hasUsername = username != null && !username.isEmpty();
                    if (hasUsername) {
                        // Redis 6+ ACL：AUTH username password
                        byte[] userBytes = username.getBytes(StandardCharsets.UTF_8);
                        sendCommandBytesAuth(userBytes, pwdBytes);
                    } else {
                        // 兼容旧版 Redis：AUTH password
                        sendCommandBytes("AUTH", pwdBytes);
                    }
                } finally {
                    Arrays.fill(pwdBytes, (byte) 0);
                }
                String authResp = readLine();
                if (authResp == null || !authResp.startsWith(RESP_OK_PREFIX)) {
                    throw new Exception("Redis AUTH 失败: " + authResp);
                }
            }
            if (db != 0) {
                sendCommand("SELECT", String.valueOf(db));
                String selResp = readLine();
                if (selResp == null || !selResp.startsWith(RESP_OK_PREFIX)) {
                    throw new Exception("Redis SELECT " + db + " 失败: " + selResp);
                }
            }
        }

        /** 发送 RESP 数组命令（字符串参数版，用于 SELECT / GET 等非敏感命令） */
        private void sendCommand(String... args) throws Exception {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            buf.write((STAR + args.length + CRLF).getBytes(StandardCharsets.UTF_8));
            for (String arg : args) {
                byte[] argBytes = arg.getBytes(StandardCharsets.UTF_8);
                buf.write((RESP_BULK_PREFIX + argBytes.length + CRLF).getBytes(StandardCharsets.UTF_8));
                buf.write(argBytes);
                buf.write(CRLF.getBytes(StandardCharsets.UTF_8));
            }
            out.write(buf.toByteArray());
            out.flush();
        }

        /**
         * 发送含敏感字节参数的 RESP 命令（用于无用户名的 AUTH password）。
         * <p>
         * 调用方负责在 finally 块中清零 {@code sensitiveArg}，
         * 本方法不持有该字节数组的引用，发送完成后即可清零。
         * <p>
         * <b>实现说明</b>：直接向 {@code out} 流逐段写入各 RESP 帧，
         * 不经过 {@link java.io.ByteArrayOutputStream} 中转。
         * 若使用 {@code ByteArrayOutputStream}，{@code toByteArray()} 返回的是内部缓冲区的<b>副本</b>，
         * 清零副本不会影响 {@code ByteArrayOutputStream} 内部仍持有的原始字节，
         * 导致密码字节无法被有效清零，与安全目标相悖。
         *
         * @param cmd          命令名称（如 "AUTH"）
         * @param sensitiveArg 敏感参数字节数组（调用方负责清零）
         */
        private void sendCommandBytes(String cmd, byte[] sensitiveArg) throws Exception {
            byte[] cmdBytes = cmd.getBytes(StandardCharsets.UTF_8);
            // 直接逐段写入 out，不经过 ByteArrayOutputStream 中转，
            // 避免密码字节在中间缓冲区中残留无法清零。
            // *2\r\n
            out.write((STAR + "2" + CRLF).getBytes(StandardCharsets.UTF_8));
            // $<cmdLen>\r\n<cmd>\r\n
            out.write((RESP_BULK_PREFIX + cmdBytes.length + CRLF).getBytes(StandardCharsets.UTF_8));
            out.write(cmdBytes);
            out.write(CRLF.getBytes(StandardCharsets.UTF_8));
            // $<argLen>\r\n<sensitiveArg>\r\n
            out.write((RESP_BULK_PREFIX + sensitiveArg.length + CRLF).getBytes(StandardCharsets.UTF_8));
            out.write(sensitiveArg);
            out.write(CRLF.getBytes(StandardCharsets.UTF_8));
            out.flush();
            // sensitiveArg 由调用方在 finally 块中清零，本方法不再持有其引用
        }

        /**
         * 发送 Redis 6+ ACL 认证命令：AUTH username password（3 个参数）。
         * <p>
         * 直接向 {@code out} 流逐段写入各 RESP 帧，不经过 {@link java.io.ByteArrayOutputStream} 中转，
         * 避免密码字节在中间缓冲区中残留无法清零。
         * 调用方负责在 finally 块中清零 {@code pwdBytes}。
         *
         * @param userBytes 用户名字节数组（非敏感，无需清零）
         * @param pwdBytes  密码字节数组（调用方负责清零）
         */
        private void sendCommandBytesAuth(byte[] userBytes, byte[] pwdBytes) throws Exception {
            byte[] cmdBytes = "AUTH".getBytes(StandardCharsets.UTF_8);
            // *3\r\n  (AUTH + username + password)
            out.write((STAR + "3" + CRLF).getBytes(StandardCharsets.UTF_8));
            // $<cmdLen>\r\n<cmd>\r\n
            out.write((RESP_BULK_PREFIX + cmdBytes.length + CRLF).getBytes(StandardCharsets.UTF_8));
            out.write(cmdBytes);
            out.write(CRLF.getBytes(StandardCharsets.UTF_8));
            // $<userLen>\r\n<username>\r\n
            out.write((RESP_BULK_PREFIX + userBytes.length + CRLF).getBytes(StandardCharsets.UTF_8));
            out.write(userBytes);
            out.write(CRLF.getBytes(StandardCharsets.UTF_8));
            // $<pwdLen>\r\n<password>\r\n
            out.write((RESP_BULK_PREFIX + pwdBytes.length + CRLF).getBytes(StandardCharsets.UTF_8));
            out.write(pwdBytes);
            out.write(CRLF.getBytes(StandardCharsets.UTF_8));
            out.flush();
            // pwdBytes 由调用方在 finally 块中清零，本方法不再持有其引用
        }

        /** 从字节流读取一行（以 \r\n 结尾），返回不含 \r\n 的字符串 */
        private String readLine() throws Exception {
            java.io.ByteArrayOutputStream lineBuf = new java.io.ByteArrayOutputStream();
            int prev = -1;
            while (true) {
                int b = rawIn.read();
                if (b < 0) {
                    throw new Exception("Redis 连接提前关闭");
                }
                if (prev == '\r' && b == '\n') {
                    // 去掉末尾的 \r
                    byte[] bytes = lineBuf.toByteArray();
                    return new String(bytes, 0, bytes.length - 1, StandardCharsets.UTF_8);
                }
                lineBuf.write(b);
                prev = b;
            }
        }

        /** 从字节流精确读取 len 个字节 */
        private byte[] readBytes(int len) throws Exception {
            byte[] buf = new byte[len];
            int read = 0;
            while (read < len) {
                int r = rawIn.read(buf, read, len - read);
                if (r < 0) {
                    throw new Exception("Redis 连接提前关闭，已读 " + read + "/" + len);
                }
                read += r;
            }
            return buf;
        }

        /** 切换到指定的 DB。 */
        void select(int db) throws Exception {
            sendCommand("SELECT", String.valueOf(db));
            String selResp = readLine();
            if (selResp == null || !selResp.startsWith(RESP_OK_PREFIX)) {
                throw new Exception("Redis SELECT " + db + " 失败: " + selResp);
            }
        }

        /** 执行 GET key，返回值或 null（key 不存在） */
        String get(String key) throws Exception {
            sendCommand("GET", key);
            String line = readLine();
            if (line == null) {
                return null;
            }
            if (line.startsWith(RESP_ERR_PREFIX)) { throw new Exception(RESP_GET_ERROR_PREFIX + line); }
            if (RESP_NIL.equals(line)) { return null; }
            if (line.startsWith(RESP_BULK_PREFIX)) {
                int len = Integer.parseInt(line.substring(1));
                byte[] data = readBytes(len);
                // 消费末尾的 \r\n
                readBytes(2);
                return new String(data, StandardCharsets.UTF_8);
            }
            return null;
        }

        @Override
        public void close() {
            try { socket.close(); } catch (Exception ignored) { }
        }
    }

    private String buildRedisKey(EagerLoadConfig cfg, String key) {
        return cfg.namespace + ":" + key;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> loadLocalYaml(String cacheDir, String fileName, String namespace) {
        Map<String, String> result = new HashMap<>(16);
        Path filePath = Paths.get(cacheDir, fileName);
        if (!Files.exists(filePath)) {
            return result;
        }
        try (InputStream is = Files.newInputStream(filePath)) {
            org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
            Map<String, Object> data = yaml.load(is);
            if (data == null) {
                return result;
            }
            Object nsObj = data.get(namespace);
            if (!(nsObj instanceof Map)) {
                return result;
            }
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

    /**
     * EnvironmentPostProcessor 阶段专用 CEK 解密器。
     * <p>
     * 此阶段 Lettuce / StringRedisTemplate 尚未初始化，无法使用 {@code CekManager}。
     * 本类直接复用已建立的 {@link RawRedisClient} 连接，通过 RESP 协议读取 CEK 密文，
     * 再用 {@link niming.lite.config.center.security.RootKeyLoader} 加载根密钥解密 CEK，
     * 最终用 CEK 解密业务配置值。整个过程零依赖 Spring Bean，与明文配置加载完全对称。
     * <p>
     * CEK 缓存：同一次启动过程中，同一版本的 CEK 只从 Redis 读取一次，后续复用内存副本，
     * 使用完毕后立即清零，减少密钥在内存中的暴露时间。
     */
    private static class RawCekDecryptor {

        private final RawRedisClient rawRedis;
        private final String namespace;
        private final int currentVersion;
        private final int businessDb;

        /** CEK 内存缓存，key = 版本号，value = 明文 CEK 字节（使用后清零） */
        private final Map<Integer, byte[]> cekCache = new HashMap<>(4);

        RawCekDecryptor(RawRedisClient rawRedis, String namespace, int currentVersion, int businessDb) {
            this.rawRedis = rawRedis;
            this.namespace = namespace;
            this.currentVersion = currentVersion;
            this.businessDb = businessDb;
        }

        /**
         * 解密配置密文，优先使用当前版本 CEK，失败时依次回退最多 2 个旧版本（过渡期兼容）。
         *
         * @param cipherText 配置密文（{@code v1:...} 格式）
         * @return 解密后的明文
         * @throws Exception CEK 读取失败或所有版本均无法解密时抛出
         */
        String decrypt(String cipherText) throws Exception {
            // 优先尝试当前版本
            for (int v = currentVersion; v >= Math.max(1, currentVersion - Constants.CEK_MAX_FALLBACK_VERSION_COUNT); v--) {
                byte[] cek = null;
                try {
                    cek = getCek(v);
                    if (cek == null) {
                        continue;
                    }
                    String plain = AesSecureTool.decrypt(cipherText, cek);
                    if (v < currentVersion) {
                        log.info("EagerValue 使用旧版本 CEK({}) 解密成功，建议更新密文至当前版本 CEK({})",
                                v, currentVersion);
                    }
                    return plain;
                } catch (AesSecureTool.AesException e) {
                    log.debug("EagerValue CEK 版本 {} 解密失败，尝试下一版本", v);
                } finally {
                    // 不清零 cek：cekCache 持有同一引用，清零会破坏缓存
                    // 缓存在 close() 时统一清零
                    assert true; // no-op: cekCache 由 close() 统一清零
                }
            }
            throw new IllegalStateException(
                    "所有版本 CEK（当前版本=" + currentVersion + "，最多回退 " + Constants.CEK_MAX_FALLBACK_VERSION_COUNT + " 个版本）均无法解密该配置，" +
                    "请检查密文是否损坏或 CEK 是否已轮换");
        }

        /**
         * 获取指定版本 CEK（明文字节）。
         * 优先从内存缓存取，缓存未命中时从 Redis 读取并解密。
         */
        private byte[] getCek(int version) throws Exception {
            byte[] cached = cekCache.get(version);
            if (cached != null) {
                return cached;
            }

            // 切换到 DB0 读取注册信息
            rawRedis.select(Constants.SYSTEM_DB_INDEX);
            String appKey = Constants.buildAppRegKey(namespace);
            String rawJson = rawRedis.get(appKey);
            // 切回业务 DB
            rawRedis.select(businessDb);
            if (rawJson == null) {
                return null;
            }
            String cekCipherText = extractCekFromRegistrationJson(rawJson, version);
            if (cekCipherText == null) {
                log.warn("EagerValue：CEK 版本 {} 在注册 JSON 中不存在", version);
                return null;
            }

            byte[] rootKey = null;
            byte[] cekBytes = null;
            try {
                rootKey = niming.lite.config.center.security.RootKeyLoader.load();
                String cekPlain = AesSecureTool.decrypt(cekCipherText, rootKey);
                cekBytes = java.util.Base64.getDecoder().decode(cekPlain);
                // 缓存副本，供同一次启动中多个加密 key 复用
                byte[] toCache = Arrays.copyOf(cekBytes, cekBytes.length);
                cekCache.put(version, toCache);
                log.debug("EagerValue：CEK 版本 {} 加载成功", version);
                return toCache;
            } finally {
                if (rootKey != null) {
                    Arrays.fill(rootKey, (byte) 0);
                }
                if (cekBytes != null) {
                    Arrays.fill(cekBytes, (byte) 0);
                }
            }
        }

        /**
         * 清零所有缓存的 CEK 字节，在 {@code loadEagerProperties} 结束时调用。
         */
        void wipe() {
            for (byte[] cek : cekCache.values()) {
                if (cek != null) {
                    Arrays.fill(cek, (byte) 0);
                }
            }
            cekCache.clear();
        }

        /**
         * 从 env-keyed Map + List&lt;CekEntry&gt; 格式的注册 JSON 中提取 CEK。
         *
         * <p>不引入 JSON 库，字符串解析，满足 EnvironmentPostProcessor 零依赖约束。
         * <p>
         * 注意：实际 JSON 中 {@code ceks} 字段可能出现在 {@code assignedDb} 之前，
         * 因此必须先通过大括号匹配定位完整的 env 对象，再在其中搜索 {@code ceks}，
         * 否则会跳到相邻 env 对象中提取错误的 CEK。
         */
        private String extractCekFromRegistrationJson(String json, int version) {
            // 1. 按 assignedDb 值定位目标 env
            String targetDbStr = "\"assignedDb\":" + businessDb;
            int dbIdx = json.indexOf(targetDbStr);
            if (dbIdx < 0) {
                return null;
            }

            // 2. 从 assignedDb 向前搜索，找到包含它的 env 对象的起始 '{'
            int envObjStart = -1;
            int depth = 0;
            for (int i = dbIdx; i >= 0; i--) {
                char c = json.charAt(i);
                if (c == '}') {
                    depth++;
                } else if (c == '{') {
                    if (depth == 0) {
                        envObjStart = i;
                        break;
                    }
                    depth--;
                }
            }
            if (envObjStart < 0) {
                return null;
            }

            // 3. 从 env 对象起始位置做大括号匹配，提取完整对象字符串
            depth = 0;
            String envObj = null;
            for (int i = envObjStart; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        envObj = json.substring(envObjStart, i + 1);
                        break;
                    }
                }
            }
            if (envObj == null) {
                return null;
            }

            // 4. 在 env 对象内找 "ceks" 数组
            int ceksIdx = envObj.indexOf("\"ceks\"");
            if (ceksIdx < 0) {
                return null;
            }
            int arrStart = envObj.indexOf('[', ceksIdx);
            if (arrStart < 0) {
                return null;
            }

            // 5. 在 ceks 数组中找匹配 version 的条目
            String versionKey = "\"version\":" + version;
            int verIdx = envObj.indexOf(versionKey, arrStart);
            if (verIdx < 0) {
                return null;
            }

            // 6. 从该条目中提取 cipherText
            int ctIdx = envObj.indexOf("\"cipherText\"", verIdx);
            if (ctIdx < 0) {
                return null;
            }
            int valStart = envObj.indexOf('"', envObj.indexOf(':', ctIdx) + 1);
            if (valStart < 0) {
                return null;
            }
            int valEnd = envObj.indexOf('"', valStart + 1);
            if (valEnd < 0) {
                return null;
            }

            // JSON 反转义（cipherText 中 \/ 需还原为 /）
            return unescapeJson(envObj.substring(valStart + 1, valEnd));
        }

        /**
         * 基础 JSON 字符串反转义，处理常见转义序列。
         */
        private static String unescapeJson(String s) {
            if (s.indexOf('\\') < 0) {
                return s;
            }
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\\' && i + 1 < s.length()) {
                    char next = s.charAt(i + 1);
                    switch (next) {
                        case '/':  sb.append('/');  i++; continue;
                        case '\\': sb.append('\\'); i++; continue;
                        case '"':  sb.append('"');  i++; continue;
                        case 'n':  sb.append('\n'); i++; continue;
                        case 't':  sb.append('\t'); i++; continue;
                        case 'r':  sb.append('\r'); i++; continue;
                        default:   sb.append(c); continue;
                    }
                }
                sb.append(c);
            }
            return sb.toString();
        }
    }

    private static class EagerKeyMeta {
        final String key;
        final String defaultValue;
        final boolean encrypted;

        EagerKeyMeta(String key, String defaultValue, boolean encrypted) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.encrypted = encrypted;
        }

        /**
         * 同时比较 {@code key} 和 {@code encrypted}，防止同一 key 的加密版本与非加密版本
         * 被 {@link java.util.HashSet} 误判为重复条目而丢弃。
         * <p>
         * 若仅比较 {@code key}，则 {@code @EagerValue(value="db.password")} 和
         * {@code @EagerValue(value="db.password", encrypted=true)} 会被视为同一对象，
         * 后者被去重丢弃，导致加密配置被当作明文处理，产生难以排查的运行时错误。
         */
        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof EagerKeyMeta)) {
                return false;
            }
            EagerKeyMeta other = (EagerKeyMeta) o;
            return key.equals(other.key) && encrypted == other.encrypted;
        }

        @Override
        public int hashCode() {
            return 31 * key.hashCode() + (encrypted ? 1 : 0);
        }
    }

    private static class EagerLoadConfig {
        String redisHost;
        int    redisPort;
        /**
         * Redis 用户名（Redis 6+ ACL 认证，留空则退化为无用户名的 AUTH password 模式）。
         */
        String redisUsername;
        /**
         * Redis 密码以 {@code char[]} 存储，避免 {@code String} 在 JVM 堆中长期驻留。
         * 使用完毕后由 {@link #loadEagerProperties} 调用 {@link Arrays#fill} 主动清零。
         */
        char[] redisPassword;
        int    redisDb;
        String env;
        String namespace;
        int    cekVersion;
        int    eagerTimeoutMs;
        String cacheDir;

        @SuppressWarnings("PMD.AvoidUsingHardCodedIP")
        static EagerLoadConfig from(ConfigurableEnvironment env) {
            EagerLoadConfig cfg = new EagerLoadConfig();
            cfg.redisHost     = env.getProperty("niming.lite.config.center.redis-host", "127.0.0.1");
            cfg.redisPort     = Integer.parseInt(env.getProperty("niming.lite.config.center.redis-port", "6379"));
            cfg.redisUsername = env.getProperty("niming.lite.config.center.redis-username", "");
            String rawPwd = env.getProperty("niming.lite.config.center.redis-password", "");
            cfg.redisPassword = rawPwd.toCharArray();
            // rawPwd 是 String，不可变，无法清零其底层 char[]，但不再持有引用，GC 后可回收。
            // cfg.redisPassword（char[]）在 loadEagerProperties 结束时由调用方主动清零。
            cfg.env           = env.getProperty("niming.lite.config.center.env",
                                    env.getProperty("spring.profiles.active", "prod"));
            cfg.namespace     = env.getProperty("niming.lite.config.center.namespace",
                                    env.getProperty("spring.application.name", ""));
            cfg.cekVersion    = Integer.parseInt(
                                    env.getProperty("niming.lite.config.center.cek.current-version", "1"));
            cfg.eagerTimeoutMs = Integer.parseInt(
                                    env.getProperty("niming.lite.config.center.eager-timeout-ms",
                                        String.valueOf(DEFAULT_EAGER_TIMEOUT_MS)));
            cfg.cacheDir      = env.getProperty("niming.lite.config.center.local-cache-dir",
                                    Constants.getDefaultLocalCacheDir());

            // DB 编号由管理端集中维护：连 DB0 读准入记录（config-center:app:{namespace}），
            // 解析当前 env 对应的 assignedDb；解析失败则快速失败，应用无法启动。
            // 无论 resolveDbFromSystemRedis 成功还是失败，finally 块均清零密码，防止内存泄漏。
            // 使用 finally 而非 catch，确保 Error 等非 RuntimeException 路径也能清零。
            boolean resolveOk = false;
            try {
                cfg.redisDb = resolveDbFromSystemRedis(cfg);
                resolveOk = true;
            } finally {
                if (!resolveOk && cfg.redisPassword != null) {
                    Arrays.fill(cfg.redisPassword, '\0');
                    cfg.redisPassword = new char[0];
                }
            }
            return cfg;
        }

        /**
         * 在 EagerValue 阶段（EnvironmentPostProcessor）通过 {@link RawRedisClient} 连接 DB0，
         * 读取 {@code config-center:app:{namespace}} 准入记录，解析当前 env 对应的 {@code assignedDb}。
         * <p>
         * DB0 不可达、准入记录不存在、env 未注册或已禁用时均快速失败，应用无法启动。
         *
         * @param cfg 已填充 redisHost/redisPort/redisPassword/eagerTimeoutMs/namespace/env 的配置对象
         * @return 业务配置所在的 Redis DB 编号
         * @throws IllegalStateException DB0 不可达或准入记录无效时
         */
        private static int resolveDbFromSystemRedis(EagerLoadConfig cfg) {
            Logger log = LoggerFactory.getLogger(ConfigCenterEnvironmentPostProcessor.class);
            String appKey = "config-center:app:" + cfg.namespace;
            RawRedisClient db0Client = null;
            // clone() 出独立副本传给 RawRedisClient，避免 RawRedisClient 内部操作影响原始密码；
            // 副本在 finally 块中主动清零，防止密码字节在堆中残留直到 GC。
            char[] pwdClone = (cfg.redisPassword != null) ? cfg.redisPassword.clone() : null;
            String json;
            try {
                db0Client = new RawRedisClient(cfg.redisHost, cfg.redisPort,
                        cfg.redisUsername, pwdClone, 0, cfg.eagerTimeoutMs);
                json = db0Client.get(appKey);
            } catch (Exception e) {
                throw new IllegalStateException(
                        "配置中心 EagerValue 初始化失败：连接 DB0 读取准入记录时出错，应用无法启动。"
                        + "请确认 Redis 连接配置正确且管理端已启动。原因: " + e.getMessage());
            } finally {
                // 清零密码副本，减少密码在内存中的暴露时间
                if (pwdClone != null) {
                    Arrays.fill(pwdClone, '\0');
                }
                if (db0Client != null) {
                    try { db0Client.close(); } catch (Exception ignored) { }
                }
            }

            if (json == null || json.trim().isEmpty()) {
                throw new IllegalStateException(
                        "配置中心 EagerValue 初始化失败：应用 '" + cfg.namespace + "' 尚未在配置中心注册"
                        + "（DB0 中未找到 Key=" + appKey + "）。请联系管理员在管理后台完成注册后再启动。");
            }

            int db = parseAssignedDb(json, cfg.env, cfg.namespace, log);
            if (db < 0) {
                throw new IllegalStateException(
                        "配置中心 EagerValue 初始化失败：应用 '" + cfg.namespace + "' 在环境 '"
                        + cfg.env + "' 的准入记录无效（未注册、已禁用或 assignedDb 非法）。"
                        + "请联系管理员检查准入记录后再启动。");
            }

            log.info("EagerValue：从 DB0 准入记录解析业务 DB，namespace={}, env={} -> DB{}",
                    cfg.namespace, cfg.env, db);
            return db;
        }

        /**
         * 解析准入记录 JSON，匹配 env 返回 assignedDb。
         * <p>
         * 支持两种 JSON 格式：
         * <ul>
         *   <li>数组格式（旧）：{@code [{"env":"test","assignedDb":5,"status":"active",...}, ...]}</li>
         *   <li>对象格式（新，AppRegistration）：{@code {"prod":{"assignedDb":1,...},"staging":{"assignedDb":3,...}}}</li>
         * </ul>
         *
         * @return assignedDb（>0），未匹配或已禁用时返回 -1
         */
        @SuppressWarnings("unchecked")
        private static int parseAssignedDb(String json, String env, String namespace, Logger log) {
            try {
                String trimmed = json.trim();
                if (trimmed.startsWith(JSON_OBJECT_START)) {
                    // ── 新格式：AppRegistration 对象 {"prod":{...},"staging":{...}} ──
                    return parseAssignedDbFromObject(trimmed, env, namespace, log);
                } else if (trimmed.startsWith(JSON_ARRAY_START)) {
                    // ── 旧格式：JSON 数组 [{...},{...}] ──
                    return parseAssignedDbFromArray(trimmed, env, namespace, log);
                } else {
                    log.warn("EagerValue：准入记录格式无法识别，namespace={}", namespace);
                    return -1;
                }
            } catch (Exception e) {
                log.warn("EagerValue：解析准入记录失败，namespace={}, 原因: {}", namespace, e.getMessage());
            }
            return -1;
        }

        /**
         * 从 AppRegistration 对象格式中解析 assignedDb。
         * JSON 格式：{@code {"prod":{"assignedDb":1,"status":"active",...},"staging":{...}}}
         */
        private static int parseAssignedDbFromObject(String json, String env, String namespace, Logger log) {
            // 按 env 名定位顶层 key，提取对应的值对象
            String envEntry = extractEnvEntry(json, env);
            if (envEntry == null) {
                log.warn("EagerValue：准入记录中未找到 env='{}' 的条目，namespace={}", env, namespace);
                return -1;
            }

            String status = extractJsonString(envEntry, "status");
            if ("disabled".equalsIgnoreCase(status)) {
                log.warn("EagerValue：应用 '{}' 在环境 '{}' 的准入已被禁用", namespace, env);
                return -1;
            }

            String dbStr = extractJsonNumber(envEntry, "assignedDb");
            if (dbStr == null) {
                log.warn("EagerValue：准入记录中缺少 assignedDb 字段，namespace={}, env={}", namespace, env);
                return -1;
            }
            int db = Integer.parseInt(dbStr);
            if (db == 0) {
                log.warn("EagerValue：assignedDb=0（系统保留库），namespace={}, env={}", namespace, env);
                return -1;
            }
            return db;
        }

        /**
         * 从旧格式 JSON 数组中解析 assignedDb。
         * JSON 格式：{@code [{"env":"test","assignedDb":5,"status":"active",...}, ...]}
         */
        private static int parseAssignedDbFromArray(String json, String env, String namespace, Logger log) {
            String[] entries = splitJsonArray(json);
            Integer resolvedDb = null;
            for (String entry : entries) {
                String entryEnv = extractJsonString(entry, "env");
                if (!env.equalsIgnoreCase(entryEnv)) {
                    continue;
                }

                String status = extractJsonString(entry, "status");
                if ("disabled".equalsIgnoreCase(status)) {
                    log.warn("EagerValue：应用 '{}' 在环境 '{}' 的准入已被禁用", namespace, env);
                    return -1;
                }

                String dbStr = extractJsonNumber(entry, "assignedDb");
                if (dbStr == null) {
                    log.warn("EagerValue：准入记录中缺少 assignedDb 字段，namespace={}, env={}", namespace, env);
                    return -1;
                }
                int db = Integer.parseInt(dbStr);
                if (db == 0) {
                    log.warn("EagerValue：assignedDb=0（系统保留库），namespace={}, env={}", namespace, env);
                    return -1;
                }
                resolvedDb = db;
            }
            if (resolvedDb != null) {
                return resolvedDb;
            }
            log.warn("EagerValue：准入记录中未找到 env='{}' 的条目，namespace={}", env, namespace);
            return -1;
        }

        /**
         * 从 AppRegistration JSON 对象中，按 env 名称提取对应的顶层值对象字符串。
         * <p>
         * 例如 json = {@code {"prod":{"assignedDb":1,...},"staging":{...}}}，env = "prod"，
         * 返回 {@code {"assignedDb":1,...}}。
         */
        private static String extractEnvEntry(String json, String env) {
            String envKey = "\"" + env + "\"";
            int keyIdx = json.indexOf(envKey);
            if (keyIdx < 0) {
                return null;
            }

            // 从 key 后找冒号
            int colonIdx = json.indexOf(':', keyIdx + envKey.length());
            if (colonIdx < 0) {
                return null;
            }

            // 从冒号后找值的起始 '{'
            int braceStart = json.indexOf('{', colonIdx + 1);
            if (braceStart < 0) {
                return null;
            }

            // 匹配大括号，提取完整值对象（需处理内部嵌套的对象/数组，包括 ceks 等字段）
            int depth = 0;
            for (int i = braceStart; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return json.substring(braceStart, i + 1);
                    }
                }
            }
            return null;
        }

        /**
         * 将 JSON 数组字符串拆分为各元素字符串（浅层拆分，不递归处理嵌套对象）。
         */
        private static String[] splitJsonArray(String json) {
            List<String> parts = new ArrayList<>();
            int depth = 0;
            int start = -1;
            for (int i = 0; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '{') {
                    if (depth == 0) {
                        start = i;
                    }
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0 && start >= 0) {
                        parts.add(json.substring(start, i + 1));
                        start = -1;
                    }
                }
            }
            return parts.toArray(new String[0]);
        }

        /**
         * 从 JSON 对象字符串中提取指定字段的字符串值（简单实现，不处理转义）。
         */
        private static String extractJsonString(String json, String field) {
            String pattern = "\"" + field + "\"";
            int idx = json.indexOf(pattern);
            if (idx < 0) {
                return null;
            }
            int colon = json.indexOf(':', idx + pattern.length());
            if (colon < 0) {
                return null;
            }
            int quote1 = json.indexOf('"', colon + 1);
            if (quote1 < 0) {
                return null;
            }
            int quote2 = json.indexOf('"', quote1 + 1);
            if (quote2 < 0) {
                return null;
            }
            return json.substring(quote1 + 1, quote2);
        }

        /**
         * 从 JSON 对象字符串中提取指定字段的数字值（字符串形式返回）。
         */
        private static String extractJsonNumber(String json, String field) {
            String pattern = "\"" + field + "\"";
            int idx = json.indexOf(pattern);
            if (idx < 0) {
                return null;
            }
            int colon = json.indexOf(':', idx + pattern.length());
            if (colon < 0) {
                return null;
            }
            // 跳过空白
            int start = colon + 1;
            while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
                start++;
            }
            if (start >= json.length()) {
                return null;
            }
            int end = start;
            while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == CHAR_MINUS)) {
                end++;
            }
            if (end == start) {
                return null;
            }
            return json.substring(start, end);
        }
    }
}
