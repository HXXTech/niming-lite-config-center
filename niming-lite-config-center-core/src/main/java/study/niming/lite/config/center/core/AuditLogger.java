package study.niming.lite.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;

/**
 * 配置变更审计日志记录器。
 * <p>
 * 使用独立 Logger {@code config.center.audit}，业务方可通过日志框架配置输出到独立文件。
 * <p>
 * 安全规范：加密配置（{@code @ConfigValue(encrypted = true)}）的变更日志只记录 Key 名称，
 * 不记录任何值（包括密文），防止审计日志成为新的泄露渠道。
 * <p>
 * 防膨胀：普通配置的 before/after 值超过 {@value #MAX_VALUE_LENGTH} 字符时自动截断，
 * 防止大型 JSON 配置撑爆日志文件。
 *
 * @author sanyecao
 */
public class AuditLogger {

    /** 独立审计 Logger，可通过 logback/log4j2 配置输出到独立文件 */
    private static final Logger AUDIT_LOG = LoggerFactory.getLogger("niming.lite.config.center.audit");

    /** 审计日志中配置值的最大展示长度，超出部分截断并追加 [truncated] */
    private static final int MAX_VALUE_LENGTH = 200;

    public enum Source {
        /** Redis Keyspace Notification 触发 */
        KEYSPACE_NOTIFY,
        /** 定时全量同步触发 */
        SCHEDULED_SYNC,
        /** 启动加载 */
        STARTUP
    }

    public enum Result {
        /** 变更成功 */
        SUCCESS,
        /** 变更失败 */
        FAILED
    }

    private AuditLogger() {
    }

    /**
     * 记录普通配置变更（记录变更前后的值，超长自动截断）。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @param oldValue  变更前的值
     * @param newValue  变更后的值
     * @param source    触发来源
     * @param result    变更结果
     */
    public static void logPlain(String namespace, String key,
                                String oldValue, String newValue,
                                Source source, Result result) {
        AUDIT_LOG.info("[CONFIG-AUDIT] time={} source={} namespace={} key={} result={} before={} after={}",
                Instant.now(), source, namespace, key, result,
                truncate(oldValue), truncate(newValue));
    }

    /**
     * 记录加密配置变更（只记录 Key，不记录任何值）。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @param source    触发来源
     * @param result    变更结果
     */
    public static void logSecure(String namespace, String key,
                                 Source source, Result result) {
        AUDIT_LOG.info("[CONFIG-AUDIT] time={} source={} namespace={} key={} result={} before=[REDACTED] after=[REDACTED]",
                Instant.now(), source, namespace, key, result);
    }

    /**
     * 记录变更失败（不区分明文/密文，均不记录值）。
     *
     * @param namespace 命名空间
     * @param key       配置 Key
     * @param source    触发来源
     * @param reason    失败原因
     */
    public static void logFailure(String namespace, String key,
                                  Source source, String reason) {
        AUDIT_LOG.error("[CONFIG-AUDIT] time={} source={} namespace={} key={} result={} reason={}",
                Instant.now(), source, namespace, key, Result.FAILED, reason);
    }

    /**
     * 截断过长的配置值，防止大型 JSON 等内容撑爆审计日志。
     * null 值显示为 {@code <null>}。
     */
    private static String truncate(String value) {
        if (value == null) {
            return "<null>";
        }
        if (value.length() <= MAX_VALUE_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_VALUE_LENGTH) + "...[truncated, total=" + value.length() + "]";
    }
}
