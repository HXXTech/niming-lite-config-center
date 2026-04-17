package study.niming.lite.config.center.tool;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.security.AesSecureTool;
import study.niming.lite.config.center.security.CekManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * CEK 轮换工具。
 * <p>
 * 用法：
 * <pre>
 * # Redis 密码通过 --redis-password-env 指定环境变量名，工具内部读取，不在命令行中传值
 * java -cp niming-config-tool.jar study.niming.lite.config.center.tool.CekRotateTool \
 *   --root-key-path /secure/root.key \
 *   --redis-host 127.0.0.1 \
 *   --redis-port 6379 \
 *   --redis-password-env CONFIG_CENTER_REDIS_PASSWORD \
 *   --namespace your-app-name \
 *   --current-version 1
 * </pre>
 * 自动完成：新 CEK 生成 → 历史密文重加密 → 版本号提示更新。
 * <p>
 * 注意：扫描 Redis Key 使用 SCAN 命令（分批迭代），不使用 KEYS，避免阻塞 Redis。
 */
public class CekRotateTool {

    /** SCAN 每批返回的 Key 数量 */
    private static final int SCAN_BATCH_SIZE = 100;

    public static void main(String[] args) {
        String rootKeyPath = parseArg(args, "--root-key-path", null);
        String redisHost = parseArg(args, "--redis-host", "127.0.0.1");
        int redisPort = Integer.parseInt(parseArg(args, "--redis-port", "6379"));
        String redisPasswordEnv = parseArg(args, "--redis-password-env", null);
        String namespace = parseArg(args, "--namespace", "default");
        int currentVersion = Integer.parseInt(parseArg(args, "--current-version", "1"));

        if (rootKeyPath == null) {
            System.err.println("[ERROR] 缺少参数: --root-key-path");
            System.exit(1);
        }

        // Redis 密码从环境变量读取，不从命令行参数读取
        String redisPassword = redisPasswordEnv != null ? System.getenv(redisPasswordEnv) : null;

        System.out.println("[INFO] 开始 CEK 轮换，namespace=" + namespace
                + ", 当前版本=" + currentVersion + ", 新版本=" + (currentVersion + 1));

        LettuceConnectionFactory connectionFactory = null;
        try {
            // 建立 Redis 连接
            connectionFactory = buildRedisConnection(redisHost, redisPort, redisPassword);
            StringRedisTemplate redisTemplate = new StringRedisTemplate(connectionFactory);

            CekManager cekManager = new CekManager(redisTemplate, namespace, currentVersion);
            int newVersion = currentVersion + 1;

            // Step 1: 生成新 CEK 并存储
            System.out.println("[STEP 1] 生成新 CEK 版本 " + newVersion + "...");
            cekManager.generateAndStoreCek(newVersion);
            System.out.println("[STEP 1] 完成");

            // Step 2: 重新加密所有密文配置
            System.out.println("[STEP 2] 重新加密所有密文配置（使用 SCAN 分批扫描，不阻塞 Redis）...");
            reEncryptAllConfigs(redisTemplate, cekManager, namespace, currentVersion, newVersion);
            System.out.println("[STEP 2] 完成");

            // Step 3: 提示更新版本号
            System.out.println("[STEP 3] 请将 config.center.cek.current-version 更新为: " + newVersion);
            System.out.println("[STEP 3] 旧版本 CEK(" + currentVersion + ") 将在 24h 后可安全删除");
            System.out.println("[OK] CEK 轮换完成！");

        } catch (Exception e) {
            System.err.println("[ERROR] CEK 轮换失败: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        } finally {
            if (connectionFactory != null) {
                connectionFactory.destroy();
            }
        }
    }

    /**
     * 使用 SCAN 命令分批扫描 namespace 下所有 Key，对密文配置执行重加密。
     * <p>
     * 相比 KEYS 命令，SCAN 是非阻塞的增量迭代，不会影响 Redis 正常服务。
     */
    private static void reEncryptAllConfigs(StringRedisTemplate redisTemplate,
                                             CekManager cekManager,
                                             String namespace,
                                             int oldVersion,
                                             int newVersion) {
        String pattern = namespace + ":*";
        ScanOptions scanOptions = ScanOptions.scanOptions()
                .match(pattern)
                .count(SCAN_BATCH_SIZE)
                .build();

        // 收集所有匹配的 Key（SCAN 是游标迭代，需要遍历完整）
        List<String> keys = new ArrayList<>();
        try (Cursor<byte[]> cursor = redisTemplate.getConnectionFactory()
                .getConnection()
                .scan(scanOptions)) {
            while (cursor.hasNext()) {
                keys.add(new String(cursor.next()));
            }
        } catch (Exception e) {
            System.err.println("[ERROR] SCAN 扫描 Key 失败: " + e.getMessage());
            return;
        }

        if (keys.isEmpty()) {
            System.out.println("  未找到需要重加密的配置 Key");
            return;
        }

        System.out.println("  共扫描到 " + keys.size() + " 个 Key，开始过滤并重加密...");
        int count = 0;
        int skipped = 0;

        for (String key : keys) {
            // 跳过 CEK 相关 Key
            if (key.contains(":cek:")) {
                skipped++;
                continue;
            }

            String value = redisTemplate.opsForValue().get(key);
            if (value == null || !AesSecureTool.isCipherText(value)) {
                skipped++;
                continue;
            }

            byte[] oldCek = null;
            byte[] newCek = null;
            try {
                // 用旧 CEK 解密
                oldCek = cekManager.getCek(oldVersion);
                if (oldCek == null) {
                    System.err.println("  [WARN] 旧版本 CEK(" + oldVersion + ") 不存在，跳过 key=" + key);
                    skipped++;
                    continue;
                }
                String plainText = AesSecureTool.decrypt(value, oldCek);

                // 用新 CEK 重新加密
                newCek = cekManager.getCek(newVersion);
                String newCipherText = AesSecureTool.encrypt(plainText, newCek);

                redisTemplate.opsForValue().set(key, newCipherText);
                count++;
                System.out.println("  [OK] 重加密: " + key);
            } catch (Exception e) {
                System.err.println("  [ERROR] 重加密失败，key=" + key + ", 原因: " + e.getMessage());
            } finally {
                if (oldCek != null) Arrays.fill(oldCek, (byte) 0);
                if (newCek != null) Arrays.fill(newCek, (byte) 0);
            }
        }
        System.out.println("  共重加密 " + count + " 个配置项，跳过 " + skipped + " 个");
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

    private static String parseArg(String[] args, String name, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }
}
