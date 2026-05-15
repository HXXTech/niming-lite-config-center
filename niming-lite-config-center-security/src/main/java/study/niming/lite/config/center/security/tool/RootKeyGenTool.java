package study.niming.lite.config.center.security.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Set;

/**
 * 根密钥生成工具。
 * <p>
 * 生成符合安全要求的 32 字节随机根密钥文件，自动设置文件权限为 400（仅 POSIX 系统）。
 * <p>
 * 用法：
 * <pre>
 *   java -cp niming-lite-config-center-security-*.jar \
 *       study.niming.lite.config.center.security.tool.RootKeyGenTool \
 *       --output /secure/root.key
 * </pre>
 *
 * @author 襄歌
 */
public class RootKeyGenTool {

    private static final int KEY_LENGTH = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    public static void main(String[] args) {
        String outputPath = parseArgs(args);
        if (outputPath == null) {
            printUsage();
            System.exit(1);
        }

        try {
            generateRootKey(outputPath);
        } catch (Exception e) {
            System.err.println("[ERROR] " + e.getMessage());
            System.exit(1);
        }
    }

    /**
     * 生成根密钥并写入文件。
     *
     * @param outputPath 输出文件路径
     * @throws IOException 写入失败时抛出
     */
    public static void generateRootKey(String outputPath) throws IOException {
        Path path = Paths.get(outputPath);

        // 确保父目录存在
        Path parent = path.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
            System.out.println("[INFO] 创建目录: " + parent);
        }

        // 生成 32 字节随机密钥
        byte[] keyBytes = new byte[KEY_LENGTH];
        SECURE_RANDOM.nextBytes(keyBytes);

        // 写入文件
        Files.write(path, keyBytes);

        // 清零内存中的密钥字节
        java.util.Arrays.fill(keyBytes, (byte) 0);

        // 设置文件权限为 400（仅 POSIX 系统）
        setFilePermission(path);

        System.out.println("[OK] 根密钥已生成: " + outputPath);
        System.out.println("[INFO] 文件大小: " + KEY_LENGTH + " 字节");
        System.out.println("[INFO] 权限已设置为 400（仅所有者可读）");
        System.out.println("[WARN] 请妥善保管此文件，不要提交到代码仓库！");
    }

    /**
     * 设置文件权限为 400（仅 POSIX 系统）。
     */
    private static void setFilePermission(Path path) {
        try {
            Set<PosixFilePermission> permissions = PosixFilePermissions.fromString("r--------");
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException e) {
            // 非 POSIX 系统（如 Windows）跳过权限设置
            System.out.println("[WARN] 当前系统不支持 POSIX 权限设置，请手动确保文件安全");
        } catch (IOException e) {
            System.err.println("[WARN] 设置文件权限失败: " + e.getMessage());
        }
    }

    /**
     * 解析命令行参数。
     *
     * @return 输出路径，解析失败时返回 null
     */
    private static String parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--output".equals(args[i]) || "-o".equals(args[i])) {
                if (i + 1 < args.length) {
                    return args[i + 1];
                }
            }
        }
        return null;
    }

    private static void printUsage() {
        System.out.println("用法: java RootKeyGenTool [选项]");
        System.out.println();
        System.out.println("选项:");
        System.out.println("  --output, -o <路径>   指定根密钥输出文件路径（必填）");
        System.out.println("  --help, -h            显示此帮助信息");
        System.out.println();
        System.out.println("示例:");
        System.out.println("  java -cp security.jar RootKeyGenTool --output /secure/root.key");
        System.out.println();
        System.out.println("安全提示:");
        System.out.println("  1. 生成的密钥文件权限将自动设置为 400（仅所有者可读）");
        System.out.println("  2. 请勿将密钥文件提交到代码仓库");
        System.out.println("  3. 请勿在多台机器间共享同一个根密钥文件");
        System.out.println("  4. 建议通过密钥管理系统（KMS）或 Secret 管理工具分发");
    }
}
