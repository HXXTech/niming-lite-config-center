package study.niming.lite.config.center.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * CEK（配置加密密钥）管理器。
 * <p>
 * 密钥层级：RootKey 加密 CEK，CEK 加密实际配置值。
 * <p>
 * 存储格式：Key = {@code {namespace}:cek:{version}}，Value = RootKey 加密后的 CEK 密文。
 * 具体存储后端由 {@link CekStore} 接口抽象，默认实现为 Redis。
 * <p>
 * 轮换策略：过渡期内同时支持新旧版本 CEK 解密，保证滚动发布期间各实例均可正常工作。
 * <p>
 * <b>根密钥隔离</b>：支持两种根密钥加载模式：
 * <ul>
 *   <li>全局单一模式（默认）：通过 {@link RootKeyLoader#load()} 加载，
 *       由 JVM 参数 {@code -Dconfig.root.key.path=} 控制。</li>
 *   <li>按 namespace 隔离模式：构造时传入 {@code rootKeyPath}（精确路径）或
 *       {@code keyDir}（目录，按 {@code {dir}/{namespace}.key} 查找），
 *       不同 namespace 的 CekManager 使用各自独立的 root.key 加解密 CEK。</li>
 * </ul>
 */
public class CekManager {

    private static final Logger log = LoggerFactory.getLogger(CekManager.class);

    private static final String CEK_KEY_PREFIX = "cek:";
    private static final int CEK_LENGTH = 32;

    /** 根密钥短时缓存有效期（ms），到期后重新从文件加载 */
    private static final long ROOT_KEY_CACHE_TTL_MS = 5 * 60 * 1000L; // 5 分钟

    private final CekStore cekStore;
    private final String namespace;
    private volatile int currentVersion;

    /**
     * 根密钥加载策略：
     * <ul>
     *   <li>非 null → 使用该精确路径加载（按 namespace 隔离模式）</li>
     *   <li>null   → 使用 {@link RootKeyLoader#load()} 全局单一模式</li>
     * </ul>
     */
    private final String rootKeyPath;

    /** CEK 内存缓存，避免每次解密都访问存储后端 */
    private final ConcurrentHashMap<Integer, byte[]> cekCache = new ConcurrentHashMap<>();

    /** 根密钥短时缓存（内容），过期后自动清除 */
    private volatile byte[] cachedRootKey = null;
    /** 根密钥缓存过期时间戳（ms） */
    private volatile long rootKeyCacheExpireAt = 0L;
    /** 根密钥缓存读写锁 */
    private final ReentrantLock rootKeyLock = new ReentrantLock();

    /**
     * 构造 CekManager（全局单一根密钥模式）。
     * <p>
     * 根密钥通过 {@link RootKeyLoader#load()} 加载，
     * 由 JVM 参数 {@code -Dconfig.root.key.path=} 控制。
     *
     * @param cekStore       CEK 存储后端
     * @param namespace      namespace 名称
     * @param currentVersion 当前 CEK 版本号
     */
    public CekManager(CekStore cekStore, String namespace, int currentVersion) {
        this(cekStore, namespace, currentVersion, null);
    }

    /**
     * 构造 CekManager（按 namespace 隔离根密钥模式）。
     * <p>
     * 当 {@code rootKeyPath} 非 null 时，该 CekManager 实例使用指定路径的 root.key，
     * 与其他 namespace 的 CekManager 完全隔离，互不影响。
     *
     * @param cekStore       CEK 存储后端
     * @param namespace      namespace 名称
     * @param currentVersion 当前 CEK 版本号
     * @param rootKeyPath    该 namespace 专属的根密钥文件路径；
     *                       为 null 时退化为全局单一根密钥模式
     */
    public CekManager(CekStore cekStore, String namespace, int currentVersion, String rootKeyPath) {
        this.cekStore = cekStore;
        this.namespace = namespace;
        this.currentVersion = currentVersion;
        this.rootKeyPath = rootKeyPath;
    }

    /**
     * 获取当前版本 CEK（明文字节，调用方使用后必须清零）。
     *
     * @return 32 字节 CEK
     */
    public byte[] getCurrentCek() {
        return getCek(currentVersion);
    }

    /**
     * 获取指定版本 CEK（明文字节，调用方使用后必须清零）。
     *
     * @param version CEK 版本号
     * @return 32 字节 CEK，不存在时返回 null
     */
    public byte[] getCek(int version) {
        // 从缓存中取副本，避免调用方清零影响缓存
        byte[] cached = cekCache.get(version);
        if (cached != null) {
            return Arrays.copyOf(cached, cached.length);
        }

        // 从存储后端加载
        String storeKey = buildCekKey(version);
        String cekCipherText = cekStore.get(storeKey);
        if (cekCipherText == null) {
            log.warn("CEK 版本 {} 不存在，Key: {}", version, storeKey);
            return null;
        }

        byte[] rootKey = null;
        byte[] cekBytes = null;
        try {
            rootKey = loadRootKey();
            String cekPlain = AesSecureTool.decrypt(cekCipherText, rootKey);
            cekBytes = Base64.getDecoder().decode(cekPlain);

            // 缓存副本
            cekCache.put(version, Arrays.copyOf(cekBytes, cekBytes.length));
            log.debug("CEK 版本 {} 加载成功", version);
            return Arrays.copyOf(cekBytes, cekBytes.length);
        } finally {
            // 根密钥由缓存管理，此处不清零（缓存到期后统一清零）
            if (cekBytes != null) Arrays.fill(cekBytes, (byte) 0);
        }
    }

    /**
     * 使用当前 CEK 解密配置值，若失败则依次尝试旧版本（过渡期兼容）。
     *
     * @param cipherText 配置密文
     * @return 解密后的明文
     */
    public String decryptWithFallback(String cipherText) {
        // 优先尝试当前版本
        byte[] cek = null;
        try {
            cek = getCurrentCek();
            if (cek != null) {
                return AesSecureTool.decrypt(cipherText, cek);
            }
        } catch (Exception e) {
            log.debug("当前版本 CEK({}) 解密失败，尝试旧版本", currentVersion);
        } finally {
            if (cek != null) Arrays.fill(cek, (byte) 0);
        }

        // 尝试旧版本（过渡期兼容，最多回退 2 个版本）
        for (int v = currentVersion - 1; v >= Math.max(1, currentVersion - 2); v--) {
            byte[] oldCek = null;
            try {
                oldCek = getCek(v);
                if (oldCek != null) {
                    String result = AesSecureTool.decrypt(cipherText, oldCek);
                    log.info("使用旧版本 CEK({}) 解密成功，建议更新密文至当前版本 CEK({})", v, currentVersion);
                    return result;
                }
            } catch (Exception ex) {
                log.debug("旧版本 CEK({}) 解密失败", v);
            } finally {
                if (oldCek != null) Arrays.fill(oldCek, (byte) 0);
            }
        }

        throw new AesSecureTool.AesException("所有版本 CEK 均无法解密该配置，请检查密文是否损坏或 CEK 是否已轮换");
    }

    /**
     * 初始化：若存储后端中不存在当前版本 CEK，则自动生成并存储。
     */
    public void initIfAbsent() {
        String storeKey = buildCekKey(currentVersion);
        if (!cekStore.exists(storeKey)) {
            log.info("CEK 版本 {} 不存在，自动初始化", currentVersion);
            generateAndStoreCek(currentVersion);
        }
    }

    /**
     * 生成新版本 CEK 并存储（供 CekRotateTool 调用）。
     *
     * @param version 新版本号
     * @return 新 CEK 的存储 Key
     */
    public String generateAndStoreCek(int version) {
        byte[] newCek = new byte[CEK_LENGTH];
        byte[] rootKey = null;
        try {
            new SecureRandom().nextBytes(newCek);
            rootKey = loadRootKey();
            // 将 CEK 编码为 Base64 后加密存储
            String cekBase64 = Base64.getEncoder().encodeToString(newCek);
            String cekCipherText = AesSecureTool.encrypt(cekBase64, rootKey);
            String storeKey = buildCekKey(version);
            cekStore.set(storeKey, cekCipherText);
            log.info("CEK 版本 {} 已生成并存储，Key: {}", version, storeKey);
            return storeKey;
        } finally {
            Arrays.fill(newCek, (byte) 0);
            // 根密钥由缓存管理，此处不清零
        }
    }

    /**
     * 清除指定版本 CEK 的内存缓存（轮换后调用）。
     */
    public void evictCache(int version) {
        byte[] removed = cekCache.remove(version);
        if (removed != null) {
            Arrays.fill(removed, (byte) 0);
        }
    }

    public int getCurrentVersion() {
        return currentVersion;
    }

    /**
     * 更新当前 CEK 版本号，并自动清除旧版本的内存缓存。
     * <p>
     * 过渡期内最多保留 {@code currentVersion-1} 和 {@code currentVersion-2} 两个旧版本用于解密兼容，
     * 更早的版本缓存会被立即清除，减少密钥在内存中的暴露时间。
     *
     * @param newVersion 新版本号，必须大于当前版本
     */
    public void setCurrentVersion(int newVersion) {
        int oldVersion = this.currentVersion;
        this.currentVersion = newVersion;
        log.info("CEK 版本已更新: {} -> {}，清除过期版本内存缓存", oldVersion, newVersion);

        // 清除所有早于（newVersion - 2）的旧版本缓存，只保留过渡期所需的两个旧版本
        for (Integer version : new java.util.ArrayList<>(cekCache.keySet())) {
            if (version < newVersion - 2) {
                byte[] removed = cekCache.remove(version);
                if (removed != null) {
                    Arrays.fill(removed, (byte) 0);
                    log.debug("已清除过期 CEK 版本 {} 的内存缓存", version);
                }
            }
        }
    }

    /**
     * 加载根密钥，优先从短时缓存获取，缓存过期后重新从文件加载。
     * <p>
     * 若构造时传入了 {@code rootKeyPath}，则从该路径加载（namespace 隔离模式）；
     * 否则调用 {@link RootKeyLoader#load()} 使用全局单一根密钥。
     * <p>
     * 缓存有效期 {@value #ROOT_KEY_CACHE_TTL_MS} ms，平衡安全性与 I/O 性能。
     * 调用方不需要手动清零返回值（由缓存统一管理生命周期）。
     *
     * @return 根密钥字节数组（缓存副本，调用方不得清零）
     */
    private byte[] loadRootKey() {
        long now = System.currentTimeMillis();
        // 快速路径：缓存有效，直接返回副本
        if (cachedRootKey != null && now < rootKeyCacheExpireAt) {
            return Arrays.copyOf(cachedRootKey, cachedRootKey.length);
        }

        // 缓存过期或未初始化，加锁刷新
        rootKeyLock.lock();
        try {
            // 双重检查，防止多线程同时刷新
            now = System.currentTimeMillis();
            if (cachedRootKey != null && now < rootKeyCacheExpireAt) {
                return Arrays.copyOf(cachedRootKey, cachedRootKey.length);
            }

            // 清零旧缓存
            if (cachedRootKey != null) {
                Arrays.fill(cachedRootKey, (byte) 0);
            }

            // 按 rootKeyPath 决定加载策略
            byte[] freshKey = (rootKeyPath != null && !rootKeyPath.isEmpty())
                    ? RootKeyLoader.loadFromPath(rootKeyPath)
                    : RootKeyLoader.load();

            cachedRootKey = Arrays.copyOf(freshKey, freshKey.length);
            // 加载完成后立即清零临时变量
            Arrays.fill(freshKey, (byte) 0);
            rootKeyCacheExpireAt = System.currentTimeMillis() + ROOT_KEY_CACHE_TTL_MS;
            log.debug("根密钥缓存已刷新，namespace={}, path={}, 有效期至 {}",
                    namespace, rootKeyPath != null ? rootKeyPath : "(global)", rootKeyCacheExpireAt);
            return Arrays.copyOf(cachedRootKey, cachedRootKey.length);
        } finally {
            rootKeyLock.unlock();
        }
    }

    /**
     * 主动清除根密钥内存缓存（密钥轮换后调用，强制下次重新从文件加载）。
     */
    public void evictRootKeyCache() {
        rootKeyLock.lock();
        try {
            if (cachedRootKey != null) {
                Arrays.fill(cachedRootKey, (byte) 0);
                cachedRootKey = null;
            }
            rootKeyCacheExpireAt = 0L;
            log.info("根密钥内存缓存已清除，namespace={}", namespace);
        } finally {
            rootKeyLock.unlock();
        }
    }

    private String buildCekKey(int version) {
        return namespace + ":" + CEK_KEY_PREFIX + version;
    }
}
