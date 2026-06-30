package study.niming.lite.config.center.manager;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.CommonsRequestLoggingFilter;

/**
 * Web 层配置。
 *
 * @author sanyecao
 */
@Configuration
public class WebConfig {

    /**
     * 请求日志过滤器（Spring 内置），记录每次请求的 method、path、queryString 和请求体。
     */
    @Bean
    public CommonsRequestLoggingFilter requestLoggingFilter() {
        CommonsRequestLoggingFilter filter = new CommonsRequestLoggingFilter();
        filter.setIncludeQueryString(true);
        filter.setIncludePayload(true);
        filter.setIncludeHeaders(false);
        filter.setMaxPayloadLength(10000);
        filter.setAfterMessagePrefix("Request Data: ");
        return filter;
    }
}
