package study.niming.lite.config.center.tool;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.security.CekManager;

import java.util.Arrays;

/**
 * 配置值加密工具（运维人员新增敏感配置时使用）。
 * <p>
 * 用法：
 * <pre>
 * # 待加密的明文通过环境变量传入，不在命令行中直接传值
 * export CONFIG_PLAIN_VALUE="your-plain-text-secret"
 *
 * java -cp niming-config-tool.jar study.niming.lite.config.center.tool.ConfigEncryptTool \
 *   --root-key-path /secure/root.key \
 *   --value-env CONFIG_PLAIN_VALUE \
 *   --namespace your-app-name \
 *   --cek-version 1 \
 *   --redis-host 127.0.0.1 \
 *   --redis-port 6379 \
 *   --redis-password-env CONFIG_CENTER_REDIS_PASSWORD
 *
 * unset CONFIG_PLAIN_VALUE
 * </pre>
 * 输出密文格式：{@code v1:{Base64(IV)}:{Base64(CipherText)}}
 * 将密文写入 Redis 对应 Key 即可。
 * <p>
 * 加密使用 CEK（从 Redis 读取），与运行时解密体系完全一致，产出的密文可直接用于生产。
 */
public class ConfigEncryptTool {

    public static void main(String[] args) {
        String rootKeyPath      = parseArg(args, "--root-key-path", null);
        String valueEnvName     = parseArg(args, "--value-env", null);
        String namespace        = parseArg(args, "--namespace", "default");
        int    cekVersion       = Integer.parseInt(parseArg(args, "--cek-version", "1"));
        String redisHost        = parseArg(args, "--redis-host", "127.0.0.1");
        int    redisPort        = Integer.parseInt(parseArg(args, "--redis-port", "6379"));
        String redisPasswordEnv = parseArg(args, "--redis-password-env", null);

        // 参数校验
        if (rootKeyPath == null) {
            System.err.println("[ERROR] 缺少参数: --root-key-path");
            printUsage();
            System.exit(1);
        }
        if (valueEnvName == null) {
            System.err.println("[ERROR] 缺少参数: --value-env（指定包含明文的环境变量名）");
            printUsage();
            System.exit(1);
        }

        // 从环境变量读取明文，不从命令行参数读取
        String plainText = System.getenv(valueEnvName);
        if (plainText == null || plainText.isEmpty()) {
            System.err.println("[ERROR] 环境变量 " + valueEnvName + " 未设置或为空");
            System.exit(1);
        }

        // Redis 密码从环境变量读取
        String redisPassword = redisPasswordEnv != null ? System.getenv(redisPasswordEnv) : null;

        // 设置根密钥路径（供 RootKeyLoader 使用）
        System.setProperty("config.root.key.path", rootKeyPath);

        LettuceConnectionFactory connectionFactory = null;
        byte[] cek = null;
        try {
            // 连接 Redis，读取 CEK
            connectionFactory = buildRedisConnection(redisHost, redisPort, redisPassword);
            StringRedisTemplate redisTemplate = new StringRedisTemplate(connectionFactory);

            CekManager cekManager = new CekManager(redisTemplate, namespace, cekVersion);
            cek = cekManager.getCek(cekVersion);
            if (cek == null) {
                System.err.println("[ERROR] CEK 版本 " + cekVersion + " 不存在于 Redis，"
                        + "请先运行 CekRotateTool 初始化 CEK，或检查 --namespace/--cek-version 参数");
                System.exit(1);
            }

            // 用 CEK 加密，与运行时解密体系完全一致
            String cipherText = study.niming.lite.config.center.security.AesSecureTool.encrypt(plainText, cek);
            System.out.println("[OK] 加密成功（使用 CEK 版本 " + cekVersion + "），密文如下（请将其写入 Redis 对应 Key）：");
            System.out.println(cipherText);

        } catch (Exception e) {
            System.err.println("[ERROR] 加密失败: " + e.getMessage());
            System.exit(1);
        } finally {
            if (cek != null) Arrays.fill(cek, (byte) 0);
            if (connectionFactory != null) connectionFactory.destroy();
        }
    }

    private static LettuceConnectionFactory buildRedisConnection(
            String host, int port, String password) {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        if (password != null && !password.isEmpty()) {
            config.setPassword(password);
        }
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        return factory;
    }

    private static void printUsage() {
        System.out.println("用法:");
        System.out.println("  export CONFIG_PLAIN_VALUE=\"your-secret\"");
        System.out.println("  java -cp niming-config-tool.jar "
                + ConfigEncryptTool.class.getName()
                + " --root-key-path /secure/root.key"
                + " --value-env CONFIG_PLAIN_VALUE"
                + " --namespace your-app"
                + " --cek-version 1"
                + " --redis-host 127.0.0.1"
                + " --redis-port 6379"
                + " [--redis-password-env CONFIG_CENTER_REDIS_PASSWORD]");
        System.out.println("  unset CONFIG_PLAIN_VALUE");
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
