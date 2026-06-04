package study.niming.lite.config.center.example.config;

import org.springframework.stereotype.Component;
import study.niming.lite.config.center.annotation.ConfigValue;
import study.niming.lite.config.center.core.AbstractConfigDrivenHolder;
import study.niming.lite.config.center.example.model.AppConfig;

/**
 * {@link AbstractConfigDrivenHolder} 模式示例。
 * <p>
 * 业务方继承此类，实现 {@link #buildInstance()} 方法描述构建逻辑，
 * 配置中心在字段刷新后自动调用 {@link #rebuild()} 重建持有对象。
 *
 * @author sanyecao
 */
@Component
public class ConfigValueHolderExample extends AbstractConfigDrivenHolder<AppConfig> {

    @ConfigValue("holder.app-name")
    private volatile String appName;

    @ConfigValue(value = "holder.version", defaultValue = "1.0.0")
    private volatile String version;

    @Override
    protected AppConfig buildInstance() {
        return new AppConfig(appName, version, true);
    }
}
