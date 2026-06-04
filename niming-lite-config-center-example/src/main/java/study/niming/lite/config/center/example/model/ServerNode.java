package study.niming.lite.config.center.example.model;

/**
 * 服务器节点 POJO，用于演示 @EagerValue 的 List&lt;ServerNode&gt; 类型注入。
 *
 * @author sanyecao
 */
public class ServerNode {

    private String host;
    private int port;
    private String region;

    public ServerNode() {
    }

    public ServerNode(String host, int port, String region) {
        this.host = host;
        this.port = port;
        this.region = region;
    }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    @Override
    public String toString() {
        return "ServerNode{host='" + host + "', port=" + port + ", region='" + region + "'}";
    }
}
