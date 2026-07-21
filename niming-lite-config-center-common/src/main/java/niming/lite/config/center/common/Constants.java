package niming.lite.config.center.common;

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

    /** CEK 轮换时最多回退的历史版本数量 */
    public static final int CEK_MAX_FALLBACK_VERSION_COUNT = 2;

    // ---- 应用注册 ----

    /** 应用准入记录 Key 前缀，完整格式: config-center:app:{namespace} */
    public static final String APP_REG_KEY_PREFIX = "config-center:app:";

    /** 系统 DB 索引（DB0 存储注册信息和 CEK） */
    public static final int SYSTEM_DB_INDEX = 0;

    /**
     * 构建应用准入记录的 Redis key。
     *
     * @param namespace 命名空间
     * @return 完整 Redis key，如 {@code config-center:app:mail-box}
     */
    public static String buildAppRegKey(String namespace) {
        return APP_REG_KEY_PREFIX + namespace;
    }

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
