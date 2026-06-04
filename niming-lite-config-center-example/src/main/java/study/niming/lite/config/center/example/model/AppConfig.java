package study.niming.lite.config.center.example.model;

/**
 * 应用配置 POJO，用于演示 @EagerValue 的 POJO/List/Map 类型注入。
 *
 * @author sanyecao
 */
public class AppConfig {

    private String name;
    private String version;
    private boolean debug;

    public AppConfig() {
    }

    public AppConfig(String name, String version, boolean debug) {
        this.name = name;
        this.version = version;
        this.debug = debug;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public boolean isDebug() { return debug; }
    public void setDebug(boolean debug) { this.debug = debug; }

    @Override
    public String toString() {
        return "AppConfig{name='" + name + "', version='" + version + "', debug=" + debug + '}';
    }
}
