package study.niming.lite.config.center.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 加密配置加载入口。
 * <p>
 * 负责从配置源读取密文，通过 {@link CekManager} 解密后返回明文。
 * 对 {@link study.niming.lite.config.center.core.ConfigInjector} 屏蔽加解密细节。
 *
 * @author sanyecao
 */
public class SecureConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(SecureConfigLoader.class);

    private final CekManager cekManager;

    public SecureConfigLoader(CekManager cekManager) {
        this.cekManager = cekManager;
    }

    /**
     * 解密配置值。
     * <p>
     * 若传入的值不是密文格式（不以 {@code v1:} 开头），直接返回原值（兼容明文默认值场景）。
     *
     * @param rawValue 从配置源读取的原始值（密文或明文默认值）
     * @param key      配置 Key（仅用于日志，不打印值）
     * @return 解密后的明文，rawValue 为 null 时返回 null
     */
    public String decrypt(String rawValue, String key) {
        if (rawValue == null) {
            return null;
        }

        // 不是密文格式，直接返回（如默认值场景）
        if (!AesSecureTool.isCipherText(rawValue)) {
            log.debug("配置 [{}] 不是密文格式，直接使用原值", key);
            return rawValue;
        }

        try {
            return cekManager.decryptWithFallback(rawValue);
        } catch (Exception e) {
            // 不在日志中打印密文内容
            throw new SecureConfigException("配置 [" + key + "] 解密失败: " + e.getMessage(), e);
        }
    }

    /**
     * 加密明文配置值（供运维工具调用）。
     *
     * @param plainText 明文
     * @return 格式化密文
     */
    public String encrypt(String plainText) {
        byte[] cek = null;
        try {
            cek = cekManager.getCurrentCek();
            return AesSecureTool.encrypt(plainText, cek);
        } finally {
            if (cek != null) {
                java.util.Arrays.fill(cek, (byte) 0);
            }
        }
    }

    /**
     * 加密配置异常
     */
    public static class SecureConfigException extends RuntimeException {
        public SecureConfigException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
