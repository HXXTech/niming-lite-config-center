package study.niming.lite.config.center.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

/**
 * 根密钥生成工具。
 * <p>
 * 用法：
 * <pre>
 * java -cp niming-config-tool.jar study.niming.lite.config.center.tool.RootKeyGenTool \
 *   --output /secure/root.key
 * </pre>
 * 生成 32 字节随机根密钥，自动设置文件权限为 400。
 */
public class RootKeyGenTool {

    private static final int KEY_LENGTH = 32;

    public static void main(String[] args) throws IOException {
        String outputPath = parseArg(args, "--output", "/secure/root.key");

        Path path = Paths.get(outputPath);

        // 确保父目录存在
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }

        // 检查文件是否已存在
        if (Files.exists(path)) {
            System.err.println("[WARN] 根密钥文件已存在: " + outputPath);
            System.err.println("[WARN] 如需重新生成，请先手动删除旧文件（注意：旧密钥加密的 CEK 将无法解密）");
            System.exit(1);
        }

        // 生成随机密钥
        byte[] keyBytes = new byte[KEY_LENGTH];
        new SecureRandom().nextBytes(keyBytes);

        try {
            Files.write(path, keyBytes);

            // 设置文件权限为 400（仅所有者可读）
            try {
                Set<PosixFilePermission> permissions = EnumSet.of(PosixFilePermission.OWNER_READ);
                Files.setPosixFilePermissions(path, permissions);
                System.out.println("[OK] 根密钥已生成: " + outputPath + "（权限已设置为 400）");
            } catch (UnsupportedOperationException e) {
                System.out.println("[OK] 根密钥已生成: " + outputPath);
                System.out.println("[WARN] 当前系统不支持 POSIX 权限设置，请手动执行: chmod 400 " + outputPath);
            }
        } finally {
            Arrays.fill(keyBytes, (byte) 0);
        }
    }

    private static String parseArg(String[] args, String name, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }
}
