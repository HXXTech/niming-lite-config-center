package study.niming.lite.config.center.manager;

import study.niming.lite.config.center.security.CekStore;

/**
 * 基于 {@link MultiDbRedisManager} 的 CekStore 实现。
 * <p>
 * 管理后台的 CEK 与业务配置存储在同一个 Redis DB 中，
 * 不同 namespace 的 CEK 可能分布在不同 DB（如 mail-box:cek:1 在 DB5）。
 * <p>
 * 本适配器在读写 CEK 时通过 {@link MultiDbRedisManager} 切换到指定 DB，
 * 解决了默认 {@code RedisCekStoreAdapter} 固定在 DB0 导致跨 DB 解密失败的问题。
 *
 * @author sanyecao
 */
public class MultiDbCekStoreAdapter implements CekStore {

    private final MultiDbRedisManager multiDbManager;
    private final int db;

    public MultiDbCekStoreAdapter(MultiDbRedisManager multiDbManager, int db) {
        this.multiDbManager = multiDbManager;
        this.db = db;
    }

    @Override
    public String get(String key) {
        return multiDbManager.getFromDb(db, key);
    }

    @Override
    public void set(String key, String value) {
        multiDbManager.setToDb(db, key, value);
    }

    @Override
    public boolean setIfAbsent(String key, String value) {
        return multiDbManager.setIfAbsentToDb(db, key, value);
    }

    @Override
    public boolean exists(String key) {
        return multiDbManager.getFromDb(db, key) != null;
    }
}
