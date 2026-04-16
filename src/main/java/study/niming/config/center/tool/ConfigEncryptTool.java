package study.niming.config.center.tool;

import study.niming.config.center.security.AesSecureTool;
import study.niming.config.center.security.RootKeyLoader;

public class ConfigEncryptTool {
    public static void main(String[] args) throws Exception {
        byte[] root = RootKeyLoader.load();
        String plain = args[0];
        String encrypted = AesSecureTool.encrypt(root, plain);
        System.out.println(encrypted);
        RootKeyLoader.wipe(root);
    }
}