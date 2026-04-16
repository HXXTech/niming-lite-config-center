package study.niming.config.center.security;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Base64;

public class AesSecureTool {
    private static final String ALG = "AES/CBC/PKCS5Padding";

    public static String encrypt(byte[] key, String plain) throws Exception {
        byte[] iv = new byte[16];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance(ALG);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] ct = cipher.doFinal(plain.getBytes());
        return "v1:" + Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(ct);
    }

    public static String decrypt(byte[] key, String cipherText) throws Exception {
        if (!cipherText.startsWith("v1:")) return cipherText;
        String[] parts = cipherText.split(":");
        byte[] iv = Base64.getDecoder().decode(parts[1]);
        byte[] ct = Base64.getDecoder().decode(parts[2]);
        Cipher cipher = Cipher.getInstance(ALG);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return new String(cipher.doFinal(ct));
    }
}