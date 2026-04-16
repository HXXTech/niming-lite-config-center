package study.niming.config.center.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AuditLogger {
    private static final Logger logger = LoggerFactory.getLogger("config.center.audit");

    public static void logChange(String key, String before, String after, boolean isSecure) {
        if (isSecure) {
            logger.info("[AUDIT] secure config changed key={} before=[REDACTED] after=[REDACTED]", key);
        } else {
            logger.info("[AUDIT] config changed key={} before={} after={}", key, before, after);
        }
    }
}