package study.niming.config.center.security;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

public class RootKeyLoader {
    public static byte[] load() {
        try {
            String path = System.getProperty("config.root.key.path");
            byte[] key = Files.readAllBytes(Paths.get(path));
            if (key.length != 32) throw new RuntimeException("root key must 32 bytes");
            return key;
        } catch (Exception e) {
            throw new RuntimeException("load root key failed", e);
        }
    }

    public static void wipe(byte[] arr) {
        if (arr != null) Arrays.fill(arr, (byte) 0);
    }
}