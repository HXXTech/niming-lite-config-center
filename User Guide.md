# 轻量级配置中心使用手册

> 版本：1.2.0 | 适用环境：Java 8+，Spring Boot 2.x

---

## 目录

1. [简介](#1-简介)
2. [快速接入](#2-快速接入)
3. [配置项说明](#3-配置项说明)
4. [注解使用指南](#4-注解使用指南)
5. [加密配置](#5-加密配置)
6. [连接类配置优先加载](#6-连接类配置优先加载)
7. [动态刷新机制](#7-动态刷新机制)
8. [本地降级缓存](#8-本地降级缓存)
9. [健康检查](#9-健康检查)
10. [运维工具](#10-运维工具)
11. [多环境隔离](#11-多环境隔离)
12. [常见问题](#12-常见问题)

---

## 1. 简介

轻量级配置中心（niming-lite-config-center）是一个基于 Redis 的 Spring Boot Starter，提供以下核心能力：

- **集中管理**：所有服务配置统一存储在 Redis，支持实时推送变更
- **动态刷新**：通过 Redis Keyspace Notification 实现毫秒级热更新，无需重启服务
- **加密存储**：敏感配置（数据库密码、密钥等）采用 AES-256-CBC 双层加密存储
- **连接类配置优先加载**：数据库、ES、MQ 等连接参数在 Bean 初始化前就绪，彻底解决启动时序问题
- **高可用降级**：Redis 不可用时自动降级到本地 YAML 缓存，服务不中断
- **启动校验**：应用启动时自动检测必填配置缺失，快速暴露问题

### 架构概览

```
┌─────────────────────────────────────────────────────────────┐
│                        JVM 启动流程                          │
│                                                             │
│  prepareEnvironment()                                       │
│    └─ ConfigCenterEnvironmentPostProcessor                  │
│         ├─ 扫描 @EagerValue 字段                             │
│         ├─ 从 Redis 同步拉取连接类配置                        │
│         └─ 注入 Spring Environment（@Value 可读取）           │
│                                                             │
│  refreshContext()                                           │
│    ├─ 数据库/ES/MQ Bean 初始化（配置已就绪 ✓）               │
│    └─ ContextRefreshedEvent                                 │
│         └─ ConfigCenterAutoConfiguration                    │
│              ├─ 全量注入 @ConfigValue / @EncryptedValue 字段       │
│              ├─ 启动校验（必填配置检查）                       │
│              └─ 启动定时同步 + Keyspace 监听                  │
└─────────────────────────────────────────────────────────────┘
```

---

## 2. 快速接入

### 2.1 添加依赖

在业务服务的 `pom.xml` 中引入：

```xml
<dependency>
    <groupId>study.niming</groupId>
    <artifactId>niming-lite-config-center</artifactId>
    <version>1.2.0</version>
</dependency>
```

### 2.2 最小化配置

在 `application.yml` 中添加：

```yaml
spring:
  application:
    name: my-service          # 服务名，自动作为配置中心 namespace 使用

config:
  center:
    redis-host: 127.0.0.1    # Redis 地址
    redis-port: 6379          # Redis 端口
    redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}  # Redis 密码，必须通过环境变量注入，禁止明文写入
    env: prod                 # 当前环境标识（prod / staging / test），决定使用哪个 Redis DB
```

> **安全提示**：Redis 密码禁止明文写入配置文件，务必通过环境变量注入。

### 2.3 写入第一条配置

使用 `redis-cli` 向 Redis 写入配置（Key 格式为 `{namespace}:{key}`）：

```bash
# Key 格式：{namespace}:{configKey}
# my-service        → spring.application.name（namespace）
# app.greeting      → 配置 key，对应 @ConfigValue("app.greeting") 注入的字段
redis-cli SET my-service:app.greeting "Hello, World!"
```

### 2.4 在 Bean 中读取配置

```java
import study.niming.lite.config.center.annotation.ConfigValue;

@Service
public class GreetingService {

    @ConfigValue("app.greeting")
    private volatile String greeting;

    public String getGreeting() {
        return greeting;
    }
}
```

启动服务后，`greeting` 字段会自动注入 Redis 中的值，并在配置变更时实时刷新。

---

## 3. 配置项说明

所有配置项以 `config.center` 为前缀，完整说明如下：

| 配置项 | 类型 | 默认值 | 说明 |
|--------|------|--------|------|
| `enabled` | boolean | `true` | 是否启用配置中心，`false` 时完全跳过 |
| `redis-host` | String | `127.0.0.1` | Redis 地址 |
| `redis-port` | int | `6379` | Redis 端口 |
| `redis-password` | char[] | — | Redis 密码，**建议通过环境变量注入** |
| `redis-db` | int | `0` | Redis DB 编号（非 cluster 模式下的默认值） |
| `namespace` | String | `spring.application.name` | 命名空间，作为 Redis Key 前缀 |
| `env` | String | `prod` | 当前环境标识 |
| `cluster-mode` | boolean | `false` | 是否为 Redis Cluster 模式 |
| `env-db-mapping` | Map | `prod:0, staging:1, test:2` | 各环境对应的 Redis DB 编号 |
| `load-order` | String | `redis,local,custom` | 配置源加载顺序，逗号分隔 |
| `connect-timeout-ms` | int | `3000` | Redis 连接超时（ms） |
| `sync-interval-seconds` | int | `30` | 定时全量同步间隔（秒） |
| `eager-timeout-ms` | int | `5000` | `@EagerValue` 优先加载超时（ms） |
| `cek.current-version` | int | `1` | 当前 CEK 版本号 |

### Redis Key 格式

| 模式 | Key 格式 |
|------|---------|
| 单机模式（默认） | `{namespace}:{key}` |
| Cluster 模式 | `{env}:{namespace}:{key}` |

**示例**：服务名 `my-service`，配置 key 为 `db.password`，单机模式下 Redis Key 为 `my-service:db.password`。

---

## 4. 注解使用指南

配置中心提供三个注解，覆盖不同场景：

| 注解 | 适用场景 | 注入时机 | 支持动态刷新 |
|------|---------|---------|------------|
| `@ConfigValue` | 普通业务配置 | ContextRefreshedEvent | ✓ |
| `@EncryptedValue` | 加密敏感配置 | ContextRefreshedEvent | ✓ |
| `@EagerValue` | 连接类配置（DB/ES/MQ） | prepareEnvironment | ✗（启动时一次性加载） |

### 4.1 @ConfigValue — 普通配置

```java
@Service
public class OrderService {

    // 基本用法
    @ConfigValue("order.timeout.ms")
    private volatile Integer timeoutMs;

    // 带默认值（配置不存在时使用默认值，不会导致启动失败）
    @ConfigValue(value = "order.max.retry", defaultValue = "3")
    private volatile Integer maxRetry;

    // 支持 String、Integer、Long、Boolean 及 JSON 对象
    @ConfigValue("feature.flags")
    private volatile FeatureFlags featureFlags;  // 自动 JSON 反序列化
}
```

**注意事项**：
- 字段必须声明为 `volatile`，保证动态刷新时的内存可见性
- 支持类型：`String`、`Integer`/`int`、`Long`/`long`、`Boolean`/`boolean`、任意 POJO（JSON 反序列化）
- 无默认值且配置缺失时，启动校验阶段会抛出异常，服务启动失败

### 4.2 @EncryptedValue — 加密配置

```java
@Service
public class PaymentService {

    // 加密配置，组件自动解密，业务代码直接使用明文
    @EncryptedValue("pay.alipay.secret.key")
    private volatile String alipaySecretKey;

    @EncryptedValue(value = "pay.wechat.api.key", defaultValue = "")
    private volatile String wechatApiKey;
}
```

**注意事项**：
- Redis 中存储的是密文（格式：`v1:{Base64(IV)}:{Base64(CipherText)}`）
- 组件自动完成：读取密文 → AES-256 解密 → 注入明文，业务代码无感知
- 审计日志中加密配置的值显示为 `[REDACTED]`，不会泄露明文

### 4.3 @EagerValue — 连接类配置优先加载

详见第 6 节。

---

## 5. 加密配置

### 5.1 密钥体系

配置中心采用双层密钥体系，兼顾安全性与可运维性：

```
RootKey（根密钥）
  └─ 存储在服务器本地文件（/secure/root.key），权限 400
  └─ 用于加密/解密 CEK

CEK（配置加密密钥，Content Encryption Key）
  └─ 存储在 Redis（密文形式）
  └─ 用于加密/解密实际配置值
  └─ 支持版本化轮换
```

### 5.2 初始化根密钥

**首次部署时执行一次**，生成根密钥文件：

```bash
java -cp niming-lite-config-center-1.2.0.jar \
  study.niming.lite.config.center.tool.RootKeyGenTool \
  --output /secure/root.key
```

生成后文件权限自动设置为 `400`（仅所有者可读）。

> **重要**：根密钥文件丢失后，所有 CEK 均无法解密，进而导致所有加密配置无法读取。请务必做好备份，并严格控制访问权限。

配置根密钥路径（通过 JVM 参数或环境变量）：

```bash
# 方式一：JVM 参数
java -Dconfig.root.key.path=/secure/root.key -jar my-service.jar

# 方式二：环境变量
export CONFIG_ROOT_KEY_PATH=/secure/root.key
```

### 5.3 加密一个配置值

使用 `ConfigEncryptTool` 对明文进行加密，产出可直接写入 Redis 的密文：

```bash
# 1. 将明文放入环境变量（避免出现在命令行历史中）
export CONFIG_PLAIN_VALUE="my-secret-password"

# 2. 执行加密
java -cp niming-lite-config-center-1.2.0.jar \
  study.niming.lite.config.center.tool.ConfigEncryptTool \
  --root-key-path /secure/root.key \
  --value-env CONFIG_PLAIN_VALUE \
  --namespace my-service \
  --cek-version 1 \
  --redis-host 127.0.0.1 \
  --redis-port 6379 \
  --redis-password-env CONFIG_CENTER_REDIS_PASSWORD

# 3. 清除环境变量
unset CONFIG_PLAIN_VALUE
```

输出示例：
```
[OK] 加密成功（使用 CEK 版本 1），密文如下（请将其写入 Redis 对应 Key）：
v1:abc123...==:xyz789...==
```

### 5.4 写入加密配置

将上一步输出的密文写入 Redis：

```bash
# my-service:db.password  → 数据库密码，加密存储
# 值格式：v1:{Base64(IV)}:{Base64(CipherText)}，由 ConfigEncryptTool 生成
redis-cli SET my-service:db.password "v1:abc123...==:xyz789...=="
```

### 5.5 CEK 轮换

定期轮换 CEK 可降低密钥泄露风险。轮换过程自动完成新 CEK 生成和历史密文重加密：

```bash
java -cp niming-lite-config-center-1.2.0.jar \
  study.niming.lite.config.center.tool.CekRotateTool \
  --root-key-path /secure/root.key \
  --redis-host 127.0.0.1 \
  --redis-port 6379 \
  --redis-password-env CONFIG_CENTER_REDIS_PASSWORD \
  --namespace my-service \
  --current-version 1
```

轮换完成后，按提示将 `config.center.cek.current-version` 更新为新版本号，并滚动重启服务。旧版本 CEK 在 24 小时后可安全删除（过渡期内新旧版本均可解密）。

---

## 6. 连接类配置优先加载

### 6.1 问题背景

数据库连接池、ES 客户端、MQ 连接工厂等 Bean 在 Spring `refreshContext()` 阶段初始化，而 `@ConfigValue` / `@EncryptedValue` 的注入发生在 `ContextRefreshedEvent`（所有 Bean 初始化完成之后）。

这意味着：如果数据库密码存储在配置中心，连接池 Bean 初始化时还拿不到正确的密码，导致连接失败。

### 6.2 解决方案：@EagerValue

`@EagerValue` 注解标注的配置会在 `prepareEnvironment()` 阶段（Bean 初始化之前）同步从 Redis 拉取，并注册到 Spring `Environment`。后续所有 `@Value("${key}")` 均可正常读取。

### 6.3 使用方式

**第一步**：在配置类中用 `@EagerValue` 标注需要优先加载的字段：

```java
@Configuration
public class DataSourceConfig {

    // 声明需要优先加载的 key（字段值本身不使用，仅作声明）
    @EagerValue("db.primary.url")
    private String dbUrl;

    @EagerValue("db.primary.username")
    private String dbUsername;

    // 加密配置加上 encrypted = true，组件自动解密后注入 Environment
    @EagerValue(value = "db.primary.password", encrypted = true)
    private String dbPassword;

    // 使用标准 @Value 读取（此时 Environment 中已有值）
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

**第二步**：在 `application.yml` 中用占位符引用（key 与 `@EagerValue` 中一致）：

```yaml
spring:
  datasource:
    url: ${db.primary.url}
    username: ${db.primary.username}
    password: ${db.primary.password}
```

**第三步**：向 Redis 写入对应配置：

```bash
# my-service:db.primary.url       → 主库 JDBC 连接地址，对应 @EagerValue("db.primary.url")
redis-cli SET my-service:db.primary.url "jdbc:mysql://db-host:3306/mydb"

# my-service:db.primary.username  → 主库登录用户名，对应 @EagerValue("db.primary.username")
redis-cli SET my-service:db.primary.username "app_user"

# my-service:db.primary.password  → 主库密码，加密存储，对应 @EagerValue(value="db.primary.password", encrypted=true)
# 值由 ConfigEncryptTool 生成，格式：v1:{Base64(IV)}:{Base64(CipherText)}
redis-cli SET my-service:db.primary.password "v1:..."
```

### 6.4 加载策略与失败处理

| 优先级 | 来源 | 说明 |
|--------|------|------|
| 1 | Redis | 超时时间由 `eager-timeout-ms` 控制，默认 5s |
| 2 | 本地 YAML 缓存 | Redis 不可用时降级，读取上次成功同步的缓存 |
| 3 | `defaultValue` | 缓存也无值时使用注解中的默认值 |
| — | 启动失败 | 三者均无值时抛出异常，快速暴露问题 |

### 6.5 与 @ConfigValue 的对比

| 维度 | @EagerValue | @ConfigValue / @EncryptedValue |
|------|-------------|--------------------------|
| 注入时机 | Bean 初始化之前 | 所有 Bean 初始化完成后 |
| 读取方式 | 通过 `@Value("${key}")` | 直接注入字段 |
| 动态刷新 | 不支持（启动时一次性） | 支持实时热更新 |
| 适用场景 | 连接类参数（地址、密码） | 运行时业务参数（超时、开关） |

---

## 7. 动态刷新机制

### 7.1 Keyspace Notification（实时推送）

配置中心通过订阅 Redis Keyspace Notification 实现配置变更的实时感知。当 Redis 中某个配置 Key 发生 `SET` 或 `DEL` 操作时，监听器立即触发对应字段的刷新。

**前置条件**：Redis 需开启 Keyspace Notification：

```bash
redis-cli CONFIG SET notify-keyspace-events KEA
```

或在 `redis.conf` 中配置：

```
notify-keyspace-events KEA
```

### 7.2 定时全量同步（兜底机制）

即使 Keyspace Notification 不可用，配置中心也会按 `sync-interval-seconds`（默认 30 秒）执行全量同步，确保配置最终一致。

### 7.3 刷新失败重试

刷新失败时自动进行指数退避重试（最多 3 次，间隔 1s → 2s → 4s），重试在独立线程池中异步执行，不阻塞 Keyspace 监听线程。

### 7.4 更新配置示例

直接通过 `redis-cli` 更新配置，服务无需重启：

```bash
# my-service:order.timeout.ms     → 订单超时时间（毫秒），普通配置，对应 @ConfigValue("order.timeout.ms")
redis-cli SET my-service:order.timeout.ms 10000

# my-service:pay.alipay.secret.key → 支付宝密钥，加密配置，对应 @EncryptedValue("pay.alipay.secret.key")
# 需先用 ConfigEncryptTool 对新密钥加密，再将密文写入
redis-cli SET my-service:pay.alipay.secret.key "v1:new-cipher..."

# my-service:feature.flags        → 功能开关，删除后字段恢复为 defaultValue，无默认值则置为 null
redis-cli DEL my-service:feature.flags
```

---

## 8. 本地降级缓存

### 8.1 缓存机制

每次从 Redis 成功读取配置后，配置中心自动将值同步到本地 YAML 文件。Redis 不可用时，自动降级读取本地缓存，保证服务可用性。

缓存文件默认位于：

```
~/.config-center/cache/
  ├── config-plain.yml    # 普通配置缓存（明文）
  └── config-secure.yml   # 加密配置缓存（密文，不解密存储）
```

### 8.2 缓存文件格式

```yaml
# config-plain.yml 示例
my-service:
  order.timeout.ms: "5000"
  order.max.retry: "3"
  app.greeting: "Hello, World!"
```

### 8.3 写入安全性

缓存文件采用"写临时文件 + 原子 rename"策略，进程崩溃时不会产生损坏的缓存文件，降级缓存始终可读。

---

## 9. 健康检查

配置中心集成 Spring Boot Actuator，提供健康检查端点：

```
GET /actuator/health
```

响应示例（Redis 正常）：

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
        "lastSyncTime": "2024-01-15T10:30:00Z",
        "lastSyncResult": "SUCCESS",
        "namespace": "my-service",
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
  "details": {
    "redisConnected": false,
    "currentSource": "local",
    "degraded": true,
    "degradeReason": "Redis connection unavailable",
    "lastSyncResult": "FAILED"
  }
}
```

---

## 10. 运维工具

配置中心提供三个命令行工具，均通过 `java -cp` 方式运行。

### 10.1 RootKeyGenTool — 根密钥生成

```bash
java -cp niming-lite-config-center-1.2.0.jar \
  study.niming.lite.config.center.tool.RootKeyGenTool \
  --output /secure/root.key
```

| 参数 | 必填 | 说明 |
|------|------|------|
| `--output` | 是 | 根密钥文件输出路径 |

### 10.2 ConfigEncryptTool — 配置值加密

```bash
export CONFIG_PLAIN_VALUE="your-secret"
export CONFIG_CENTER_REDIS_PASSWORD="redis-password"

java -cp niming-lite-config-center-1.2.0.jar \
  study.niming.lite.config.center.tool.ConfigEncryptTool \
  --root-key-path /secure/root.key \
  --value-env CONFIG_PLAIN_VALUE \
  --namespace my-service \
  --cek-version 1 \
  --redis-host 127.0.0.1 \
  --redis-port 6379 \
  --redis-password-env CONFIG_CENTER_REDIS_PASSWORD

unset CONFIG_PLAIN_VALUE
```

| 参数 | 必填 | 默认值 | 说明 |
|------|------|--------|------|
| `--root-key-path` | 是 | — | 根密钥文件路径 |
| `--value-env` | 是 | — | 包含明文的环境变量名 |
| `--namespace` | 否 | `default` | 服务命名空间 |
| `--cek-version` | 否 | `1` | CEK 版本号 |
| `--redis-host` | 否 | `127.0.0.1` | Redis 地址 |
| `--redis-port` | 否 | `6379` | Redis 端口 |
| `--redis-password-env` | 否 | — | 包含 Redis 密码的环境变量名 |

### 10.3 CekRotateTool — CEK 轮换

```bash
java -cp niming-lite-config-center-1.2.0.jar \
  study.niming.lite.config.center.tool.CekRotateTool \
  --root-key-path /secure/root.key \
  --redis-host 127.0.0.1 \
  --redis-port 6379 \
  --redis-password-env CONFIG_CENTER_REDIS_PASSWORD \
  --namespace my-service \
  --current-version 1
```

| 参数 | 必填 | 默认值 | 说明 |
|------|------|--------|------|
| `--root-key-path` | 是 | — | 根密钥文件路径 |
| `--namespace` | 否 | `default` | 服务命名空间 |
| `--current-version` | 否 | `1` | 当前 CEK 版本号，工具自动生成 `current+1` 版本 |
| `--redis-host` | 否 | `127.0.0.1` | Redis 地址 |
| `--redis-port` | 否 | `6379` | Redis 端口 |
| `--redis-password-env` | 否 | — | 包含 Redis 密码的环境变量名 |

**轮换步骤**：

1. 执行 `CekRotateTool`，自动生成新 CEK 并重加密所有密文配置
2. 将 `config.center.cek.current-version` 更新为新版本号
3. 滚动重启服务（过渡期内新旧版本 CEK 均可解密，不影响在线服务）
4. 24 小时后确认所有实例已使用新版本，可删除旧版本 CEK：`redis-cli DEL my-service:cek:1`

---

## 11. 多环境隔离

### 11.1 单机模式（推荐中小规模）

通过 Redis DB 编号隔离不同环境，默认映射：

| 环境 | Redis DB |
|------|---------|
| prod | 0 |
| staging | 1 |
| test | 2 |

```yaml
config:
  center:
    env: staging              # 当前环境标识，与 env-db-mapping 中的 key 对应
    env-db-mapping:           # 各环境到 Redis DB 编号的映射，可按需自定义
      prod: 0                 # 生产环境使用 DB 0
      staging: 1              # 预发环境使用 DB 1
      test: 2                 # 测试环境使用 DB 2
      dev: 3                  # 开发环境使用 DB 3（自定义扩展）
```

### 11.2 Cluster 模式

Redis Cluster 不支持多 DB，通过 Key 前缀隔离：

```yaml
config:
  center:
    cluster-mode: true    # 开启 Cluster 模式，Redis Key 格式切换为 {env}:{namespace}:{key}
    env: prod             # 当前环境标识，作为 Redis Key 的第一段前缀
    # Key 示例：prod:my-service:db.password
    # 注意：Cluster 模式下 env-db-mapping 不生效，强制使用 DB 0
```

### 11.3 禁用配置中心

在特定环境（如本地开发）可完全禁用配置中心，回退到 `application.yml` 本地配置：

```yaml
config:
  center:
    enabled: false    # 完全禁用配置中心，所有注解失效，回退到本地 application.yml
```

---

## 12. 常见问题

**Q：服务启动报错 `config.center.namespace 未配置`**

A：确保 `application.yml` 中配置了 `spring.application.name` 或显式设置 `config.center.namespace`。namespace 为空会导致所有 Redis Key 格式错误，配置全部读不到。

---

**Q：`@ConfigValue` 字段值始终为 null**

A：检查以下几点：
1. 字段是否声明为 `volatile`
2. Redis Key 是否正确（格式：`{namespace}:{key}`，可用 `redis-cli KEYS "my-service:*"` 确认）
3. 健康检查端点确认 Redis 连接正常
4. 启动日志中是否有 `配置中心启动完成` 字样

---

**Q：加密配置解密失败，报 `所有版本 CEK 均无法解密`**

A：可能原因：
1. 根密钥文件路径未正确配置（检查 `config.root.key.path` 系统属性）
2. 根密钥文件被替换或损坏（与加密时使用的根密钥不一致）
3. `cek.current-version` 与 Redis 中实际存储的 CEK 版本不匹配

---

**Q：Redis 不可用时服务是否会崩溃**

A：不会。Redis 不可用时配置中心自动降级到本地 YAML 缓存，服务继续使用上次成功同步的配置值运行。后台探活线程每 30 秒尝试重连，恢复后自动切回 Redis。

---

**Q：如何确认 Keyspace Notification 是否生效**

A：查看健康检查端点中的 `keyspaceNotificationEnabled` 字段，或查看启动日志中是否有 `Redis Keyspace Notification 监听已启动` 字样。若未生效，服务会退化为纯定时轮询模式（每 30 秒同步一次），功能不受影响，仅实时性降低。

---

**Q：`@EagerValue` 和 `@ConfigValue` 能同时标注同一个 key 吗**

A：可以，但通常没有必要。`@EagerValue` 负责在启动前将值注入 `Environment`（供 `@Value` 读取），`@ConfigValue` 负责将值注入 Bean 字段并支持动态刷新。如果连接类配置需要动态刷新（如动态切换数据源），可以同时使用，但需要业务代码自行处理连接池的重建逻辑。

---

**Q：如何自定义配置源（custom 源）**

A：实现 `ConfigPersistent` 接口并注册为 Spring Bean，设置 `order()` 返回值小于 100（内置 `LocalYamlPersistent` 的 order 为 100）：

```java
@Component
public class MyCustomPersistent implements ConfigPersistent {

    @Override
    public String load(String namespace, String key) {
        // 从自定义来源（如数据库、Consul 等）读取配置
        return myConfigStore.get(namespace + ":" + key);
    }

    @Override
    public void save(String namespace, String key, String value) {
        // 可选实现
    }

    @Override
    public void delete(String namespace, String key) {
        // 可选实现
    }

    @Override
    public int order() {
        return 50; // 小于 100，优先于本地 YAML 缓存
    }
}
```

---

*如有问题，请查看应用日志中 `config.center` 相关输出，或检查审计日志（Logger 名称：`config.center.audit`）。*
