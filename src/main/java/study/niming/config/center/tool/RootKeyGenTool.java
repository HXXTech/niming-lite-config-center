package study.niming.config.center.tool;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.SecureRandom;

public class RootKeyGenTool {
    public static void main(String[] args) throws Exception {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        Files.write(Paths.get("/secure/root.key"), key);
        System.out.println("root key generated");
    }
}