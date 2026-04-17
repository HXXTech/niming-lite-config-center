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
 * 安全规范：
 * <ul>
 *   <li>根密钥必须以 byte[] 形式使用，禁止转为 String</li>
 *   <li>调用方使用完毕后必须在 finally 块中调用 {@link #wipe(byte[])} 清零</li>
 *   <li>任何异常日志不得包含密钥内容</li>
 * </ul>
 */
public class RootKeyLoader {

    private static final Logger log = LoggerFactory.getLogger(RootKeyLoader.class);

    /** 默认根密钥路径 */
    private static final String DEFAULT_KEY_PATH = "/secure/root.key";

    /** JVM 参数名 */
    private static final String JVM_PARAM = "config.root.key.path";

    /** AES-256 要求密钥长度为 32 字节 */
    private static final int REQUIRED_KEY_LENGTH = 32;

    private RootKeyLoader() {
    }

    /**
     * 加载根密钥。
     * <p>
     * 优先级：JVM 参数 {@code -Dconfig.root.key.path=} > 默认路径 {@code /secure/root.key}
     *
     * @return 32 字节根密钥，调用方使用后必须调用 {@link #wipe(byte[])} 清零
     * @throws RootKeyException 密钥文件不存在、权限不足或长度不符时抛出
     */
    public static byte[] load() {
        String keyPath = System.getProperty(JVM_PARAM, DEFAULT_KEY_PATH);
        return loadFromPath(keyPath);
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
                    + "，请通过 -D" + JVM_PARAM + "= 指定正确路径");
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
