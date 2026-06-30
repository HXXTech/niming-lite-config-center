package study.niming.lite.config.center.manager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * namespace → DB 映射注册表。
 * <p>
 * 启动时从 DB0 中的 {@code config-center:app:*} 记录构建 {@code db → Set<namespace>} 映射，
 * 运行时供各端点精确查询目标 DB，避免全量遍历 {@code scan-dbs}。
 * <p>
 * 刷新时机：
 * <ul>
 *   <li>管理端启动完成（由 {@link RedisConfig} 初始化后调用 {@link #refresh()}）</li>
 *   <li>应用注册、删除、禁用、启用后（由 {@link AppAdminService} 触发）</li>
 * </ul>
 * <p>
 * 映射数据以 {@link Collections#unmodifiableMap} 包装，保证线程安全只读访问。
 *
 * @author sanyecao
 */
public class NamespaceRegistry {

    private static final Logger log = LoggerFactory.getLogger(NamespaceRegistry.class);

    private final AppAdminService appAdminService;

    /** db → Set<namespace>，启动时构建，注册/删除时刷新 */
    private volatile Map<Integer, Set<String>> dbToNamespaces = Collections.emptyMap();

    public NamespaceRegistry(AppAdminService appAdminService) {
        this.appAdminService = appAdminService;
    }

    /**
     * 从 DB0 重新构建 namespace → DB 映射。
     * <p>
     * 仅包含 status=active 的记录；disabled 的条目不参与扫描。
     */
    public void refresh() {
        Map<Integer, Set<String>> map = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> apps = appAdminService.listApps();
            for (Map<String, Object> m : apps) {
                String ns = String.valueOf(m.getOrDefault("namespace", ""));
                Object dbObj = m.get("assignedDb");
                String status = String.valueOf(m.getOrDefault("status", "active"));
                if (!ns.isEmpty() && dbObj != null && "active".equalsIgnoreCase(status)) {
                    int db = Integer.parseInt(String.valueOf(dbObj));
                    map.computeIfAbsent(db, k -> new LinkedHashSet<>()).add(ns);
                }
            }
        } catch (Exception e) {
            log.warn("从 DB0 构建 namespace 映射失败，保留旧映射: {}", e.getMessage());
            return;
        }
        this.dbToNamespaces = Collections.unmodifiableMap(map);
        log.info("NamespaceRegistry 已刷新: {} 个 DB, {} 个 namespace",
                map.size(), map.values().stream().mapToInt(Set::size).sum());
    }

    /**
     * 获取完整的 db → namespaces 映射。
     *
     * @return 不可变 Map，key 为 DB 编号，value 为该 DB 下所有活跃 namespace
     */
    public Map<Integer, Set<String>> getDbToNamespaces() {
        return dbToNamespaces;
    }

    /**
     * 获取指定 DB 下所有已注册的 namespace。
     *
     * @param db Redis DB 编号
     * @return namespace 集合（不存在时返回空集）
     */
    public Set<String> getNamespacesInDb(int db) {
        return dbToNamespaces.getOrDefault(db, Collections.emptySet());
    }

    /**
     * 获取所有有注册应用的 DB 编号。
     *
     * @return DB 编号集合
     */
    public Set<Integer> getActiveDbs() {
        return dbToNamespaces.keySet();
    }
}
