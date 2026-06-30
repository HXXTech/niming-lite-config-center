package study.niming.lite.config.center.manager;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * 跨 DB 操作工具（US-27 扩展）。
 * <p>
 * 管理后台需要查看所有 DB 中的配置，但不必为每个 DB 创建独立连接工厂。
 * Lettuce 支持在同一连接上通过 {@code SELECT db} 切换数据库，
 * 本类封装了"切换 DB → 执行操作 → 恢复"的模板方法，
 * 整个 manager 只维护一个连接池，按需切换 DB，资源开销与单 DB 模式相同。
 * <p>
 * 使用方式：
 * <pre>
 *   multiDbManager.scanEachDb("namespace:*", (db, key) -> { ... });
 * </pre>
 *
 * @author sanyecao
 */
public class MultiDbRedisManager {

    private final StringRedisTemplate redisTemplate;
    /** 需要扫描的 DB 编号列表，由 application.yml 中 scan-dbs 配置 */
    private final List<Integer> scanDbs;

    public MultiDbRedisManager(StringRedisTemplate redisTemplate, List<Integer> scanDbs) {
        this.redisTemplate = redisTemplate;
        this.scanDbs = scanDbs;
    }

    public List<Integer> getScanDbs() {
        return scanDbs;
    }

    /**
     * 遍历所有配置的 DB，对每个匹配 pattern 的 key 执行回调。
     * <p>
     * 实现上先在 {@code execute(RedisCallback)} 内部完成 SCAN 并收集所有 key，
     * 待 {@code execute} 返回（连接归还连接池）后，再在外部逐一调用 consumer。
     * 这样可以避免 consumer 内部若再调用 {@link #getFromDb} 等方法时产生嵌套
     * {@code execute}，防止潜在的连接死锁或状态污染。
     *
     * @param pattern  SCAN 匹配模式，例如 {@code "myapp:*"}
     * @param consumer 回调，参数为 (dbIndex, fullKey)
     */
    public void scanEachDb(String pattern, BiConsumer<Integer, String> consumer) {
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(200).build();
        for (int db : scanDbs) {
            // 先在 execute 内收集所有 key，execute 结束后连接归还连接池
            List<String> keys = new ArrayList<>();
            redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
                connection.select(db);
                try (Cursor<byte[]> cursor = connection.scan(options)) {
                    while (cursor.hasNext()) {
                        keys.add(new String(cursor.next()));
                    }
                } catch (Exception e) {
                    throw new RuntimeException("SCAN DB " + db + " 失败: " + e.getMessage(), e);
                }
                return null;
            });
            // execute 已返回，连接已归还，此时调用 consumer 不会产生嵌套 execute
            for (String key : keys) {
                consumer.accept(db, key);
            }
        }
    }

    /**
     * 在指定 DB 中执行 SCAN，返回匹配的 key 列表。
     * <p>
     * 与 {@link #scanEachDb} 不同，本方法仅扫描单个 DB，适用于已知目标 DB 的场景。
     * 运行时所有端点应优先使用本方法，避免全量遍历。
     *
     * @param db      目标 Redis DB 编号
     * @param pattern SCAN 匹配模式，例如 {@code "myapp:*"}
     * @return 匹配的 key 列表（可能为空）
     */
    public List<String> scanInDb(int db, String pattern) {
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(200).build();
        List<String> keys = new ArrayList<>();
        redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
            connection.select(db);
            try (Cursor<byte[]> cursor = connection.scan(options)) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next()));
                }
            } catch (Exception e) {
                throw new RuntimeException("SCAN DB " + db + " 失败: " + e.getMessage(), e);
            }
            return null;
        });
        return keys;
    }

    /**
     * 返回指定 DB 中 key 的 Redis 数据类型（"string" / "hash" / "list" / "set" / "zset" / "none"）。
     */
    public String typeOfKey(int db, String key) {
        return redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<String>) connection -> {
            connection.select(db);
            org.springframework.data.redis.connection.DataType dt = connection.type(key.getBytes());
            return dt == null ? "none" : dt.code();
        });
    }

    /**
     * 在指定 DB 中读取单个 key 的值。
     */
    public String getFromDb(int db, String key) {
        return redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<String>) connection -> {
            connection.select(db);
            byte[] val = connection.get(key.getBytes());
            return val == null ? null : new String(val);
        });
    }

    /**
     * 在指定 DB 中写入 key-value。
     */
    public void setToDb(int db, String key, String value) {
        redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
            connection.select(db);
            connection.set(key.getBytes(), value.getBytes());
            return null;
        });
    }

    /**
     * 在指定 DB 中仅当 key 不存在时写入 key-value。
     * <p>
     * 通过 Redis 原生命令 {@code SETNX} 保证原子性，可正确覆盖多实例并发场景。
     *
     * @return true 表示本次写入成功；false 表示 key 已存在
     */
    public boolean setIfAbsentToDb(int db, String key, String value) {
        Boolean result = redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Boolean>) connection -> {
            connection.select(db);
            return connection.setNX(key.getBytes(), value.getBytes());
        });
        return Boolean.TRUE.equals(result);
    }

    /**
     * 在指定 DB 中通过 Pipeline 批量写入多个 key-value，所有写操作在同一次网络往返中完成。
     * <p>
     * 适用于需要原子性批量写入的场景（如 CEK 轮转 + 重新加密配置同步落盘）。
     * Pipeline 不是事务，不保证原子性，但可显著减少网络 RTT。
     *
     * @param db      目标 Redis DB 编号
     * @param entries key → value 映射，不能为空
     */
    public void pipelinedSetToDb(int db, java.util.Map<String, String> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
            connection.select(db);
            connection.openPipeline();
            try {
                for (java.util.Map.Entry<String, String> e : entries.entrySet()) {
                    connection.set(e.getKey().getBytes(), e.getValue().getBytes());
                }
            } finally {
                connection.closePipeline();
            }
            return null;
        });
    }

    /**
     * 在指定 DB 中删除 key。
     *
     * @return true 表示 key 存在并已删除
     */
    public boolean deleteFromDb(int db, String key) {
        Long result = redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Long>) connection -> {
            connection.select(db);
            return connection.del(key.getBytes());
        });
        return result != null && result > 0;
    }
}
