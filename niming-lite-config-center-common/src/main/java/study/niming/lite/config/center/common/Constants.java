package study.niming.lite.config.center.common;

/**
 * 跨模块共享的常量定义。
 * <p>
 * 本类不依赖 Spring，可在 {@code EnvironmentPostProcessor} 等早期引导阶段安全使用。
 *
 * @author sanyecao
 * @since 2.1.0
 */
public final class Constants {

    private Constants() {
    }

    // ---- 本地缓存 ----

    /** 本地缓存子路径（相对于 user.home），用于存放配置降级缓存文件 */
    public static final String LOCAL_CACHE_SUB_PATH = ".niming-lite-config-center/cache";

    /** 本地缓存明文文件名 */
    public static final String PLAIN_CACHE_FILE_NAME = "config-plain.yml";

    /** 本地缓存密文文件名（存储加密后的密文，不解密） */
    public static final String SECURE_CACHE_FILE_NAME = "config-secure.yml";

    // ---- CEK 存储 ----

    /** CEK 在 Redis 中的 key 前缀，完整格式：{@code {namespace}:cek:{version}} */
    public static final String CEK_REDIS_KEY_PREFIX = "cek:";

    /** CEK 轮换时最多回退的历史版本数量 */
    public static final int CEK_MAX_FALLBACK_VERSION_COUNT = 2;

    /**
     * 获取默认本地缓存目录的绝对路径。
     * <p>
     * 路径为 {@code {user.home}/.niming-lite-config-center/cache}。
     *
     * @return 缓存目录绝对路径
     */
    public static String getDefaultLocalCacheDir() {
        return System.getProperty("user.home") + "/" + LOCAL_CACHE_SUB_PATH;
    }
}
