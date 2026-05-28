package study.niming.lite.config.center.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 管理端启动时将 env-db-mapping 写入 Redis DB0（系统保留库）。
 * <p>
 * Key：{@code config-center:env-db-mapping}（存储在 DB0）
 * Value：JSON 格式的 env→DB列表 映射，例如 {@code {"prod":[1,2],"staging":[3],"test":[4,5]}}
 * <p>
 * 客户端（Starter）不再直接读此 Key 来确定 DB，而是读取自己的准入记录
 * （{@code config-center:app:{namespace}}）中的 {@code assignedDb} 字段。
 * 此 Key 仅供管理端注册应用时展示可用 DB 列表使用。
 * <p>
 * 每次管理端启动都会覆盖写入，确保 DB0 中的映射与管理端配置始终一致。
 * 写入前会校验：
 * <ul>
 *   <li>不允许任何 env 的 DB 列表包含 DB0（系统保留库）</li>
 *   <li>不允许同一 DB 出现在多个 env 中（一个 DB 只能属于一个 env）</li>
 * </ul>
 */
/**
 * @author sanyecao
 */
@Component
public class EnvDbMappingPublisher implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(EnvDbMappingPublisher.class);

    /** DB0 中存储 env-db-mapping 的 Key */
    public static final String ENV_DB_MAPPING_KEY = "config-center:env-db-mapping";

    private final ManagerProperties properties;
    private final StringRedisTemplate systemRedisTemplate;
    private final ObjectMapper objectMapper;

    public EnvDbMappingPublisher(ManagerProperties properties,
                                 @Qualifier("managerSystemRedisTemplate") StringRedisTemplate systemRedisTemplate) {
        this.properties = properties;
        this.systemRedisTemplate = systemRedisTemplate;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * 应用完全就绪后执行，将 envDbMapping 写入 DB0。
     * <p>
     * 使用 {@link ApplicationReadyEvent} 而非 {@code @PostConstruct}，
     * 确保 Redis 连接工厂已完全初始化后再执行写入。
     */
    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        Map<String, List<Integer>> mapping = properties.getEnvDbMapping();
        if (mapping == null || mapping.isEmpty()) {
            log.warn("env-db-mapping 未配置，跳过写入 DB0。管理端注册应用时将无法展示可用 DB 列表。");
            return;
        }

        // 校验一：不允许任何 env 的 DB 列表包含 DB0（系统保留库）
        for (Map.Entry<String, List<Integer>> entry : mapping.entrySet()) {
            List<Integer> dbs = entry.getValue();
            if (dbs != null && dbs.contains(0)) {
                log.error("env-db-mapping 配置非法：env='{}' 的 DB 列表包含 DB0（系统保留库），已跳过写入。"
                        + "请修正 application.yml 中的 env-db-mapping，业务 DB 必须为 DB1 及以上。",
                        entry.getKey());
                return;
            }
        }

        // 校验二：同一 DB 不能出现在多个 env 中
        List<Integer> seen = new ArrayList<>();
        for (Map.Entry<String, List<Integer>> entry : mapping.entrySet()) {
            List<Integer> dbs = entry.getValue();
            if (dbs == null) {
                continue;
            }
            for (Integer db : dbs) {
                if (seen.contains(db)) {
                    // 找出哪个 env 已经占用了这个 DB
                    String conflictEnv = mapping.entrySet().stream()
                            .filter(e -> e != entry && e.getValue() != null && e.getValue().contains(db))
                            .map(Map.Entry::getKey)
                            .findFirst().orElse("unknown");
                    log.error("env-db-mapping 配置非法：DB{} 同时出现在 env='{}' 和 env='{}' 中，已跳过写入。"
                            + "一个 DB 只能属于一个 env，请修正 application.yml。",
                            db, entry.getKey(), conflictEnv);
                    return;
                }
                seen.add(db);
            }
        }

        try {
            String json = objectMapper.writeValueAsString(mapping);
            systemRedisTemplate.opsForValue().set(ENV_DB_MAPPING_KEY, json);
            log.info("env-db-mapping 已写入 DB0，Key={}，内容: {}", ENV_DB_MAPPING_KEY, json);
        } catch (Exception e) {
            log.error("env-db-mapping 写入 DB0 失败。原因: {}", e.getMessage(), e);
        }
    }
}
