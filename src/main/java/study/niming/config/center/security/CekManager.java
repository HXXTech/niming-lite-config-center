package study.niming.config.center.security;

import org.springframework.data.redis.core.RedisTemplate;
import java.util.Base64;

public class CekManager {
    private final RedisTemplate<String, String> redisTemplate;
    private byte[] cek;

    public CekManager(RedisTemplate<String, String> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void init() {
        byte[] root = RootKeyLoader.load();
        try {
            String cipher = redisTemplate.opsForValue().get("config.encrypt.cek");
            String plain = AesSecureTool.decrypt(root, cipher);
            this.cek = Base64.getDecoder().decode(plain);
        } catch (Exception e) {
            throw new RuntimeException("cek init failed", e);
        } finally {
            RootKeyLoader.wipe(root);
        }
    }

    public String decrypt(String cipher) {
        try {
            return AesSecureTool.decrypt(cek, cipher);
        } catch (Exception e) {
            return cipher;
        }
    }
}