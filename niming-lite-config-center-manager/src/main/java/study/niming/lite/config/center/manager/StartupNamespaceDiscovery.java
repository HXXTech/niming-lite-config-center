package study.niming.lite.config.center.manager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 启动时一次性 namespace 兜底发现。
 * <p>
 * 遍历 {@code scan-dbs} 配置的所有非零 DB，扫描业务 key，
 * 与 {@link NamespaceRegistry} 中已注册的 namespace 比对，
 * 对未注册的 namespace 输出 WARN 日志，提醒运维人员在管理端补注册。
 * <p>
 * 仅在启动时执行一次，运行时不再扫描，零性能开销。
 *
 * @author sanyecao
 */
public class StartupNamespaceDiscovery {

    private static final Logger log = LoggerFactory.getLogger(StartupNamespaceDiscovery.class);

    /** 系统保留的 key 前缀段，不参与 namespace 发现 */
    private static final Set<String> SYSTEM_SEGMENTS = Set.of(
            "cek", "config-center", "registry", "lock", "meta", "internal");

    private final MultiDbRedisManager multiDbManager;
    private final NamespaceRegistry namespaceRegistry;

    public StartupNamespaceDiscovery(MultiDbRedisManager multiDbManager,
                                     NamespaceRegistry namespaceRegistry) {
        this.multiDbManager = multiDbManager;
        this.namespaceRegistry = namespaceRegistry;
    }

    /**
     * 执行启动兜底发现，由 {@link RedisConfig} 在 Bean 初始化后调用。
     */
    public void discover() {
        List<Integer> scanDbs = multiDbManager.getScanDbs();
        if (scanDbs == null || scanDbs.isEmpty()) {
            log.debug("scan-dbs 为空，跳过启动兜底发现");
            return;
        }

        Map<Integer, Set<String>> registered = namespaceRegistry.getDbToNamespaces();
        Set<String> unregistered = new HashSet<>();

        for (int db : scanDbs) {
            if (db == 0) {
                continue;
            }
            Set<String> registeredNs = registered.getOrDefault(db, Set.of());
            try {
                List<String> keys = multiDbManager.scanInDb(db, "*:*");
                for (String key : keys) {
                    int colonIdx = key.indexOf(':');
                    if (colonIdx <= 0) {
                        continue;
                    }
                    String ns = key.substring(0, colonIdx);
                    if (SYSTEM_SEGMENTS.contains(ns)) {
                        continue;
                    }
                    if (!registeredNs.contains(ns)) {
                        unregistered.add("db=" + db + ", namespace=" + ns);
                    }
                }
            } catch (Exception e) {
                log.warn("启动兜底扫描 DB{} 失败: {}", db, e.getMessage());
            }
        }

        if (unregistered.isEmpty()) {
            log.info("启动兜底发现完成，所有业务 namespace 均已注册");
        } else {
            for (String info : unregistered) {
                log.warn("发现未注册的 namespace: {}，请在管理端注册", info);
            }
        }
    }
}
