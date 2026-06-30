# 轻量级配置中心 · 用户使用指南

**项目名称**：niming-lite-config-center  
**版本**：1.0.0  
**Maven 坐标**：

```xml
<!-- 核心 Starter（业务服务引入） -->
<dependency>
    <groupId>study.niming</groupId>
    <artifactId>niming-lite-config-center-core</artifactId>
    <version>1.0.0</version>
</dependency>

<!-- 安全模块（core 已自动依赖，无需单独引入） -->
<dependency>
    <groupId>study.niming</groupId>
    <artifactId>niming-lite-config-center-security</artifactId>
    <version>1.0.0</version>
</dependency>

<!-- 安全工具模块（仅管理后台或运维工具工程按需引入，业务服务不要引入） -->
<dependency>
    <groupId>study.niming</groupId>
    <artifactId>niming-lite-config-center-security-tool</artifactId>
    <version>1.0.0</version>
</dependency>
```

---

## 一、快速开始

### 1.1 引入依赖

在宿主工程的 `pom.xml` 中添加：

> 业务服务只引入 `niming-lite-config-center-core` 即可，不要额外引入 `niming-lite-config-center-security-tool`。该模块仅供管理后台或运维工具工程按需使用。

```xml
<dependency>
    <groupId>study.niming</groupId>
    <artifactId>niming-lite-config-center-core</artifactId>
    <version>1.0.0</version>
</dependency>
```

### 1.2 最小配置（单机/主从模式）

在 `application.yml` 中添加：

```yaml
spring:
  application:
    name: my-app          # 作为配置中心的 namespace

niming:
  lite:
    config:
      center:
        redis-host: 127.0.0.1
        redis-port: 6379
        # Redis 密码通过环境变量注入，禁止明文写入配置文件
        # redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}
        # Redis 6+ ACL 用户名（可选），通过环境变量注入
        # redis-username: ${CONFIG_CENTER_REDIS_USERNAME:}
        env: prod           # 当前环境标识（如 prod/staging/test/dev），必填
```

> **注意**：客户端只需配置 `namespace`（默认取 `spring.application.name`）和 `env`，**无需配置 `redis-db`**。Starter 启动时自动从 DB0 的准入记录（`config-center:app:{namespace}`）中按 namespace+env 查找 `assignedDb`，找不到则直接快速失败，防止连错 DB。namespace 或 env 为空时启动直接失败。

### 1.2.1 哨兵（Sentinel）模式配置

生产环境使用 Redis 哨兵集群时，将 `redis-mode` 设置为 `sentinel` 并配置哨兵节点：

```yaml
niming:
  lite:
    config:
      center:
        redis-mode: sentinel          # 切换为哨兵模式
        sentinel-master: mymaster     # 哨兵监控的主节点名称
        sentinel-nodes:               # 哨兵节点列表（host:port）
          - 192.168.1.10:26379
          - 192.168.1.11:26379
          - 192.168.1.12:26379
        redis-username: ${CONFIG_CENTER_REDIS_USERNAME:}  # Redis 6+ ACL 用户名，可选
        redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}
        env: prod
```

> **注意**：哨兵模式下 `redis-host`/`redis-port` 不生效，主节点地址由哨兵自动发现。DB 隔离策略与单机模式完全一致，仍通过 DB0 准入记录自动发现 `assignedDb`。

### 1.3 写入配置到 Redis

Redis 中的配置值存储为 `ConfigMeta` JSON 格式。推荐通过管理后台写入，也可直接使用 redis-cli：

```bash
# 推荐：通过管理后台 UI 或 API 写入（自动构建 ConfigMeta 结构）

# 手动写入（需自行构建 JSON）
redis-cli SET "my-app:pay.timeout" '{"value":"5000","type":"INTEGER","desc":"支付超时(ms)","encrypted":false,"version":1,"updatedAt":"2025-04-23T10:00:00Z"}'
```

### 1.4 在 Bean 中使用

```java
@Component
public class PayService {

    // 普通配置注入，字段须声明为 volatile 保证动态刷新的内存可见性
    @ConfigValue(value = "pay.timeout", defaultValue = "5000")
    private volatile Integer payTimeout;

    public void pay() {
        // 直接使用字段值，配置变更后自动更新
        System.out.println("超时时间: " + payTimeout);
    }
}
```

启动应用，配置中心自动完成注入。

---

## 二、注解详解

### 2.1 @ConfigValue — 配置注入

用于注入 Redis 中的配置值，通过 `encrypted` 属性统一支持明文与加密两种模式。

**普通配置（默认）：**

```java
@ConfigValue(value = "app.order.timeout", defaultValue = "5000")
private volatile Integer orderTimeout;

@ConfigValue("feature.new-ui.enabled")
private volatile Boolean newUiEnabled;

@ConfigValue(value = "app.rate-limit", defaultValue = "100")
private volatile Long rateLimit;
```

**加密配置（`encrypted = true`）：**

组件自动完成"读取密文 → AES-256 解密 → 注入明文"全流程，业务代码直接使用明文值。

```java
@ConfigValue(value = "pay.alipay.secret.key", encrypted = true)
private volatile String alipaySecretKey;

@ConfigValue(value = "db.primary.password", encrypted = true, defaultValue = "")
private volatile String dbPassword;
```

**属性说明：**

| 属性 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `value` | String | 是 | 配置 Key，不含 namespace 前缀 |
| `defaultValue` | String | 否 | 默认值，空字符串表示无默认值；`encrypted=true` 时填写明文默认值 |
| `encrypted` | boolean | 否 | 是否为加密配置，默认 `false`；设为 `true` 时自动解密后注入，审计日志中不记录任何值 |

**支持的字段类型**：
- 简单类型：`String`、`Integer`/`int`、`Long`/`long`、`Boolean`/`boolean`、`Double`/`double`、`Float`/`float`
- 复杂类型：**POJO**、`List<T>`、`Map<K,V>` 等（通过 Jackson JSON 反序列化自动转换）

> **示例**：POJO 和 List 类型注入
> ```java
> @ConfigValue("app.rate-limit.policy")
> private RateLimitPolicy policy;           // POJO 类型
>
> @ConfigValue("rate.limit.whitelist")
> private List<String> whitelist;           // List<String> 类型
>
> @ConfigValue("app.config.map")
> private Map<String, Integer> configMap;  // Map<String, Integer> 类型
> ```

**static 字段注入**：

`@ConfigValue` 支持标注在 `static` 字段上，但前提是声明该字段的类本身已经纳入 Spring 容器，适用于被 `@Component`、`@Configuration` 标注，或由 `@Bean` 暴露的配置类/工具类：

```java
@Component
public class AppConfig {
    // static 字段同样支持动态刷新
    @ConfigValue(value = "app.max-connections", defaultValue = "100")
    private static volatile Integer maxConnections;

    @ConfigValue(value = "app.api-key", encrypted = true)
    private static volatile String apiKey;

    public static Integer getMaxConnections() {
        return maxConnections;
    }

    public static String getApiKey() {
        return apiKey;
    }
}
```

> **注意**：static 字段同样必须声明为 `volatile`，以保证动态刷新时的内存可见性。

> **注意**：如果类没有进入 Spring 容器，`BeanConfigIndex.build()` 就不会扫描到该字段，`@ConfigValue static` 注入和后续热刷新都不会生效。因此不要把这类字段仅放在普通常量类或未注册 Bean 的工具类中。

> **重要**：字段必须声明为 `volatile`，保证动态刷新时的内存可见性。

> **注意**：使用 `encrypted = true` 前，需先完成根密钥生成和 CEK 初始化（见第五章）。

### 2.2 @EagerValue — 优先加载配置

用于标注需要在 Spring Bean 初始化之前就绪的配置字段，适合数据库连接参数、Redis 连接参数等网络中间件配置。支持 `String` 及复合对象（POJO、`List`、`Map` 等）类型字段。

**String 类型（注入到 Environment）：**

```java
@Configuration
public class DataSourceConfig {

    // 标注为优先加载，启动时同步从 Redis 拉取并注册到 Environment
    @EagerValue("db.primary.password")
    private String dbPassword;  // 字段值仅作声明用，实际通过 @Value 读取

    @EagerValue(value = "db.primary.url", defaultValue = "jdbc:mysql://localhost:3306/mydb")
    private String dbUrl;

    @EagerValue(value = "db.primary.password", encrypted = true)  // 加密配置
    private String dbPasswordEncrypted;

    @Bean
    public DataSource dataSource(
            @Value("${db.primary.url}") String url,
            @Value("${db.primary.username}") String username,
            @Value("${db.primary.password}") String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        return new HikariDataSource(config);
    }
}
```

对应的 `application.yml`：

```yaml
spring:
  datasource:
    url: ${db.primary.url}
    username: ${db.primary.username}
    password: ${db.primary.password}
```

**复合对象类型（直接注入字段）：**

当 `@EagerValue` 字段类型为 POJO、`List<T>`、`Map<K,V>` 等复合类型时，配置中心会在 Bean 初始化完成后自动通过 Jackson 将 JSON 字符串反序列化为目标类型并直接写入字段，无需手动转换。

```java
@Component
public class RateLimitConfig {

    // Redis 中存储 JSON 数组，如 ["serviceA","serviceB"]
    @EagerValue("rate.limit.whitelist")
    private List<String> whitelist;

    // Redis 中存储 JSON 对象，如 {"qps":100,"burst":200}
    @EagerValue("rate.limit.policy")
    private RateLimitPolicy policy;
}
```

**属性说明：**

| 属性 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `value` | String | 是 | 配置 Key，同时作为注册到 Environment 的 property key |
| `defaultValue` | String | 否 | 默认值，空字符串表示无默认值，缺失时启动失败 |
| `encrypted` | boolean | 否 | 是否为加密配置，true 时自动解密后注册 |

> **注意**：`String` 类型的 `@EagerValue` 字段本身不会被注入值，实际值通过 `@Value("${key}")` 从 Environment 读取。复合对象类型的字段会被直接注入。

### 2.3 @OnConfigChanged — 变更回调

标注在无参方法上，当指定配置 Key 发生变更时，在字段刷新完成后自动调用。

```java
@Component
public class AlipayService {

    @ConfigValue(value = "alipay.app-id", defaultValue = "")
    private volatile String appId;

    @ConfigValue(value = "alipay.private-key", encrypted = true, defaultValue = "")
    private volatile String privateKey;

    private volatile AlipayClient alipayClient;

    // 任意一个 key 变更时触发，此时字段已是最新值
    @OnConfigChanged(keys = {
        "alipay.app-id",
        "alipay.private-key",
        "alipay.public-key"
    })
    public void rebuildClient() {
        if (StringUtils.isNotBlank(appId) && StringUtils.isNotBlank(privateKey)) {
            this.alipayClient = new DefaultAlipayClient(appId, privateKey);
        }
    }
}
```

**注意事项：**
- 被标注的方法必须是无参方法（`public` 或 `package-private` 均可）
- 回调在配置刷新的异步线程中执行，方法内部需自行保证线程安全
- `keys` 中任意一个 key 变更都会触发回调，无需区分是哪个 key 变了

---

## 三、编程式查询

当无法使用字段注入时（如 `@Prototype` Bean、动态 Key 查询），可注入 `ConfigContext` 接口：

```java
@Service
public class DynamicConfigService {

    @Autowired
    private ConfigContext configContext;

    public String getConfig(String key) {
        // 获取普通配置，不存在时返回 null
        return configContext.get(key);
    }

    public String getConfigWithDefault(String key, String defaultValue) {
        // 获取普通配置，不存在时返回默认值
        return configContext.get(key, defaultValue);
    }

    public String getSecureConfig(String key) {
        // 获取加密配置，自动解密后返回明文
        return configContext.getSecure(key);
    }

    public boolean configExists(String key) {
        // 判断配置是否存在
        return configContext.exists(key);
    }
}
```

---

## 四、配置驱动持有者

当一个对象需要由多个配置共同构建，且配置变更后需要重建时，推荐使用 `AbstractConfigDrivenHolder`：

```java
@Component
public class AlipayClientHolder extends AbstractConfigDrivenHolder<AlipayClient> {

    @ConfigValue("alipay.app-id")
    private volatile String appId;

    @ConfigValue(value = "alipay.private-key", encrypted = true)
    private volatile String privateKey;

    @ConfigValue("alipay.gateway-url")
    private volatile String gatewayUrl;

    @Override
    protected AlipayClient buildInstance() {
        // 此方法被调用时，所有字段均已是最新值
        return new DefaultAlipayClient(gatewayUrl, appId, privateKey);
    }

    @Override
    protected String holderName() {
        return "AlipayClientHolder";  // 可选，用于日志
    }
}
```

在业务代码中使用：

```java
@Service
public class PayService {

    @Autowired
    private AlipayClientHolder alipayClientHolder;

    public void pay() {
        // get() 返回当前持有对象，可能为 null
        AlipayClient client = alipayClientHolder.get();

        // require() 返回当前持有对象，为 null 时抛出 IllegalStateException
        AlipayClient client2 = alipayClientHolder.require();
    }
}
```

**生命周期**：Spring 容器启动，字段注入完成后，配置中心自动调用一次 `rebuild()` 完成首次构建；任意绑定的 configKey 发生变更时，配置中心在字段刷新完成后自动调用 `rebuild()`。

---

## 五、加密配置使用

### 5.1 第一步：生成根密钥

使用 `RootKeyGenTool` 生成符合安全要求的根密钥：

```bash
java -cp niming-lite-config-center-security-1.0.0.jar \
  study.niming.lite.config.center.security.tool.RootKeyGenTool \
  --output /secure/root.key
```

输出示例：
```
[OK] 根密钥已生成: /secure/root.key
[INFO] 文件大小: 32 字节
[INFO] 权限已设置为 400（仅所有者可读）
[WARN] 请妥善保管此文件，不要提交到代码仓库！
```

**参数说明**：
| 参数 | 必填 | 说明 |
|------|------|------|
| `--output, -o` | 是 | 根密钥输出文件路径 |

> **安全要求**：根密钥文件权限必须为 400（仅所有者可读），不得提交到代码仓库，不得在多台机器间共享同一个根密钥文件。

也可以用 Python 快速生成：

```bash
python3 -c "import os; open(os.path.expanduser('~/.niming-lite-config-center/root.key'), 'wb').write(os.urandom(32))"
chmod 400 ~/.niming-lite-config-center/root.key
```

### 5.2 第二步：配置根密钥

`RootKeyLoader` 支持多种密钥来源，按以下优先级自动查找：

| 优先级 | 来源 | 适用场景 |
|--------|------|----------|
| 1 | Docker Secret `/run/secrets/root-key` | 容器化部署（推荐） |
| 2 | JVM 参数 `-Dconfig.root.key.path=` | 本地开发、非容器部署 |
| 3 | 默认路径 `/secure/root.key` | 兜底 |

#### 方式一：Docker Secret（容器化部署推荐）

通过 Docker Compose 或 K8s Secret 将密钥文件挂载到容器内的 `/run/secrets/root-key`，应用启动时自动探测，**启动参数中无需传递任何密钥路径**，`ps aux` 和 `docker inspect` 均无法看到密钥信息。

**docker-compose.yml 示例**：

```yaml
services:
  your-app:
    image: your-app:latest
    secrets:
      - root-key
    # ... 其他配置

secrets:
  root-key:
    file: ./keys/root.key   # 宿主机上的密钥文件路径
```

启动命令：

```bash
docker compose up -d
```

> **安全提示**：Docker Secret 以 tmpfs（内存文件系统）方式挂载，不落容器镜像层，容器停止后密钥自动消失。密钥文件仅存放在宿主机，永远不会被打进 Docker 镜像。

如果使用 namespace 隔离模式（每个应用独立密钥），可以在 docker-compose.yml 中按 `{namespace}-root-key` 命名挂载：

```yaml
secrets:
  mail-box-root-key:
    file: ./keys/mail-box-root.key
  other-app-root-key:
    file: ./keys/other-app-root.key
```

#### 方式二：JVM 参数（本地开发）

在启动参数中指定根密钥路径（**必须作为 JVM 参数，放在 `-jar` 之前**）：

```bash
java -Dconfig.root.key.path=/secure/root.key -jar your-app.jar
```

> **注意**：`-Dconfig.root.key.path` 必须是 JVM 参数（`-D` 前缀），不能作为 Spring 参数（`--` 前缀）传入。若所有候选路径均不存在，加密/解密接口将返回错误。

### 5.3 第三步：加密配置值

**方式一：使用命令行工具（推荐用于 CI/CD）**

使用 `ConfigEncryptTool` 将明文加密为密文：

```bash
# 明文通过环境变量传入，不在命令行中直接传值（防止进程列表泄露）
export CONFIG_PLAIN_VALUE="your-secret-value"

java -cp niming-lite-config-center-security-1.0.0.jar \
  study.niming.lite.config.center.security.tool.ConfigEncryptTool \
  --root-key-path /secure/root.key \
  --value-env CONFIG_PLAIN_VALUE \
  --namespace my-app \
  --cek-version 1

# 使用完毕后清除环境变量
unset CONFIG_PLAIN_VALUE
```

**参数说明**：
| 参数 | 必填 | 说明 |
|------|------|------|
| `--root-key-path` | 是 | 根密钥文件路径 |
| `--value-env` | 是 | 包含明文的环境变量名 |
| `--namespace` | 是 | 命名空间 |
| `--cek-version` | 否 | CEK 版本号（默认：1） |

> **安全提示**：明文必须通过环境变量传入，不要直接写在命令行中；使用后立即 `unset` 环境变量。

**方式二：使用管理后台**

启动管理后台后，在「加密工具」卡片中输入明文，点击「加密」即可获得密文，再通过「新增配置」保存，或直接勾选「自动加密」一步完成。详见第八章。

### 5.4 第四步：将密文写入 Redis

推荐通过管理后台的「新增配置」界面保存（自动构建 ConfigMeta 结构）。手动写入时需构建完整 JSON：

```bash
redis-cli SET "my-app:pay.alipay.secret.key" \
  '{"value":"v1:abc123...==:xyz789...==","type":"STRING","encrypted":true,"version":1,"updatedAt":"2025-04-23T10:00:00Z"}'
```

### 5.5 第五步：在代码中使用

```java
@ConfigValue(value = "pay.alipay.secret.key", encrypted = true)
private volatile String alipaySecretKey;
// 启动后 alipaySecretKey 自动被注入解密后的明文值
```

---

## 六、CEK 轮换

定期轮换 CEK 是安全最佳实践，建议每季度执行一次。

使用 `CekRotateTool` 执行轮换：

```bash
java -cp niming-lite-config-center-security-1.0.0.jar \
  study.niming.lite.config.center.security.tool.CekRotateTool \
  --root-key-path /secure/root.key \
  --redis-host 127.0.0.1 \
  --redis-port 6379 \
  --redis-password-env CONFIG_CENTER_REDIS_PASSWORD \
  --namespace my-app \
  --current-version 1
```

**参数说明**：
| 参数 | 必填 | 说明 |
|------|------|------|
| `--root-key-path` | 是 | 根密钥文件路径 |
| `--redis-host` | 否 | Redis 主机地址（默认：127.0.0.1） |
| `--redis-port` | 否 | Redis 端口（默认：6379） |
| `--redis-password-env` | 否 | Redis 密码环境变量名 |
| `--namespace` | 是 | 命名空间 |
| `--current-version` | 是 | 当前 CEK 版本号 |

工具自动完成：
1. 生成新 CEK（版本 2），用 RootKey 加密后存入 Redis
2. SCAN 扫描 namespace 下所有密文配置，用旧 CEK 解密后用新 CEK 重加密
3. 提示将 `niming.lite.config.center.cek.current-version` 更新为 2

轮换完成后，更新配置：

```yaml
niming:
  lite:
    config:
      center:
        cek:
          current-version: 2  # 更新为新版本号
```

> **注意**：轮换期间新旧版本 CEK 并存，滚动发布期间各实例均可正常解密。旧版本 CEK 在 24 小时后可安全删除。

---

## 七、完整配置项参考

```yaml
niming:
  lite:
    config:
      center:
        # ── 基础开关 ──────────────────────────────────────────────
        enabled: true                    # 是否启用配置中心，默认 true

        # ── Redis 连接 ────────────────────────────────────────────
        redis-host: 127.0.0.1            # Redis 主机地址，默认 127.0.0.1
        redis-port: 6379                 # Redis 端口，默认 6379
        redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}  # Redis 密码，建议通过环境变量注入
        redis-username:                          # Redis 6+ ACL 用户名（可选），建议通过环境变量注入
        # 无需配置 redis-db：Starter 启动时自动从 DB0 的准入记录（config-center:app:{namespace}）
        # 中按 namespace+env 精确查找 assignedDb，找不到则直接快速失败。

        # ── 连接模式 ──────────────────────────────────────────────
        redis-mode: standalone           # 连接模式：standalone（单机/主从，默认）或 sentinel（哨兵）
        # 哨兵模式专用（redis-mode=sentinel 时必填）：
        # sentinel-master: mymaster
        # sentinel-nodes:
        #   - 192.168.1.10:26379
        #   - 192.168.1.11:26379

        # ── 隔离策略 ──────────────────────────────────────────────
        namespace: ${spring.application.name}  # 命名空间，默认取 spring.application.name，必填
        env: prod                        # 当前环境标识（如 prod/staging/test/dev），必填

        # ── 加载策略 ──────────────────────────────────────────────
        load-order: redis,local,custom   # 配置源加载顺序，默认 redis,local,custom
        connect-timeout-ms: 3000         # Redis 连接超时（ms），超时后降级至本地配置，默认 3000
        sync-interval-seconds: 30        # 定时全量同步间隔（秒），默认 30
        eager-timeout-ms: 5000           # @EagerValue 优先加载超时（ms），默认 5000

        # 额外的优先加载 Key 列表（逗号分隔，:encrypted 后缀表示加密配置）
        # eager-keys: db.url,db.username,db.password:encrypted

        # ── CEK 版本 ──────────────────────────────────────────────
        cek:
          current-version: 1             # 当前 CEK 版本号，轮换时更新，默认 1
```

---

## 八、管理后台使用

### 8.1 启动管理后台

**方式一：使用 start.sh 脚本（推荐）**

manager 模块提供 `start.sh` 启动脚本，已固化 `-Dconfig.root.key.path` 等关键参数：

```bash
cd niming-lite-config-center-manager
bash start.sh
```

**方式二：手动启动**

```bash
java -jar niming-lite-config-center-manager-1.0.0.jar \
     --server.port=8081 \
     --niming.lite.config.center.redis-host=127.0.0.1 \
     --niming.lite.config.center.redis-port=6379 \
     --niming.lite.config.center.namespace=default \
     --niming.lite.config.center.env=prod \
     --niming.lite.config.center.namespace-root-key-dir=/secure/keys
```

> **重要**：管理端使用 `namespace-root-key-dir` 指定密钥目录，目录下按 `{namespace}-{env}-root.key` 命名规则存放各应用的密钥文件。

启动后访问 [http://localhost:8081](http://localhost:8081) 打开管理界面。

### 8.2 管理端 application.yml 关键配置

```yaml
niming:
  lite:
    config:
      center:
        redis-host: 127.0.0.1
        redis-port: 6379
        # 连接模式：standalone（单机/主从，默认）或 sentinel（哨兵）
        redis-mode: standalone
        # 哨兵模式专用（redis-mode=sentinel 时必填）：
        # sentinel-master: mymaster
        # sentinel-nodes:
        #   - 192.168.1.10:26379
        #   - 192.168.1.11:26379
        namespace: default
        env: prod
        # 密钥目录：管理端按 {namespace}-{env}-root.key 在此目录下查找密钥文件
        namespace-root-key-dir: /secure/keys
        # 各环境对应的 Redis DB 列表（管理端内部使用）。
        # 管理端在注册新应用时，根据此映射为应用分配 assignedDb，并将准入记录
        # 写入 Redis DB0（Key: config-center:app:{namespace}）。
        # 客户端 Starter 启动时直接从 DB0 的准入记录中按 namespace+env 读取 assignedDb，
        # 无需在业务系统中配置 redis-db 或 env-db-mapping。
        env-db-mapping:
          prod:
            - 1
            - 2
          staging:
            - 3
          test:
            - 4
            - 5
          dev:
            - 6
        cek:
          current-version: 1
```

> **注意**：`env-db-mapping` 仅供管理端内部使用，用于在注册新应用时分配 `assignedDb`（一个 `env` 可对应多个 DB）。客户端 Starter 不读取此映射，而是直接从 DB0 的准入记录（`config-center:app:{namespace}`）中按 `namespace + env` 精确查找 `assignedDb`。若需要为某个 `env` 分配特定 DB，在此处补充对应条目即可；管理端无需重启，注册新应用时会自动使用最新映射。

### 8.3 界面功能说明

**顶部状态栏**：显示服务健康状态（正常/异常/离线），实时轮询。

**上下文信息卡片**：展示当前操作的 `namespace` 和 `env`，点击「✏️ 切换」可动态切换，切换后配置列表立即刷新，无需重启服务。

**配置列表**：展示当前 namespace 下所有配置，包含以下信息：
- 配置键：业务 key（不含 namespace 前缀，下文统一称为 `shortKey`）
- Value：明文配置直接展示；加密配置展示完整密文原文（灰色小字）
- 类型（DataType）：STRING / INTEGER / LONG / BOOLEAN / DOUBLE / FLOAT / JSON，带颜色标识
- 说明（desc）：配置的文字说明
- 版本（version）：每次保存自动递增的版本号
- 加密状态：明文（绿色）/ 加密（橙色）
- 操作：查看明文（仅加密配置）、编辑、删除

**批量复制配置**：配置列表支持多选操作。每行左侧有 checkbox，表头有全选 checkbox，选中后顶部工具栏出现「复制到...」和「取消选择」按钮。点击「复制到...」弹出复制目标弹窗，填写目标 DB 编号、`namespace`、`env` 及冲突策略（跳过 / 覆盖），点击「开始复制」后逐条执行并展示每条的 copied / skipped / failed 状态及原因。支持跨 DB 复制（源 DB 与目标 DB 可不同）；冲突策略选择「覆盖」时，目标已有记录的版本号自动递增；复制完成后左侧导航树自动刷新。

**查看明文**：点击加密配置行的「查看明文」按钮，弹窗中绿色区域展示解密后的明文，下方同时展示密文原文，支持一键复制明文。明文仅在当次请求中返回，不持久化。

**新增 / 编辑配置**：填写配置键、Value、数据类型（type）和说明（desc），勾选「自动加密」后保存时自动对 Value 加密后存储。这里的配置键只需要填写业务 key（本文统一称为 `shortKey`），例如 `pay.timeout`，无需手工输入 `namespace` 或 `env` 前缀；当前页面上下文中的 `namespace`/`env` 会由管理端自动带出，前端保存时自动补齐为完整 Redis key（`namespace:shortKey`），后端再通过 `resolveFullConfigKey()` 兼容 `shortKey` 与完整 Redis key 两种传法。类型选择 JSON 时，保存前会对 Value 进行严格 JSON 语法校验，非法 JSON（包括含全角逗号等非标准字符）将被拒绝。

**加密工具**：在「加密工具」卡片中输入明文，点击「加密」生成密文，可复制密文后手动写入 Redis，或通过新增配置界面直接保存。

### 8.4 Namespace / 环境切换

点击上下文卡片中的「✏️ 切换」按钮，在弹窗中输入目标 `namespace` 和 `env`，点击「确认切换」后：

1. 后端 `ManagerProperties` 实例字段立即更新
2. 后续所有 Redis 操作自动使用新的 `namespace`/`env` 构建 Key
3. 配置列表自动刷新，展示目标 `namespace`/`env` 下的配置

> **注意**：切换仅影响管理后台当前会话，不影响业务服务的配置读取。

### 8.5 REST API 参考

所有接口均返回统一格式：

```json
// 成功
{ "success": true, "data": { ... } }

// 失败
{ "success": false, "message": "错误描述" }
```

| 接口 | 方法 | 说明 | 请求体 |
|------|------|------|--------|
| `/api/health` | GET | 健康检查 | - |
| `/api/context` | GET | 获取当前 `namespace`/`env` | - |
| `/api/context` | POST | 切换 `namespace`/`env` | `{"namespace":"x","env":"y"}` |
| `/api/configs` | GET | 获取配置列表（需传 db/namespace/env 参数） | - |
| `/api/configs/{db}/{key:.+}` | GET | 获取单个配置（返回完整 ConfigMeta） | - |
| `/api/configs/save` | POST | 保存配置（请求体中的 `key` 可传 `shortKey` 或完整 Redis key） | `{"db":1,"key":"pay.timeout","namespace":"my-app","env":"prod","value":"yyy","type":"INTEGER","desc":"说明","encrypted":false}` |
| `/api/configs/{key:.+}/delete` | POST | 删除配置 | `{"db":1}` |
| `/api/configs/encrypt` | POST | 加密并保存配置（请求体中的 `key` 可传 `shortKey` 或完整 Redis key） | `{"db":1,"key":"pay.secret","namespace":"my-app","env":"prod","plainText":"yyy","type":"STRING","desc":"说明"}` |
| `/api/configs/decrypt` | POST | 解密查看明文（不修改 Redis） | `{"db":0,"key":"xxx"}` |
| `/api/configs/copy` | POST | 批量复制配置到指定 DB/Namespace/Env | `{"keys":["k1","k2"],"sourceDb":0,"targetDb":1,"targetNamespace":"ns","targetEnv":"prod","conflict":"skip"}` |
| `/api/encrypt` | POST | 加密明文（不写入 Redis） | `{"db":5,"namespace":"x","env":"dev","plainText":"xxx"}` |
| `/api/cek/version` | GET | 查询 CEK 版本 | - |
| `/api/cek/init` | POST | 初始化 CEK | - |
| `/api/nav` | GET | 获取导航树（跨 DB 聚合，含在线状态） | - |
| `/api/registry` | GET | 获取应用注册列表（含实例在线状态） | - |
| `/api/admin/app/list` | GET | 查询已注册应用列表 | - |
| `/api/admin/app/register-upload` | POST (multipart) | 注册应用（文件上传模式） | `namespace`, `env`, `assignedDb`, `rootKeyFile`（文件）, `remark` |
| `/api/admin/app/export-key` | GET | 导出指定应用的 root.key 文件 | `?namespace=x&env=y` |
| `/api/admin/app/disable` | POST | 禁用应用（env 可选，不传则禁用所有 env） | `{"namespace":"x","env":"prod"}` |
| `/api/admin/app/enable` | POST | 启用应用（env 可选，不传则启用所有 env） | `{"namespace":"x","env":"prod"}` |

**`/api/configs` 返回示例**：

```json
{
  "success": true,
  "data": [
    {
      "key": "pay.timeout",
      "value": "5000",
      "type": "INTEGER",
      "desc": "支付超时时间（毫秒）",
      "encrypted": false,
      "version": 3,
      "updatedAt": "2025-04-23T10:00:00Z"
    },
    {
      "key": "pay.secret.key",
      "value": "v1:abc...==:xyz...==",
      "type": "STRING",
      "desc": "支付密钥",
      "encrypted": true,
      "version": 1,
      "updatedAt": "2025-04-20T08:00:00Z"
    }
  ]
}
```

**`/api/configs/save` 请求体说明**：

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `key` | String | 是 | 配置键字段，推荐直接传业务 key（本文统一称为 `shortKey`，不含 namespace 前缀）；如需兼容旧调用，也可传完整 Redis key |
| `namespace` | String | 条件必填 | 当 `key` 传 `shortKey` 时必填，后端据此自动补全完整 Redis key |
| `env` | String | 否 | 目标环境；主要用于日志、DB/CEK/`root.key` 解析，通常直接传当前页面上下文，用户无需把 `env` 手工写入 key |
| `value` | String | 是 | 配置值（明文） |
| `type` | String | 否 | 数据类型，默认 `STRING`，可选值：`STRING`/`INTEGER`/`LONG`/`BOOLEAN`/`DOUBLE`/`FLOAT`/`JSON` |
| `desc` | String | 否 | 配置说明 |
| `encrypted` | boolean | 否 | 是否加密存储，默认 `false` |

> **注意**：save 和 encrypt 接口的配置键通过请求体中的 `key` 字段传递，不放在 URL 路径中。这样可以完全避免含点号的 key（如 `alipay.mp.shouxinzhushou.secret`）被 Spring MVC 识别为文件扩展名而截断导致 404/500 错误。

---

## 九、Redis Key 规范

配置中心在 Redis 中使用以下 Key 格式（单机/主从/哨兵模式统一）：

| 类型 | Redis key 格式 |
|------|---------------|
| 普通/加密配置 | `{namespace}:{shortKey}` |
| CEK 存储 | `{namespace}:cek:{version}` |

> **CEK 存储位置**：CEK 存储在该 namespace 对应的业务 DB（`assignedDb`）中，与业务配置同库。客户端只读取自己 namespace 对应 DB 中的 CEK，不同 namespace 的 CEK 相互隔离，互不干扰。

**示例**（namespace=`my-app`，env=`prod`）：

```bash
my-app:pay.timeout          # 普通配置（Value 为 ConfigMeta JSON）
my-app:pay.secret.key       # 加密配置（ConfigMeta.value 为密文）
my-app:cek:1                # CEK 版本 1
```

---

## 十、多环境配置

### 10.1 多 DB 隔离（推荐）

不同环境使用同一 Redis 实例的不同 DB，DB 分配由管理端集中维护，业务系统只需声明自己的 `env`：

```yaml
# application-prod.yml
niming:
  lite:
    config:
      center:
        env: prod   # 只需声明 env，DB 编号由 Starter 启动时从 DB0 自动查询
```

```yaml
# application-staging.yml
niming:
  lite:
    config:
      center:
        env: staging
```

启动时指定 profile：`java -Dspring.profiles.active=prod -jar app.jar`

> **前提**：该应用必须已在管理后台完成注册（包含对应 `env` 条目），且管理端已启动。Starter 启动时从 DB0 的准入记录中按 `namespace + env` 精确查找 `assignedDb`，找不到或已禁用则直接快速失败。

### 10.2 哨兵模式多环境

哨兵模式下多环境隔离策略与单机模式完全一致，只需在 `redis-mode` 切换为 `sentinel` 并配置哨兵节点，`env` 声明方式不变：

```yaml
# application-prod.yml
niming:
  lite:
    config:
      center:
        redis-mode: sentinel
        sentinel-master: mymaster
        sentinel-nodes:
          - 192.168.1.10:26379
          - 192.168.1.11:26379
          - 192.168.1.12:26379
        env: prod
```

---

## 十一、健康检查

引入 `spring-boot-starter-actuator` 后，访问 `/actuator/health` 查看配置中心状态：

```bash
curl http://localhost:8080/actuator/health
```

响应示例（正常）：

```json
{
  "status": "UP",
  "components": {
    "configCenter": {
      "status": "UP",
      "details": {
        "redisConnected": true,
        "currentSource": "redis",
        "degraded": false,
        "lastSyncTime": "2024-01-01T10:00:00Z",
        "lastSyncResult": "SUCCESS",
        "namespace": "my-app",
        "env": "prod",
        "cekVersion": 1,
        "keyspaceNotificationEnabled": true
      }
    }
  }
}
```

响应示例（Redis 不可用，已降级）：

```json
{
  "status": "DEGRADED",
  "components": {
    "configCenter": {
      "status": "DEGRADED",
      "details": {
        "redisConnected": false,
        "currentSource": "local",
        "degraded": true,
        "degradeReason": "Redis connection unavailable"
      }
    }
  }
}
```

---

## 十二、审计日志配置

配置中心使用独立 Logger `niming.lite.config.center.audit`，可通过 logback 配置输出到独立文件：

```xml
<!-- logback-spring.xml -->
<appender name="AUDIT" class="ch.qos.logback.core.rolling.RollingFileAppender">
    <file>logs/config-audit.log</file>
    <rollingPolicy class="ch.qos.logback.core.rolling.TimeBasedRollingPolicy">
        <fileNamePattern>logs/config-audit.%d{yyyy-MM-dd}.log</fileNamePattern>
        <maxHistory>90</maxHistory>
    </rollingPolicy>
    <encoder>
        <pattern>%msg%n</pattern>
    </encoder>
</appender>

<logger name="niming.lite.config.center.audit" level="INFO" additivity="false">
    <appender-ref ref="AUDIT"/>
</logger>
```

审计日志格式：

```
[CONFIG-AUDIT] time=2024-01-01T10:00:00Z source=KEYSPACE_NOTIFY namespace=my-app key=pay.timeout result=SUCCESS before=5000 after=3000
```

---

## 十三、自定义持久化扩展

实现 `ConfigPersistent` 接口，声明为 Spring Bean 即可自动注册到加载链：

```java
@Component
public class MysqlConfigPersistent implements ConfigPersistent {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Override
    public String load(String namespace, String key) {
        try {
            return jdbcTemplate.queryForObject(
                "SELECT value FROM config WHERE namespace=? AND key=?",
                String.class, namespace, key);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    @Override
    public void save(String namespace, String key, String value) {
        jdbcTemplate.update(
            "INSERT INTO config(namespace, key, value) VALUES(?,?,?) " +
            "ON DUPLICATE KEY UPDATE value=?",
            namespace, key, value, value);
    }

    @Override
    public void delete(String namespace, String key) {
        jdbcTemplate.update(
            "DELETE FROM config WHERE namespace=? AND key=?",
            namespace, key);
    }

    @Override
    public int order() {
        return 50;  // 优先级高于本地 YAML（order=100），低于 Redis
    }
}
```

---

## 十四、常见问题

**Q：启动报错 "niming.lite.config.center.namespace 未配置"**

A：请确保 `spring.application.name` 或 `niming.lite.config.center.namespace` 已配置，且值不为空字符串或 `"null"`。

**Q：启动报错 "应用 'xxx' 未注册环境 'yyy'"**

A：Starter 启动时从 Redis DB0 的准入记录（`config-center:app:{namespace}`）中按 `namespace + env` 精确匹配，找不到则拒绝启动。有两种可能原因：① 管理端尚未启动或启动失败，导致 DB0 中没有准入记录，请先确认管理端正常运行；② 该应用尚未在管理后台注册当前 `env`，请联系管理员在「应用管理」页面为该应用注册对应环境后再启动。

**Q：启动报错 "应用 'xxx' 在环境 'yyy' 的准入已被禁用"**

A：该应用在当前 env 的准入状态为 `disabled`，Starter 直接拒绝启动。请联系管理员在管理后台「应用管理」页面启用对应 env 后再启动。

**Q：启动报错 "以下配置项缺失且无默认值"**

A：Redis 中对应的完整 Redis key 不存在，且注解未设置 `defaultValue`。请先向 Redis 写入配置，或为注解添加默认值。

**Q：配置变更后没有实时生效**

A：检查 Redis 是否开启了 Keyspace Notification。执行 `redis-cli CONFIG SET notify-keyspace-events KEA` 开启，或等待定时同步（默认 30 秒）。如果问题只出现在 `@ConfigValue` 标注的 `static` 字段上，还要进一步确认该字段所在类已经是 Spring Bean；未纳入 Spring 容器的类不会被 `BeanConfigIndex.build()` 扫描，因而既不会完成初始注入，也不会参与后续刷新。

**Q：@EagerValue 标注的配置没有生效**

A：确认 `@EagerValue` 字段所在类与 Spring Boot 主类在同一包或子包下（扫描范围限制）。如果字段在内嵌类中，可在 `niming.lite.config.center.scan-package` 中使用 `nested:` 协议前缀指定外层类（如 `nested:com.example.Outer`）。也可通过 `niming.lite.config.center.eager-keys` 配置项补充额外的 key。

**Q：加密配置解密失败**

A：检查以下几点：① 管理端 `namespace-root-key-dir` 是否已配置，目录下是否存在 `{namespace}-{env}-root.key` 文件；② DB0 中该应用的准入记录（`config-center:app:{namespace}`）里对应 `env` 的 `assignedDb` 是否正确，DB 分配错误会导致管理端在错误的 DB 下查找配置；③ `niming.lite.config.center.cek.current-version` 是否与 Redis 中的 CEK 版本一致。管理后台支持 `decryptWithFallback`，会自动尝试当前版本及前两个旧版本 CEK，若仍失败则说明 CEK 本身已损坏，需重新生成 CEK 并重新加密配置。

**Q：管理后台显示应用始终离线**

A：在线判断需要同时满足两个条件：注册记录中 `online` 字段为 `true`，且 `lastHeartbeat` 距当前时间 ≤ 90 秒。若 Redis 中的注册记录是旧版本写入的（不含 `online` 字段），需重启业务服务让新版 SDK 重新写入带 `online` 字段的注册记录。

**Q：管理端加密/解密接口返回「根密钥文件不存在」**

A：管理端使用 `namespace-root-key-dir` + `{namespace}-{env}-root.key` 命名规则定位密钥文件。请检查：① 管理端 `application.yml` 中 `namespace-root-key-dir` 是否已配置且目录存在；② DB0 中该应用的准入记录（`config-center:app:{namespace}`）里对应 `env` 的 `assignedDb` 是否正确，DB 分配错误会导致管理端用错误的 `env` 拼接文件名；③ keys 目录下是否存在 `{namespace}-{env}-root.key` 文件（如 `mail-box-dev-root.key`）。

**Q：保存 JSON 类型配置时报错**

A：`type=JSON` 的配置值会进行严格 JSON 语法校验。请确认 value 是合法的 JSON 字符串，注意不能包含全角逗号（`，`）、全角括号等非标准字符。

**Q：如何禁用配置中心（如单元测试）**

A：在测试配置中添加 `niming.lite.config.center.enabled=false`，配置中心将完全不启动。

**Q：Redis 密码如何安全传入**

A：通过环境变量注入，在 `application.yml` 中使用占位符：

```yaml
niming:
  lite:
    config:
      center:
        redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}
        redis-username: ${CONFIG_CENTER_REDIS_USERNAME:}  # Redis 6+ ACL 用户名，可选
```

启动时设置环境变量：`export CONFIG_CENTER_REDIS_PASSWORD=your-password`

**Q：Redis 6+ ACL 账号如何配置**

A：Redis 6.0 引入了 ACL（访问控制列表），支持多用户认证。若 Redis 服务端配置了 ACL 用户，需同时提供用户名和密码：

```yaml
niming:
  lite:
    config:
      center:
        redis-username: ${CONFIG_CENTER_REDIS_USERNAME:}  # ACL 用户名
        redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}  # ACL 密码
```

启动时设置环境变量：
```bash
export CONFIG_CENTER_REDIS_USERNAME=my-app-user
export CONFIG_CENTER_REDIS_PASSWORD=your-password
```

> **注意**：客户端 Redis 账号建议仅授予读权限（`~* &* +@read`），配置中心 Starter 在正常运行时不执行任何写操作。CEK 初始化等写操作由管理端负责，不由客户端执行。

**Q：客户端 Redis 账号只有读权限，会影响功能吗**

A：不影响。客户端 Starter 在正常运行时只执行读操作（GET、SCAN、SUBSCRIBE 等），不执行任何写操作。注册记录（`AppRegistryService`）写入 DB0，若客户端账号无写权限，注册功能会自动降级：连续 3 次心跳失败后停止心跳线程，不影响配置读取。可通过 `niming.lite.config.center.registry.enabled=false` 显式关闭注册功能。

**Q：管理后台如何切换到不同环境的配置**

A：点击管理后台右上角「✏️ 切换」按钮，在弹窗中修改 `namespace` 和/或 `env`，确认后立即生效，配置列表自动刷新。无需重启服务。

**Q：管理后台如何查看加密配置的明文**

A：在配置列表中，加密类型的配置行会显示「查看明文」按钮，点击后弹窗展示解密后的明文及密文原文，支持一键复制明文。

---

## 十五、注意事项

- 所有使用 `@ConfigValue` 的字段必须声明为 `volatile`（含 `encrypted = true` 的加密配置字段）
- `@EagerValue` 支持 `String` 及复合对象（POJO、`List`、`Map` 等）类型字段；`String` 类型字段本身不会被注入值，实际值通过 `@Value("${key}")` 从 Environment 读取；复合对象类型字段会被直接注入
- 审计日志只在配置值真正发生变化时才写入；JSON 类型配置通过 `JsonNode.equals` 做语义比较，复合对象先序列化为 JSON 再比较，消除字段顺序差异导致的误判
- 根密钥文件不得提交到代码仓库，建议通过 Docker Secret、K8s Secret 或密钥管理系统（KMS）分发
- Redis 密码、根密钥等敏感信息不得明文写入配置文件；容器化部署推荐通过 Docker Secret 注入（密钥自动挂载到 `/run/secrets/`，启动参数中不暴露任何路径），非容器环境可通过环境变量或 JVM 参数传入
- `@EagerValue` 适用于连接类配置（数据库、Redis、MQ 等），普通业务配置使用 `@ConfigValue`
- CEK 轮换建议在业务低峰期执行，轮换期间保持旧版本 CEK 至少 24 小时后再删除
- 配置中心使用独立的 Redis 连接工厂，与宿主工程的 Redis 连接互不干扰
- 管理后台仅供内部运维使用，生产环境建议通过网络层（VPN/防火墙）限制访问，不要暴露到公网
- Redis Value 统一存储为 ConfigMeta JSON 格式，推荐通过管理后台写入；直接用 redis-cli 写入时需自行构建完整 JSON
