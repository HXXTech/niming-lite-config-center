package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import study.niming.lite.config.center.api.ConfigPersistent;
import study.niming.lite.config.center.common.Constants;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 本地 YAML 降级缓存实现。
 * <p>
 * 普通配置与加密配置分开存储：
 * <ul>
 *   <li>普通配置：{@code {cacheDir}/config-plain.yml}（明文）</li>
 *   <li>加密配置：{@code {cacheDir}/config-secure.yml}（密文，不解密存储）</li>
 * </ul>
 * order = 100，优先级低于 Redis，高于 custom（默认）。
 * <p>
 * 并发安全：读写操作均通过 {@link ReadWriteLock} 保护，允许多读单写。
 * <p>
 * 写文件原子性：采用"写临时文件 + {@link StandardCopyOption#ATOMIC_MOVE} rename"策略，
 * 进程崩溃时不会产生损坏的缓存文件，保证降级缓存始终可读。
 *
 * @author sanyecao
 */
public class LocalYamlPersistent implements ConfigPersistent {

    private static final Logger log = LoggerFactory.getLogger(LocalYamlPersistent.class);

    private static final int ORDER = 100;

    private final Path cacheDir;

    /**
     * 读写锁：保护 YAML 文件的并发读写。
     * 允许多个线程同时读，写操作独占。
     */
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    /**
     * 写入用 DumperOptions（BLOCK 风格）。
     * <p>
     * {@link DumperOptions} 本身无状态，可安全复用；
     * 但 {@link Yaml} 实例<b>非线程安全</b>，不可跨线程共享，每次使用时须 {@code new Yaml(WRITER_OPTIONS)}。
     */
    private static final DumperOptions WRITER_OPTIONS;
    static {
        WRITER_OPTIONS = new DumperOptions();
        WRITER_OPTIONS.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
    }

    public LocalYamlPersistent(String cacheDir) {
        this.cacheDir = Paths.get(cacheDir);
        ensureCacheDir();
    }

    @Override
    public String load(String namespace, String key) {
        // 先尝试加密缓存，再尝试明文缓存
        String value = loadFromFile(Constants.SECURE_CACHE_FILE_NAME, namespace, key);
        if (value != null) {
            return value;
        }
        return loadFromFile(Constants.PLAIN_CACHE_FILE_NAME, namespace, key);
    }

    @Override
    public void save(String namespace, String key, String value) {
        // 根据值是否为密文格式决定存入哪个文件
        String fileName = study.niming.lite.config.center.security.AesSecureTool.isCipherText(value)
                ? Constants.SECURE_CACHE_FILE_NAME : Constants.PLAIN_CACHE_FILE_NAME;
        saveToFile(fileName, namespace, key, value);
    }

    /**
     * 配置刷新路径专用写入（Keyspace 通知 / 定时同步触发）。
     * <p>
     * 与 {@link #save} 逻辑相同：将最新值同步到本地 YAML，
     * 保证下次重新部署时本地降级缓存是最新的。
     */
    @Override
    public void saveOnRefresh(String namespace, String key, String value) {
        save(namespace, key, value);
    }

    @Override
    public void delete(String namespace, String key) {
        deleteFromFile(Constants.PLAIN_CACHE_FILE_NAME, namespace, key);
        deleteFromFile(Constants.SECURE_CACHE_FILE_NAME, namespace, key);
    }

    @Override
    public int order() {
        return ORDER;
    }

    // ── 内部实现 ──────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private String loadFromFile(String fileName, String namespace, String key) {
        Path filePath = cacheDir.resolve(fileName);
        lock.readLock().lock();
        try {
            if (!Files.exists(filePath)) {
                return null;
            }
            try (InputStream is = Files.newInputStream(filePath)) {
                Map<String, Object> data = new Yaml().load(is);
                if (data == null) {
                    return null;
                }
                Map<String, Object> nsMap = (Map<String, Object>) data.get(namespace);
                if (nsMap == null) {
                    return null;
                }
                Object value = nsMap.get(key);
                return value != null ? String.valueOf(value) : null;
            } catch (IOException e) {
                log.warn("读取本地缓存文件失败: {}", filePath, e);
                return null;
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private void saveToFile(String fileName, String namespace, String key, String value) {
        Path filePath = cacheDir.resolve(fileName);
        // 临时文件与目标文件在同一目录，保证 ATOMIC_MOVE 可用
        Path tmpPath = cacheDir.resolve(fileName + ".tmp");

        lock.writeLock().lock();
        try {
            Map<String, Object> data = new LinkedHashMap<>();

            // 读取已有内容
            if (Files.exists(filePath)) {
                try (InputStream is = Files.newInputStream(filePath)) {
                    Map<String, Object> existing = new Yaml().load(is);
                    if (existing != null) {
                        data.putAll(existing);
                    }
                } catch (IOException e) {
                    log.warn("读取本地缓存文件失败，将覆盖: {}", filePath, e);
                }
            }

            // 更新值
            Map<String, Object> nsMap = (Map<String, Object>) data.computeIfAbsent(
                    namespace, k -> new LinkedHashMap<>());
            nsMap.put(key, value);

            // 先写临时文件，再原子 rename，防止写入中途崩溃产生损坏文件
            // 显式指定 UTF-8，避免 Windows 平台默认编码（GBK）导致中文配置值乱码
            try (Writer writer = new OutputStreamWriter(
                    Files.newOutputStream(tmpPath), StandardCharsets.UTF_8)) {
                new Yaml(WRITER_OPTIONS).dump(data, writer);
            }
            // ATOMIC_MOVE：要么旧文件完整，要么新文件完整，不存在中间状态
            Files.move(tmpPath, filePath, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.error("写入本地缓存文件失败: {}", filePath, e);
            // 清理可能残留的临时文件
            try { Files.deleteIfExists(tmpPath); } catch (IOException ignored) { }
        } finally {
            lock.writeLock().unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private void deleteFromFile(String fileName, String namespace, String key) {
        Path filePath = cacheDir.resolve(fileName);
        Path tmpPath = cacheDir.resolve(fileName + ".tmp");

        lock.writeLock().lock();
        try {
            if (!Files.exists(filePath)) {
                return;
            }

            Map<String, Object> data;
            try (InputStream is = Files.newInputStream(filePath)) {
                data = new Yaml().load(is);
            } catch (IOException e) {
                log.warn("删除本地缓存条目时读取文件失败: {} key={}", filePath, key, e);
                return;
            }

            if (data == null) {
                return;
            }
            Map<String, Object> nsMap = (Map<String, Object>) data.get(namespace);
            if (nsMap != null) {
                nsMap.remove(key);
                if (nsMap.isEmpty()) {
                    data.remove(namespace);
                }
            }

            try (Writer writer = new OutputStreamWriter(
                    Files.newOutputStream(tmpPath), StandardCharsets.UTF_8)) {
                new Yaml(WRITER_OPTIONS).dump(data, writer);
            }
            Files.move(tmpPath, filePath, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("删除本地缓存条目失败: {} key={}", filePath, key, e);
            try { Files.deleteIfExists(tmpPath); } catch (IOException ignored) { }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void ensureCacheDir() {
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException e) {
            log.warn("创建本地缓存目录失败: {}", cacheDir, e);
        }
    }
}
