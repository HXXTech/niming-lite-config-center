package study.niming.lite.config.center.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import study.niming.lite.config.center.autoconfigure.ConfigCenterProperties;

import java.net.InetAddress;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 应用注册服务。
 * <p>
 * 业务服务启动后向 Redis <b>DB0（系统保留库）</b>写入注册记录，
 * 管理后台通过扫描 DB0 自动感知哪些应用接入了配置中心，无需运维人员手动输入 namespace/env。
 * <p>
 * 注册记录固定写入 DB0，与业务配置所在的 DB 完全隔离，
 * 管理后台只需扫描 DB0 即可获取全量注册信息，不再需要跨 DB 扫描。
 * <p>
 * Redis Key 格式：{@code config-center:registry:{env}:{namespace}:{instanceId}}
 * <p>
 * <b>在线判断策略</b>：注册记录<b>不设置 TTL</b>，永久保留，
 * 管理后台根据 {@code lastHeartbeat} 与当前时间的差值判断在线/离线：
 * <ul>
 *   <li>差值 ≤ {@value #OFFLINE_THRESHOLD_SECONDS} 秒 → 在线</li>
 *   <li>差值 &gt; {@value #OFFLINE_THRESHOLD_SECONDS} 秒 → 离线（记录仍保留，方便管理后台更新配置）</li>
 * </ul>
 * 服务正常下线时通过 JVM ShutdownHook 将 {@code online} 字段置为 {@code false}，
 * 管理后台可立即感知，无需等待心跳超时。
 * <p>
 * <b>只读账号降级策略</b>：客户端 Redis 账号仅有 read 权限时，注册写入会被 Redis ACL 拒绝。
 * 此时 {@link #start()} 会自动检测权限错误，停止心跳线程并打印 WARN 日志，
 * 应用本身不受影响，但管理后台将无法感知该实例的在线状态。
 * 如需在管理后台可见，请为客户端账号授予 DB0 的写权限，或联系管理员手动维护注册记录。
 * 也可通过 {@code niming.lite.config.center.registry.enabled=false} 主动关闭注册功能，
 * 消除启动时的权限错误日志。
 *
 * @author sanyecao
 */
public class AppRegistryService {

    private static final Logger log = LoggerFactory.getLogger(AppRegistryService.class);

    /** 注册记录 Key 前缀，固定不含 namespace 前缀，便于管理后台跨 namespace 扫描 */
    public static final String REGISTRY_KEY_PREFIX = "config-center:registry:";

    /**
     * 离线判定阈值（秒）：lastHeartbeat 超过此时长未更新则视为离线。
     * 心跳间隔 30 秒，阈值取 3 倍（90 秒），允许单次心跳失败不误判。
     */
    public static final long OFFLINE_THRESHOLD_SECONDS = 90;

    /** 心跳更新间隔（秒） */
    private static final long HEARTBEAT_INTERVAL_SECONDS = 30;

    /**
     * 心跳连续失败次数上限。超过此阈值后停止心跳线程，避免只读账号场景下每 30 秒刷一次无意义的错误日志。
     * 取值 3：允许偶发网络抖动导致的失败，但对持续性权限拒绝快速止损。
     */
    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    /**
     * 连接 DB0（系统保留库）的 RedisTemplate，专用于写入注册记录。
     * <p>
     * 注册记录必须写入 DB0，与业务配置所在的 DB 隔离，
     * 管理后台只扫描 DB0 即可获取全量注册信息。
     */
    private final StringRedisTemplate systemRedisTemplate;
    private final ConfigCenterProperties properties;
    private final ObjectMapper objectMapper;

    /** 当前实例唯一 ID，每次启动随机生成 */
    private final String instanceId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

    /**
     * 服务启动时间，在 {@link #start()} 时记录一次，后续心跳复用，
     * 避免每次 {@link #buildRegistryValue} 都写入当前时间导致 startTime 持续变化。
     */
    private Instant startTime;

    /** 当前实例注册的完整 Redis Key */
    private String registryKey;

    /** 心跳更新线程池（单线程） */
    private ScheduledExecutorService heartbeatExecutor;

    /**
     * 心跳连续失败计数器。
     * 超过 {@link #MAX_CONSECUTIVE_FAILURES} 次后停止心跳线程。
     * 成功时重置为 0。
     */
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

    /**
     * @param systemRedisTemplate 连接 DB0（系统保留库）的 RedisTemplate
     * @param properties          配置中心属性
     * @param objectMapper        JSON 序列化工具
     */
    public AppRegistryService(StringRedisTemplate systemRedisTemplate,
                              ConfigCenterProperties properties,
                              ObjectMapper objectMapper) {
        this.systemRedisTemplate = systemRedisTemplate;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 启动注册：写入注册记录（无 TTL）到 DB0，启动心跳更新，注册 ShutdownHook。
     * <p>
     * namespace 或 env 为空时跳过注册，避免写入 {@code config-center:registry:null:null:xxx}
     * 格式的无效 Key 污染 DB0，管理后台无法正确识别此类记录。
     * <p>
     * 写入失败时（包括 Redis ACL 权限拒绝）不影响应用启动，仅打印 WARN 日志并跳过心跳启动。
     */
    public void start() {
        String namespace = properties.getNamespace();
        String env       = properties.getEnv();
        if (namespace == null || namespace.trim().isEmpty()) {
            log.warn("配置中心应用注册跳过：namespace 未配置");
            return;
        }
        if (env == null || env.trim().isEmpty()) {
            log.warn("配置中心应用注册跳过：env 未配置");
            return;
        }
        try {
            startTime = Instant.now();
            registryKey = buildRegistryKey();
            // 写入注册记录到 DB0（系统保留库），不设置 TTL，永久保留
            systemRedisTemplate.opsForValue().set(registryKey, buildRegistryValue(true));
            log.info("配置中心应用注册成功（写入 DB0 系统库）: key={}", registryKey);

            // 启动心跳更新线程
            heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "niming-lite-config-center-registry-heartbeat");
                t.setDaemon(true);
                return t;
            });
            heartbeatExecutor.scheduleWithFixedDelay(
                    this::updateHeartbeat,
                    HEARTBEAT_INTERVAL_SECONDS,
                    HEARTBEAT_INTERVAL_SECONDS,
                    TimeUnit.SECONDS
            );

            // JVM ShutdownHook：服务正常下线时将 online 置为 false，记录保留。
            //
            // 与 Spring DisposableBean.destroy() 的执行顺序说明：
            //   Spring 容器正常关闭时，destroy() 先被调用（停止心跳线程），
            //   随后 JVM 执行 ShutdownHook，将注册记录标记为 offline。
            //   两者顺序正确，不存在竞争问题。
            //
            // 已知限制（kill -9 / OOM 强制退出）：
            //   JVM 被强制终止时 ShutdownHook 不会执行，注册记录无法被主动标记为 offline。
            //   管理后台需依赖心跳超时（{@value #OFFLINE_THRESHOLD_SECONDS} 秒）来感知实例离线。
            //   这是 JVM 进程模型的固有限制，无法在应用层完全规避，属于已知的设计权衡。
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    systemRedisTemplate.opsForValue().set(registryKey, buildRegistryValue(false));
                    log.info("配置中心应用已标记下线: key={}", registryKey);
                } catch (Exception e) {
                    log.warn("配置中心应用下线标记失败（忽略）: {}", e.getMessage());
                }
            }, "niming-lite-config-center-registry-shutdown"));

        } catch (Exception e) {
            // 注册失败不影响业务服务启动
            if (isPermissionDenied(e)) {
                log.warn("配置中心应用注册失败：Redis 账号无写权限（NOPERM/READONLY），"
                        + "管理后台将无法感知该实例在线状态。"
                        + "如需注册功能，请为客户端账号授予 DB0 写权限；"
                        + "如确认不需要，可设置 niming.lite.config.center.registry.enabled=false 消除此警告。"
                        + " 原因: {}", e.getMessage());
            } else {
                log.warn("配置中心应用注册失败（不影响业务）: {}", e.getMessage());
            }
            // 初始注册失败，无需启动心跳线程（registryKey 可能未赋值，心跳也无意义）
            stopHeartbeat();
        }
    }

    /**
     * 停止心跳更新线程（容器关闭时调用）。
     */
    public void stop() {
        stopHeartbeat();
    }

    // ── 私有方法 ──────────────────────────────────────────────────────────────

    private void updateHeartbeat() {
        try {
            // 更新 lastHeartbeat，不设置 TTL
            systemRedisTemplate.opsForValue().set(registryKey, buildRegistryValue(true));
            log.debug("配置中心心跳已更新: key={}", registryKey);
            // 成功后重置连续失败计数
            consecutiveFailures.set(0);
        } catch (Exception e) {
            int failures = consecutiveFailures.incrementAndGet();
            if (isPermissionDenied(e)) {
                // 权限拒绝：第一次打 WARN，后续静默，达到阈值后停止心跳
                if (failures == 1) {
                    log.warn("配置中心心跳更新失败：Redis 账号无写权限（NOPERM/READONLY），"
                            + "将在 {} 次失败后停止心跳线程以避免重复日志。"
                            + "如需注册功能，请为客户端账号授予 DB0 写权限；"
                            + "如确认不需要，可设置 niming.lite.config.center.registry.enabled=false 消除此警告。"
                            + " 原因: {}", MAX_CONSECUTIVE_FAILURES, e.getMessage());
                }
            } else {
                // 其他错误（网络抖动等）：每次都打 WARN，提示下次重试
                log.warn("配置中心心跳更新失败（将在下次重试，连续失败 {}/{}）: {}",
                        failures, MAX_CONSECUTIVE_FAILURES, e.getMessage());
            }
            if (failures >= MAX_CONSECUTIVE_FAILURES) {
                log.warn("配置中心心跳连续失败 {} 次，停止心跳线程。"
                        + "管理后台将在 {} 秒后将该实例标记为离线。",
                        failures, OFFLINE_THRESHOLD_SECONDS);
                stopHeartbeat();
            }
        }
    }

    /**
     * 停止心跳线程（幂等）。
     */
    private void stopHeartbeat() {
        if (heartbeatExecutor != null && !heartbeatExecutor.isShutdown()) {
            heartbeatExecutor.shutdownNow();
        }
    }

    /**
     * 判断异常是否由 Redis ACL 权限拒绝引起。
     * <p>
     * Redis 权限拒绝时服务端返回的错误消息通常包含：
     * <ul>
     *   <li>{@code NOPERM} — Redis 6+ ACL 权限不足</li>
     *   <li>{@code READONLY} — 连接到只读副本（Replica）时执行写命令</li>
     * </ul>
     * 通过检查异常消息链中是否包含上述关键字来识别权限错误，
     * 避免将网络超时、连接断开等其他错误误判为权限问题。
     */
    private static boolean isPermissionDenied(Throwable e) {
        Throwable current = e;
        while (current != null) {
            String msg = current.getMessage();
            if (msg != null) {
                String upper = msg.toUpperCase();
                if (upper.contains("NOPERM") || upper.contains("READONLY")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private String buildRegistryKey() {
        return REGISTRY_KEY_PREFIX
                + properties.getEnv() + ":"
                + properties.getNamespace() + ":"
                + instanceId;
    }

    private String buildRegistryValue(boolean online) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("appName",       properties.getNamespace());
        info.put("instanceId",    instanceId);
        info.put("ip",            resolveLocalIp());
        info.put("env",           properties.getEnv());
        info.put("namespace",     properties.getNamespace());
        info.put("online",        online);
        info.put("lastHeartbeat", Instant.now().toEpochMilli());
        info.put("startTime",     startTime != null ? startTime.toString() : Instant.now().toString());
        try {
            return objectMapper.writeValueAsString(info);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String resolveLocalIp() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
