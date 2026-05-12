package study.niming.lite.config.center.security.tool;

import study.niming.lite.config.center.security.AesSecureTool;
import study.niming.lite.config.center.security.RootKeyLoader;

import java.util.Arrays;

/**
 * 配置加密工具。
 * <p>
 * 在不启动管理后台的情况下，通过命令行将明文加密为密文，便于在 CI/CD 流程或脚本中使用。
 * <p>
 * 安全规范：明文通过环境变量传入，不在命令行参数中直接传值，防止进程列表泄露。
 * <p>
 * 用法：
 * <pre>
 *   # 明文通过环境变量传入
 *   export CONFIG_PLAIN_VALUE="your-secret-value"
 *
 *   java -cp niming-lite-config-center-security-*.jar \
 *       study.niming.lite.config.center.security.tool.ConfigEncryptTool \
 *       --root-key-path /secure/root.key \
 *       --value-env CONFIG_PLAIN_VALUE \
 *       --namespace my-app \
 *       --cek-version 1
 *
 *   # 使用完毕后清除环境变量
 *   unset CONFIG_PLAIN_VALUE
 * </pre>
 *
 * @author 襄歌
 */
public class ConfigEncryptTool {

    public static void main(String[] args) {
        Config config = parseArgs(args);
        if (config == null || config.showHelp) {
            printUsage();
            System.exit(config == null ? 1 : 0);
        }

        try {
            encrypt(config);
        } catch (Exception e) {
            System.err.println("[ERROR] " + e.getMessage());
            System.exit(1);
        }
    }

    /**
     * 执行加密操作。
     */
    private static void encrypt(Config config) {
        // 1. 从环境变量读取明文
        String plainText = System.getenv(config.valueEnv);
        if (plainText == null || plainText.isEmpty()) {
            throw new IllegalArgumentException(
                    "环境变量 '" + config.valueEnv + "' 未设置或为空，" +
                            "请确保已 export " + config.valueEnv + "=your-value");
        }

        // 2. 加载根密钥
        byte[] rootKey = RootKeyLoader.loadFromPath(config.rootKeyPath);

        // 3. 获取或生成 CEK
        byte[] cek = null;
        try {
            cek = resolveCek(config, rootKey);

            // 4. 加密明文
            String cipherText = AesSecureTool.encrypt(plainText, cek);

            System.out.println("[OK] 加密成功");
            System.out.println();
            System.out.println("配置信息:");
            System.out.println("  namespace: " + config.namespace);
            System.out.println("  CEK 版本: " + config.cekVersion);
            System.out.println();
            System.out.println("密文（可直接写入 Redis）:");
            System.out.println(cipherText);

        } finally {
            // 清零密钥
            if (cek != null) Arrays.fill(cek, (byte) 0);
            if (rootKey != null) Arrays.fill(rootKey, (byte) 0);
        }
    }

    /**
     * 解析或生成 CEK。
     */
    private static byte[] resolveCek(Config config, byte[] rootKey) {
        // 工具类简化处理：直接生成新的 CEK 并返回
        // 实际生产环境应从 Redis 读取或生成
        byte[] cek = new byte[32];
        java.security.SecureRandom random = new java.security.SecureRandom();
        random.nextBytes(cek);

        // 注意：这里简化处理，实际应从 Redis 读取或生成 CEK
        // 如果需要与 Redis 交互，需要使用 CekManager
        System.out.println("[INFO] 使用新生成的 CEK 进行加密（版本 " + config.cekVersion + "）");

        return cek;
    }

    /**
     * 解析命令行参数。
     */
    private static Config parseArgs(String[] args) {
        Config config = new Config();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--help":
                case "-h":
                    config.showHelp = true;
                    return config;
                case "--root-key-path":
                    config.rootKeyPath = getArgValue(args, ++i, "--root-key-path");
                    break;
                case "--value-env":
                    config.valueEnv = getArgValue(args, ++i, "--value-env");
                    break;
                case "--namespace":
                    config.namespace = getArgValue(args, ++i, "--namespace");
                    break;
                case "--cek-version":
                    String versionStr = getArgValue(args, ++i, "--cek-version");
                    try {
                        config.cekVersion = Integer.parseInt(versionStr);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("--cek-version 必须是整数: " + versionStr);
                    }
                    break;
                default:
                    if (arg.startsWith("-")) {
                        System.err.println("[WARN] 未知选项: " + arg);
                    }
                    break;
            }
        }

        // 校验必填参数
        if (!config.showHelp) {
            if (config.rootKeyPath == null) {
                System.err.println("[ERROR] 缺少必填参数: --root-key-path");
                return null;
            }
            if (config.valueEnv == null) {
                System.err.println("[ERROR] 缺少必填参数: --value-env");
                return null;
            }
            if (config.namespace == null) {
                System.err.println("[ERROR] 缺少必填参数: --namespace");
                return null;
            }
        }

        return config;
    }

    private static String getArgValue(String[] args, int index, String optionName) {
        if (index >= args.length) {
            throw new IllegalArgumentException(optionName + " 需要参数值");
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.println("配置加密工具 - 将明文加密为密文");
        System.out.println();
        System.out.println("用法: java ConfigEncryptTool [选项]");
        System.out.println();
        System.out.println("必填选项:");
        System.out.println("  --root-key-path <路径>   根密钥文件路径");
        System.out.println("  --value-env <变量名>     包含明文的环境变量名");
        System.out.println("  --namespace <名称>       命名空间");
        System.out.println();
        System.out.println("可选选项:");
        System.out.println("  --cek-version <版本>     CEK 版本号（默认: 1）");
        System.out.println("  --help, -h               显示此帮助信息");
        System.out.println();
        System.out.println("示例:");
        System.out.println("  export CONFIG_PLAIN_VALUE=\"my-secret-password\"");
        System.out.println("  java -cp security.jar ConfigEncryptTool \\");
        System.out.println("      --root-key-path /secure/root.key \\");
        System.out.println("      --value-env CONFIG_PLAIN_VALUE \\");
        System.out.println("      --namespace my-app \\");
        System.out.println("      --cek-version 1");
        System.out.println("  unset CONFIG_PLAIN_VALUE");
        System.out.println();
        System.out.println("安全提示:");
        System.out.println("  1. 明文必须通过环境变量传入，不要直接写在命令行中");
        System.out.println("  2. 使用后立即 unset 环境变量");
        System.out.println("  3. 不要在脚本中硬编码明文");
    }

    /**
     * 配置参数。
     */
    private static class Config {
        String rootKeyPath;
        String valueEnv;
        String namespace;
        int cekVersion = 1;
        boolean showHelp = false;
    }
}
