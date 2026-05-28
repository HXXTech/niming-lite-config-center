package study.niming.lite.config.center.security;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * AES-256-CBC 加解密工具。
 * <p>
 * 密文格式：{@code v1:{Base64(IV)}:{Base64(CipherText)}}
 * <ul>
 *   <li>{@code v1} —— 版本前缀，用于后续算法升级时的兼容识别</li>
 *   <li>{@code Base64(IV)} —— 16 字节随机 IV 的 Base64 编码</li>
 *   <li>{@code Base64(CipherText)} —— AES 加密后密文的 Base64 编码</li>
 * </ul>
 *
 * @author sanyecao
 */
public class AesSecureTool {

    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/CBC/PKCS5Padding";
    private static final int IV_LENGTH = 16;
    private static final String CIPHER_VERSION = "v1";
    private static final int AES_KEY_LENGTH = 32;
    private static final int CIPHER_TEXT_PARTS = 3;
    /**
     * 密文各段之间的分隔符。
     * <p>
     * <b>安全约束</b>：必须选用 Base64 字符集（{@code A-Z a-z 0-9 + / =}）之外的字符，
     * 否则 {@link #decrypt} 中的 {@code split(SEPARATOR, 3)} 会误分割 IV 或密文部分，
     * 导致解密失败或安全漏洞。当前使用 {@code ":"} 满足此约束。
     */
    private static final String SEPARATOR = ":";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private AesSecureTool() {
    }

    /**
     * 加密明文，返回格式化密文字符串。
     *
     * @param plainText 明文（UTF-8）
     * @param keyBytes  32 字节 AES 密钥，调用方负责使用后清零
     * @return 格式化密文：{@code v1:{Base64(IV)}:{Base64(CipherText)}}
     */
    public static String encrypt(String plainText, byte[] keyBytes) {
        if (plainText == null) {
            throw new IllegalArgumentException("明文不能为 null");
        }
        validateKey(keyBytes);

        byte[] iv = generateIv();
        byte[] cipherBytes = null;
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(keyBytes, ALGORITHM),
                    new IvParameterSpec(iv));
            cipherBytes = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            return CIPHER_VERSION + SEPARATOR
                    + Base64.getEncoder().encodeToString(iv) + SEPARATOR
                    + Base64.getEncoder().encodeToString(cipherBytes);
        } catch (Exception e) {
            throw new AesException("加密失败", e);
        } finally {
            Arrays.fill(iv, (byte) 0);
            if (cipherBytes != null) {
                Arrays.fill(cipherBytes, (byte) 0);
            }
        }
    }

    /**
     * 解密密文字符串，返回明文。
     *
     * @param cipherText 格式化密文：{@code v1:{Base64(IV)}:{Base64(CipherText)}}
     * @param keyBytes   32 字节 AES 密钥，调用方负责使用后清零
     * @return 明文字符串
     */
    public static String decrypt(String cipherText, byte[] keyBytes) {
        if (cipherText == null || cipherText.isEmpty()) {
            throw new IllegalArgumentException("密文不能为空");
        }
        validateKey(keyBytes);

        String[] parts = cipherText.split(SEPARATOR, CIPHER_TEXT_PARTS);
        if (parts.length != CIPHER_TEXT_PARTS) {
            throw new AesException("密文格式不合法，期望格式: v1:{IV}:{CipherText}，实际: [已脱敏]");
        }
        if (!CIPHER_VERSION.equals(parts[0])) {
            throw new AesException("不支持的密文版本: " + parts[0]);
        }

        byte[] iv = null;
        byte[] cipherBytes = null;
        byte[] plainBytes = null;
        try {
            iv = Base64.getDecoder().decode(parts[1]);
            cipherBytes = Base64.getDecoder().decode(parts[2]);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec(keyBytes, ALGORITHM),
                    new IvParameterSpec(iv));
            plainBytes = cipher.doFinal(cipherBytes);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (AesException e) {
            throw e;
        } catch (Exception e) {
            throw new AesException("解密失败，请检查密钥是否正确", e);
        } finally {
            if (iv != null) {
                Arrays.fill(iv, (byte) 0);
            }
            if (cipherBytes != null) {
                Arrays.fill(cipherBytes, (byte) 0);
            }
            if (plainBytes != null) {
                Arrays.fill(plainBytes, (byte) 0);
            }
        }
    }

    /**
     * 判断字符串是否为本组件生成的密文格式（{@code v1:...}）。
     */
    public static boolean isCipherText(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String[] parts = value.split(SEPARATOR, CIPHER_TEXT_PARTS);
        return parts.length == CIPHER_TEXT_PARTS && CIPHER_VERSION.equals(parts[0]);
    }

    private static byte[] generateIv() {
        byte[] iv = new byte[IV_LENGTH];
        SECURE_RANDOM.nextBytes(iv);
        return iv;
    }

    private static void validateKey(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != AES_KEY_LENGTH) {
            throw new IllegalArgumentException("AES-256 密钥长度必须为 32 字节");
        }
    }

    public static class AesException extends RuntimeException {
        public AesException(String message) {
            super(message);
        }

        public AesException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
