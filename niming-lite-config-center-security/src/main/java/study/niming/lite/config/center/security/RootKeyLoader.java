package study.niming.lite.config.center.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/**
 * 根密钥加载器。
 * <p>
 * 支持三种密钥来源，按优先级从高到低查找：
 * <ol>
 *   <li><b>Docker Secret</b>：从 {@code /run/secrets/} 目录读取密钥文件。
 *       单一密钥模式读取 {@code /run/secrets/root-key}；
 *       按 namespace 隔离模式优先读取 {@code /run/secrets/{namespace}-root-key}，
 *       再回退到 {@code /run/secrets/root-key}。
 *       此路径由 Docker / K8s 密钥挂载机制注入，启动参数中无需传递任何路径信息。</li>
 *   <li><b>单一密钥模式</b>：所有 namespace 共用同一个 root.key，
 *       通过 JVM 参数 {@code -Dconfig.root.key.path=} 指定文件路径。</li>
 *   <li><b>按 namespace 隔离模式</b>：每个 namespace 使用独立的 root.key，
 *       通过 JVM 参数 {@code -Dconfig.root.key.dir=} 指定目录，
 *       文件命名规则为 {@code {namespace}.key}（如 {@code mail-box.key}）。
 *       若目录下不存在对应 namespace 的密钥文件，则回退到目录下的 {@code default.key}，
 *       再回退到单一密钥模式（{@code -Dconfig.root.key.path=}）。</li>
 * </ol>
 * <p>
 * 安全规范：
 * <ul>
 *   <li>根密钥必须以 byte[] 形式使用，禁止转为 String</li>
 *   <li>调用方使用完毕后必须在 finally 块中调用 {@link #wipe(byte[])} 清零</li>
 *   <li>任何异常日志不得包含密钥内容</li>
 * </ul>
 *
 * @author sanyecao
 */
public class RootKeyLoader {

    private static final Logger log = LoggerFactory.getLogger(RootKeyLoader.class);

    /** Docker Secrets 标准挂载目录 */
    private static final String DOCKER_SECRETS_DIR = "/run/secrets";

    /** 默认根密钥路径（单一密钥模式） */
    private static final String DEFAULT_KEY_PATH = "/secure/root.key";

    /** JVM 参数：单一密钥文件路径 */
    private static final String JVM_PARAM_PATH = "config.root.key.path";

    /** JVM 参数：按 namespace 隔离的密钥目录 */
    private static final String JVM_PARAM_DIR = "config.root.key.dir";

    /** AES-256 要求密钥长度为 32 字节 */
    private static final int REQUIRED_KEY_LENGTH = 32;

    private RootKeyLoader() {
    }

    /**
     * 加载根密钥（单一密钥模式）。
     * <p>
     * 优先级：
     * <ol>
     *   <li>Docker Secret {@code /run/secrets/root-key}</li>
     *   <li>JVM 参数 {@code -Dconfig.root.key.path=}</li>
     *   <li>默认路径 {@code /secure/root.key}</li>
     * </ol>
     *
     * @return 32 字节根密钥，调用方使用后必须调用 {@link #wipe(byte[])} 清零
     * @throws RootKeyException 密钥文件不存在、权限不足或长度不符时抛出
     */
    public static byte[] load() {
        // 1. Docker Secret（最高优先级，生产环境推荐）
        Path dockerSecret = Paths.get(DOCKER_SECRETS_DIR, "root-key");
        if (Files.exists(dockerSecret)) {
            log.debug("从 Docker Secret 加载根密钥: {}", dockerSecret);
            return loadFromPath(dockerSecret.toString());
        }

        // 2. JVM 参数 > 默认路径
        String keyPath = System.getProperty(JVM_PARAM_PATH, DEFAULT_KEY_PATH);
        return loadFromPath(keyPath);
    }

    /**
     * 按 namespace 加载根密钥（namespace 隔离模式）。
     * <p>
     * 查找优先级（从高到低）：
     * <ol>
     *   <li>Docker Secret {@code /run/secrets/{namespace}-root-key}（namespace 专属）</li>
     *   <li>Docker Secret {@code /run/secrets/root-key}（共享回退）</li>
     *   <li>{@code keyDir}/{namespace}.key</li>
     *   <li>{@code keyDir}/default.key（通用回退）</li>
     *   <li>JVM 参数 {@code -Dconfig.root.key.path=} 指定的单一密钥文件</li>
     *   <li>默认路径 {@code /secure/root.key}</li>
     * </ol>
     *
     * @param namespace namespace 名称（如 {@code mail-box}、{@code default}）
     * @param keyDir    密钥目录路径，为 null 或空时退化为单一密钥模式
     * @return 32 字节根密钥，调用方使用后必须调用 {@link #wipe(byte[])} 清零
     * @throws RootKeyException 所有候选路径均不存在或不可用时抛出
     */
    public static byte[] loadForNamespace(String namespace, String keyDir) {
        // 1. Docker Secret: namespace 专属密钥
        Path nsDockerSecret = Paths.get(DOCKER_SECRETS_DIR, namespace + "-root-key");
        if (Files.exists(nsDockerSecret)) {
            log.debug("从 Docker Secret 加载 namespace [{}] 专属根密钥: {}", namespace, nsDockerSecret);
            return loadFromPath(nsDockerSecret.toString());
        }

        // 2. Docker Secret: 共享密钥
        Path dockerSecret = Paths.get(DOCKER_SECRETS_DIR, "root-key");
        if (Files.exists(dockerSecret)) {
            log.debug("从 Docker Secret 加载共享根密钥: {}", dockerSecret);
            return loadFromPath(dockerSecret.toString());
        }

        // 3. 文件模式：{keyDir}/{namespace}.key → {keyDir}/default.key
        if (keyDir != null && !keyDir.trim().isEmpty()) {
            String dir = keyDir.trim();

            // 3a. 优先查找 {dir}/{namespace}.key
            String nsKeyPath = dir + "/" + namespace + ".key";
            if (Files.exists(Paths.get(nsKeyPath))) {
                log.debug("按 namespace 加载根密钥: namespace={}, path={}", namespace, nsKeyPath);
                return loadFromPath(nsKeyPath);
            }

            // 3b. 回退到 {dir}/default.key
            String defaultKeyPath = dir + "/default.key";
            if (Files.exists(Paths.get(defaultKeyPath))) {
                log.debug("namespace [{}] 无专属密钥，回退到 default.key: {}", namespace, defaultKeyPath);
                return loadFromPath(defaultKeyPath);
            }

            log.debug("密钥目录 [{}] 下未找到 namespace [{}] 或 default.key，回退到单一密钥模式", dir, namespace);
        }

        // 4. 回退到单一密钥模式
        return load();
    }

    /**
     * 按 namespace 加载根密钥，自动从 JVM 参数 {@code -Dconfig.root.key.dir=} 读取目录。
     * <p>
     * 等价于 {@code loadForNamespace(namespace, System.getProperty("config.root.key.dir"))}。
     *
     * @param namespace namespace 名称
     * @return 32 字节根密钥
     */
    public static byte[] loadForNamespace(String namespace) {
        String keyDir = System.getProperty(JVM_PARAM_DIR);
        return loadForNamespace(namespace, keyDir);
    }

    /**
     * 从指定路径加载根密钥。
     *
     * @param keyPath 密钥文件路径
     * @return 32 字节根密钥
     */
    public static byte[] loadFromPath(String keyPath) {
        Path path = Paths.get(keyPath);

        if (!Files.exists(path)) {
            throw new RootKeyException("根密钥文件不存在: " + keyPath
                    + "。请通过 Docker Secret 挂载到 " + DOCKER_SECRETS_DIR + "/root-key，"
                    + "或通过 -D" + JVM_PARAM_PATH + "= 指定正确路径，"
                    + "或通过 -D" + JVM_PARAM_DIR + "= 指定密钥目录");
        }

        if (!Files.isReadable(path)) {
            throw new RootKeyException("根密钥文件不可读: " + keyPath + "，请检查文件权限（应为 400）");
        }

        // 校验文件权限（仅 POSIX 系统）
        checkFilePermission(path);

        byte[] keyBytes;
        try {
            keyBytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new RootKeyException("读取根密钥文件失败: " + keyPath, e);
        }

        if (keyBytes.length != REQUIRED_KEY_LENGTH) {
            wipe(keyBytes);
            throw new RootKeyException("根密钥长度不合法，期望 " + REQUIRED_KEY_LENGTH
                    + " 字节，实际 " + keyBytes.length + " 字节");
        }

        log.debug("根密钥加载成功，路径: {}", keyPath);
        return keyBytes;
    }

    /**
     * 安全清零密钥字节数组，防止 GC 前内存被读取。
     * <p>
     * 必须在 finally 块中调用，确保异常路径也能清零。
     *
     * @param keyBytes 待清零的密钥字节数组，null 时忽略
     */
    public static void wipe(byte[] keyBytes) {
        if (keyBytes != null) {
            java.util.Arrays.fill(keyBytes, (byte) 0);
        }
    }

    private static void checkFilePermission(Path path) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            // 文件权限不应包含 group/others 的读权限
            if (permissions.contains(PosixFilePermission.GROUP_READ)
                    || permissions.contains(PosixFilePermission.OTHERS_READ)
                    || permissions.contains(PosixFilePermission.GROUP_WRITE)
                    || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                log.warn("根密钥文件权限过宽: {}，建议设置为 400（chmod 400 {}）", path, path);
            }
        } catch (UnsupportedOperationException e) {
            // 非 POSIX 系统（如 Windows）跳过权限检查
            log.debug("当前系统不支持 POSIX 权限检查，跳过根密钥文件权限校验");
        } catch (IOException e) {
            log.warn("无法读取根密钥文件权限信息: {}", path);
        }
    }

    /**
     * 根密钥异常
     */
    public static class RootKeyException extends RuntimeException {
        public RootKeyException(String message) {
            super(message);
        }

        public RootKeyException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
