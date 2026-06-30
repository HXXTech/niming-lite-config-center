# 轻量级配置中心 · 技术设计文档

**项目名称**：niming-lite-config-center  
**版本**：1.0.0  
**根包名**：`study.niming.lite.config.center`

---

## 一、整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│                        宿主 Spring Boot 应用                      │
│                                                                   │
│  ┌──────────────────────────────┐  ┌──────────────────────┐   │
│  │ @ConfigValue                 │  │    @EagerValue       │   │
│  │ @OnConfigChanged             │  │ (EnvironmentPostProc)│   │
│  │ (encrypted=false/true)       │  │                      │   │
│  └──────────────┬───────────────┘  └──────────┬───────────┘   │
│                 │                              │               │
│  ┌──────────────▼──────────────────────────────▼───────────┐  │
│  │                  ConfigCenterAutoConfiguration               │  │
│  │  BeanConfigIndex → ConfigInjector → ConfigRefresher         │  │
│  │  ConfigChecker   → ConfigContext  → SecureConfigLoader      │  │
│  └──────────────────────────┬──────────────────────────────────┘  │
│                             │                                      │
└─────────────────────────────┼──────────────────────────────────────┘
                              │
          ┌───────────────────┼───────────────────┐
          │                   │                   │
   ┌──────▼──────┐   ┌────────▼────────┐  ┌──────▼──────┐
   │    Redis    │   │  本地 YAML 缓存  │  │ 自定义扩展源 │
   │  (主配置源) │   │(~/.niming-lite-  │  │(ConfigPersist│
   │ ConfigMeta  │   │config-center/    │  │  order<100)  │
   │  JSON 格式  │   │cache/)           │  │              │
   └─────────────┘   └─────────────────┘  └─────────────┘

┌─────────────────────────────────────────────────────────────────┐
│              niming-lite-config-center-manager                   │
│                                                                   │
│  ManagerApplication（独立 Spring Boot 进程，默认端口 8081）        │
│                                                                   │
│  ┌──────────────────┐   ┌──────────────────────────────────┐    │
│  │  ConfigController │   │  静态资源 index.html（管理 UI）   │    │
│  │  REST API         │   │  namespace/env 切换              │    │
│  │  GET + POST only  │   │  配置增删改查 + 密文查看明文      │    │
│  └────────┬─────────┘   └──────────────────────────────────┘    │
│           │                                                       │
│  ┌────────▼─────────┐   ┌──────────────────┐                    │
│  │  ManagerProperties│   │  CekManager      │                    │
│  │  (namespace/env   │   │  AesSecureTool   │                    │
│  │   动态可修改)     │   │  (security 模块) │                    │
│  └───────────────────┘   └──────────────────┘                    │
└─────────────────────────────────────────────────────────────────┘
```

### 模块划分

| 模块 | artifactId | 职责 |
|------|-----------|------|
| 公共模块 | `niming-lite-config-center-common` | 共享数据模型 `ConfigMeta`、`DataType` 枚举，仅依赖 jackson-databind，无 Spring 依赖，可独立使用 |
| 安全模块 | `niming-lite-config-center-security` | AES-256 加解密、CEK 管理等核心安全能力，无 Spring 依赖，可独立使用 |
| 安全工具模块 | `niming-lite-config-center-security-tool` | 可独立执行的命令行安全工具，依赖 security 模块，不由 core 传递引入 |
| 核心模块 | `niming-lite-config-center-core` | Spring Boot Starter，配置注入、动态刷新、降级缓存 |
| 管理后台 | `niming-lite-config-center-manager` | 独立 Spring Boot Web 应用，配置管理 UI 与 REST API，并显式依赖 security-tool |

### 核心类职责

| 模块 | 类 | 职责 |
|------|-----|------|
| 公共模块 | `ConfigMeta` | Redis Value 的结构化数据模型，含 value/type/desc/encrypted/version/updatedAt/updatedBy |
| 公共模块 | `DataType` | 数据类型枚举（STRING/INTEGER/LONG/BOOLEAN/DOUBLE/FLOAT/JSON），含 JSON 严格校验逻辑 |
| 自动装配 | `ConfigCenterAutoConfiguration` | Bean 注册、启动初始化、生命周期管理 |
| 优先加载 | `ConfigCenterEnvironmentPostProcessor` | `@EagerValue` 在 Bean 初始化前注入 Environment |
| 配置上下文 | `ConfigContextImpl` | 多源加载、内存缓存、Redis 熔断与探活，从 ConfigMeta 中提取 value 字段 |
| Bean 索引 | `BeanConfigIndex` | 启动时预建 configKey→字段/回调 映射表，支持实例字段和 static 字段 |
| 配置索引接口 | `ConfigIndex` | 统一字段索引接口，由 `BeanConfigIndex`（实例字段）和 `StaticConfigIndex`（static 字段）实现 |
| Static 索引 | `StaticConfigIndex` | 专门管理 `@ConfigValue` 标注的 static 字段绑定，static 字段永生无需清理 |
| 配置注入 | `ConfigInjector` | 字段反射注入、类型转换，统一处理 `@ConfigValue`（含 `encrypted=true`），支持实例和 static 字段 |
| 配置刷新 | `ConfigRefresher` | 索引驱动热更新、异步重试 |
| 启动校验 | `ConfigChecker` | 必填配置存在性与类型校验 |
| 本地缓存 | `LocalYamlPersistent` | YAML 降级缓存，原子写文件 |
| 安全模块 | `CekManager` + `AesSecureTool` | 两级密钥管理、AES-256 加解密 |
| 健康检查 | `ConfigCenterHealthIndicator` | Actuator 健康端点 |
| 审计日志 | `AuditLogger` | 配置变更审计，加密配置脱敏 |
| 管理后台 | `ConfigController` | 管理 REST API，GET/POST 方法，读写 ConfigMeta |
| 管理配置 | `ManagerProperties` | 管理后台属性，namespace/env 支持运行时修改 |
| 跨 DB 适配 | `MultiDbCekStoreAdapter` | 按指定 DB 读写 CEK，解决跨 DB namespace 解密问题 |
| 应用注册 | `AppRegistryService` | 向 Redis 写入注册记录，心跳更新，ShutdownHook 标记离线 |
| DB→env 反查 | `ManagerProperties.resolveEnvByDb(int db)` | 单机模式下按 DB 编号反查 env，供管理端定位 root.key 文件 |
| env-db 发布 | `EnvDbMappingPublisher` | 管理端启动后将 envDbMapping 写入 DB0（Key: `config-center:env-db-mapping`），供 `scan-dbs` 扫描时自动合并 DB 范围；客户端 Starter 不读取此 Key，而是直接从准入记录（`config-center:app:{namespace}`）中按 namespace+env 精确查找 `assignedDb` |

---

## 二、启动流程

```
Spring 启动
    │
    ├─ prepareEnvironment()
    │       └─ ConfigCenterEnvironmentPostProcessor.postProcessEnvironment()
    │               ├─ 扫描 classpath 中所有 @EagerValue 字段
    │               ├─ 连接 Redis（超时 eagerTimeoutMs，默认 5s）
    │               ├─ 拉取配置值（Redis → 本地缓存 → 默认值）
    │               ├─ 加密配置自动解密
    │               └─ 注册到 Spring Environment（PropertySource 优先级：高于 application.yml）
    │
    ├─ refreshContext()
    │       └─ 所有 Bean 初始化（@EagerValue 的配置此时已在 Environment 中）
    │
    └─ ContextRefreshedEvent
            └─ ConfigCenterAutoConfiguration.onApplicationEvent()
                    ├─ validateNamespace()（namespace 为空则快速失败）
                    ├─ BeanConfigIndex.build()（扫描全量 Bean，建立索引）
                    ├─ ConfigInjector.inject()（全量注入所有 Bean 字段）
                    ├─ AbstractConfigDrivenHolder.rebuild()（Holder 首次构建）
                    ├─ ConfigChecker.check()（必填配置校验）
                    └─ SyncTask 定时调度启动（scheduleWithFixedDelay）
```

---

## 三、配置加载链

### 3.1 加载顺序

默认加载顺序由 `niming.lite.config.center.load-order` 控制（默认 `redis,local,custom`），按顺序取到有效值即停止：

```
请求 get(key)
    │
    ├─ 1. 内存读缓存（ConcurrentHashMap）
    │       命中 → 直接返回
    │       未命中 → 继续
    │
    ├─ 2. Redis（redisAvailable=true 时）
    │       成功 → 解析 ConfigMeta，提取 value 字段
    │             → 回填内存缓存 + 同步到本地 YAML → 返回
    │       失败 → 标记 Redis 不可用 → 继续
    │
    ├─ 3. 本地 YAML 缓存（LocalYamlPersistent，order=100）
    │       命中 → 回填内存缓存 → 返回
    │       未命中 → 继续
    │
    └─ 4. 自定义扩展源（ConfigPersistent，order<100）
            命中 → 回填内存缓存 → 返回
            未命中 → 返回 null
```

### 3.2 Redis Key 格式

| 模式 | Key 格式 | 示例 |
|------|---------|------|
| 单机/主从/哨兵模式 | `{namespace}:{key}` | `my-app:pay.timeout` |
| CEK 存储 | `{namespace}:cek:{version}` | `my-app:cek:1` |

### 3.3 多环境隔离

**准入记录匹配**：业务系统只需配置 `namespace`（默认取 `spring.application.name`）和 `env`，无需配置 `redis-db`。Starter 启动时先连 DB0，从 `config-center:app:{namespace}` 准入记录中按 namespace+env 精确匹配 `assignedDb`，找不到则直接快速失败，防止连错 DB（详见 9.10 节）。

```yaml
# 业务系统最小配置，无需 redis-db
niming:
  lite:
    config:
      center:
        env: prod   # Starter 据此从 DB0 准入记录中查找 assignedDb
```

**Key 无 env 段**：Redis key 格式为 `{namespace}:{key}`，不含 env 信息。管理端在展示或解密某个 DB 下的配置时，需要通过 `env-db-mapping` 反查（DB → env），才能正确拼接 `{namespace}-{env}-root.key` 文件名。这一反查逻辑由 `ManagerProperties.resolveEnvByDb(int db)` 实现（见 9.9 节）。

**连接模式**：通过 `redis-mode` 配置项选择连接模式，支持 `standalone`（单机/主从，默认）和 `sentinel`（哨兵）两种模式，不支持 Cluster 模式。哨兵模式下需额外配置 `sentinel-master` 和 `sentinel-nodes`（详见 9.11 节）。

---

## 四、动态刷新机制

### 4.1 BeanConfigIndex（索引驱动）

启动时一次性扫描所有 Bean，建立两张映射表：

```
fieldIndex:   configKey → List<FieldBinding>   // 实例字段绑定
staticFieldIndex: configKey → List<FieldBinding>  // static 字段绑定（由 StaticConfigIndex 管理）
callbackIndex: configKey → List<MethodBinding>  // 回调方法绑定
```

`FieldBinding` 包含：Bean 实例（static 字段为 null）、Field 对象（已预设 `setAccessible(true)`）、configKey、是否加密（取自 `@ConfigValue.encrypted()`）、是否为 static 字段。

**实例字段 vs static 字段处理**：
- **实例字段**：通过 `WeakReference` 持有 Bean 实例，防止 prototype Bean 内存泄漏；定期清理已 GC 回收的 Bean 对应的绑定
- **static 字段**：由 `StaticConfigIndex` 单独管理，不持有 Bean 引用，static 字段永生无需清理

**扫描边界说明**：static 字段虽然不依赖 Bean 实例承载值，但其绑定关系仍然由 `BeanConfigIndex.build()` 在扫描 Spring 容器中的 Bean 时建立。因此，声明 `@ConfigValue static` 字段的类必须本身就是 Spring Bean（如 `@Component`、`@Configuration` 或由 `@Bean` 暴露）；若只是普通工具类或常量类且未进入 Spring 容器，则不会进入索引，后续 `StaticConfigIndex` 与 `ConfigRefresher` 也就无法完成注入与刷新。

`AbstractConfigDrivenHolder` 子类的 `rebuild` 方法会自动注册为其所有 configKey 的内置回调，无需手动添加 `@OnConfigChanged`。

### 4.2 Keyspace 通知触发刷新

```
Redis 配置变更
    │
    └─ RedisKeyListener（订阅 __keyevent@{db}__:set / del）
            │
            └─ ConfigRefresher.refreshByKey(configKey)
                    ├─ invalidateCache(configKey)（先失效内存缓存）
                    ├─ 查 fieldIndex → 提交字段刷新任务（异步，支持重试）
                    └─ 所有字段刷新完成后 → 触发 callbackIndex 中的回调
```

### 4.3 定时全量同步

```
SyncTask（每 syncIntervalSeconds 秒执行）
    │
    └─ ConfigRefresher.refreshAll()
            ├─ invalidateAllCache()（清空全量内存缓存）
            └─ 遍历 allFieldBindings → 逐一刷新（同步，失败提交异步重试）
```

### 4.4 刷新失败重试

最多重试 3 次，指数退避：

```
第 1 次失败 → 1s 后重试
第 2 次失败 → 2s 后重试
第 3 次失败 → 4s 后重试（达到上限，记录审计日志，保留旧值）
```

重试在独立的 `niming-lite-config-center-retry` 线程池（2 线程，守护线程）中异步执行，不阻塞 Keyspace 监听线程。

### 4.5 回调顺序保证

`@OnConfigChanged` 回调在所有字段刷新任务全部完成后才触发（通过 `CompletableFuture.allOf().thenRunAsync()`），确保回调执行时字段已是最新值。

---

## 五、加密安全设计

### 5.1 密钥层级

```
RootKey（32 字节，本地文件，路径通过 -Dconfig.root.key.path 指定）
    │
    └─ 加密 CEK（配置加密密钥，32 字节，存储在 Redis）
            │
            └─ 加密实际配置值（存储在 Redis ConfigMeta.value 字段）
```

### 5.2 密文格式

```
v1:{Base64(IV)}:{Base64(CipherText)}
```

- `v1`：版本前缀，用于后续算法升级时的兼容识别
- `Base64(IV)`：16 字节随机 IV 的 Base64 编码（每次加密随机生成，防止相同明文产生相同密文）
- `Base64(CipherText)`：AES-256-CBC/PKCS5Padding 加密后密文的 Base64 编码

### 5.3 CEK 管理

CEK 在 Redis 中的存储格式：Key = `{namespace}:cek:{version}`，Value = RootKey 加密后的 CEK 密文。CEK 存储在该 namespace 对应的业务 DB（`assignedDb`）中，与业务配置同库，客户端只读取自己 namespace 的 CEK，不同 namespace 的 CEK 相互隔离。

**内存缓存**：CEK 解密后缓存在 `ConcurrentHashMap<Integer, byte[]>` 中，避免每次解密都访问 Redis。

**根密钥短时缓存**：RootKey 从文件加载后缓存 5 分钟，平衡安全性与 I/O 性能，使用 `ReentrantLock` 双重检查防止并发重复加载。

**版本兼容**：`decryptWithFallback()` 优先使用当前版本 CEK，失败时依次尝试 `currentVersion-1`、`currentVersion-2`，保证 CEK 轮换过渡期内正常解密。

**跨 DB CEK 读取（MultiDbCekStoreAdapter）**：不同 namespace 的 CEK 存储在各自业务 DB 中（如 `mail-box:cek:1` 存储在 DB5，即 `mail-box` 应用的 `assignedDb`）。CEK Key 格式为 `{namespace}:cek:{version}`，客户端只读取自己 namespace 对应 DB 中的 CEK，不会跨 namespace 读取。`MultiDbCekStoreAdapter` 封装 `MultiDbRedisManager`，在读写 CEK 时自动切换到指定 DB，解决固定在 DB0 读取导致跨 DB namespace 解密失败的问题。`ConfigController.getCekManagerForNamespace(int db, String namespace, String env)` 按 `db:namespace:env` 三元组缓存 CekManager，避免重复构建；env 由 `resolveEnvByDb(db)` 反查得到，用于定位 `{namespace}-{env}-root.key` 文件（见 9.9 节）。

**客户端只读设计**：CEK 的生成与初始化（`initIfAbsent`）是管理端的职责，客户端 Starter 不执行任何 CEK 写操作。客户端的 `cekManager` Bean 仅负责读取和解密 CEK，不调用 `initIfAbsent()`。这一设计使客户端 Redis 账号可以仅授予读权限，不需要写权限。

### 5.4 密钥安全规范

- Redis 密码以 `char[]` 存储，建立连接后调用 `wipePassword()` 清零；`getRedisPasswordAsString()` 每次从 `char[]` 重新构造临时字符串，不缓存 `String` 对象
- RootKey 以 `byte[]` 存储，使用后在 `finally` 块中调用 `Arrays.fill(key, (byte)0)` 清零
- CEK 从缓存取出时返回副本，调用方清零不影响缓存
- 审计日志中加密配置的值显示为 `[REDACTED]`，不记录密文或明文
- `ConfigCenterProperties.toString()` 中密码显示为 `***`
- 配置列表接口使用 `SCAN` 游标迭代（`count=100`）替代 `KEYS *`，分散扫描开销，不阻塞 Redis 主线程

### 5.5 CEK 轮换流程

`CekRotateTool`、`ConfigEncryptTool`、`RootKeyGenTool` 等命令行入口统一放在独立模块 `niming-lite-config-center-security-tool` 中。`niming-lite-config-center-security` 仅保留加解密与密钥管理核心能力，避免业务系统在仅引入 Starter 时获得可独立执行的工具入口。

```
CekRotateTool 执行
    │
    ├─ Step 1：生成新 CEK（版本 N+1），用 RootKey 加密后存入 Redis
    │
    ├─ Step 2：SCAN 扫描 namespace 下所有 Key（分批，不阻塞 Redis）
    │           对每个密文配置：用旧 CEK(N) 解密 → 用新 CEK(N+1) 重加密 → 写回 Redis
    │
    └─ Step 3：提示将 niming.lite.config.center.cek.current-version 更新为 N+1
               旧版本 CEK(N) 在 24h 后可安全删除
```

---

## 六、ConfigMeta 结构化存储设计

### 6.1 设计动机

Redis Value 以结构化 JSON 格式存储，携带类型信息、说明、版本追踪等完整元数据，使管理后台能够展示类型、进行类型校验并追踪变更历史。

### 6.2 ConfigMeta 数据结构

```java
public class ConfigMeta {
    private String  value;      // 配置实际值（明文或密文）
    private String  type;       // DataType 枚举名称，默认 STRING
    private String  desc;       // 配置说明，可为空
    private boolean encrypted;  // 是否为加密配置
    private int     version;    // 版本号，每次保存自动递增
    private String  updatedAt;  // 最后更新时间（ISO-8601）
    private String  updatedBy;  // 最后更新人，可为空
}
```

Redis 中存储的 JSON 示例：

```json
{
  "value": "5000",
  "type": "INTEGER",
  "desc": "支付超时时间（毫秒）",
  "encrypted": false,
  "version": 3,
  "updatedAt": "2025-04-23T10:00:00Z",
  "updatedBy": "admin"
}
```

### 6.3 DataType 枚举与 JSON 校验

```java
public enum DataType {
    STRING, INTEGER, LONG, BOOLEAN, DOUBLE, FLOAT, JSON;

    public boolean isValidValue(String value) {
        if (this == JSON) {
            // 使用 Jackson ObjectMapper.readTree() 严格解析，
            // 拒绝含全角逗号等非标准字符的字符串
            try {
                MAPPER.readTree(value);
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        // 其他类型通过 parse 方法校验
        ...
    }
}
```

JSON 类型校验采用真正解析而非首尾括号检查，可拦截如 `[1000，2000]`（含全角逗号）等非法输入。

### 6.4 ConfigContextImpl 读取流程

```
loadFromRedis(key)
    │
    ├─ redisTemplate.opsForValue().get(redisKey)  → rawValue
    ├─ ConfigMeta meta = MAPPER.readValue(rawValue, ConfigMeta.class)
    └─ 返回 meta.getValue()   // 仅返回实际值，屏蔽元数据
```

---

## 七、EagerValue 优先加载

### 7.1 设计动机

数据库连接池、Redis 连接工厂、ES 客户端等 Bean 在 `refreshContext()` 阶段初始化，此时 `@ConfigValue` 注入尚未执行。若这些 Bean 的连接参数来自配置中心，必须在更早的阶段（`prepareEnvironment()`）将其注入到 Spring `Environment`。

### 7.2 实现机制

`ConfigCenterEnvironmentPostProcessor` 实现 `EnvironmentPostProcessor`，在 `prepareEnvironment()` 阶段执行：

1. 扫描应用主类所在包（含子包）的所有 `.class` 文件，收集 `@EagerValue` 字段的 key 元数据。支持 `nested:` 协议前缀（如 `nested:com.example.Outer`），用于扫描内嵌类中的 `@EagerValue` 字段
2. 支持通过 `niming.lite.config.center.eager-keys` 配置项补充额外的 key（格式：`key1,key2:encrypted`）
3. 建立临时 Redis 连接（超时 `eagerTimeoutMs`，默认 5s），拉取配置值
4. Redis 不可用时降级到本地 YAML 缓存
5. 加密配置自动解密（需要 Redis 可用以获取 CEK）
6. 将所有配置值注册为名为 `configCenterEagerProperties` 的 `MapPropertySource`，优先级高于 `application.yml`，低于系统环境变量

**复合对象支持**：`@EagerValue` 字段类型为非 `String` 时（如 POJO、`List<T>`、`Map<K,V>`），`EagerValueBeanPostProcessor` 在 Bean 初始化后通过 Jackson `ObjectMapper.convertValue()` 将 Environment 中的字符串值反序列化为目标类型并直接写入字段，无需业务代码手动转换。

### 7.3 失败策略

必填配置（无默认值）在 Redis 和本地缓存中均不存在时，抛出 `IllegalStateException` 快速失败，列出所有缺失的 key，避免带着错误配置启动。

---

## 八、本地 YAML 缓存

### 8.1 文件结构

```
~/.niming-lite-config-center/cache/
    ├── config-plain.yml    # 明文配置缓存
    └── config-secure.yml   # 密文配置缓存（存储密文，不解密）
```

YAML 结构：

```yaml
{namespace}:
  {key1}: {value1}
  {key2}: {value2}
```

### 8.2 并发安全

使用 `ReentrantReadWriteLock` 保护文件读写，允许多读单写。

### 8.3 写文件原子性

采用"写临时文件（`.tmp`）+ `ATOMIC_MOVE` rename"策略，进程崩溃时不会产生损坏的缓存文件：

```
写入 config-plain.yml.tmp
    └─ Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)
```

---

## 九、管理后台设计（manager 模块）

### 9.1 架构概述

manager 是一个独立的 Spring Boot Web 应用，与 core 模块完全解耦，通过直接操作 Redis 管理配置，复用 security 模块的加解密能力和 common 模块的数据模型。

```
ManagerApplication（端口 8081）
    │
    ├─ ConfigController（REST API）
    │       ├─ 上下文管理：GET/POST /api/context
    │       ├─ 配置列表：GET /api/configs?db=&namespace=&env=（精准 SCAN）
    │       ├─ 配置 CRUD：GET /api/configs/{db}/{key:.+}, POST /api/configs/save
    │       ├─ 删除/解密：POST /api/configs/{key:.+}/delete, POST /api/configs/decrypt
    │       ├─ 批量复制：POST /api/configs/copy
    │       ├─ 加密工具：POST /api/encrypt
    │       ├─ CEK 管理：GET /api/cek/version, POST /api/cek/init
        ├─ 导航树：GET /api/nav（跨 DB 聚合，含在线状态；scan-dbs 自动合并 envDbMapping 中的 DB 范围）
    │       ├─ 注册列表：GET /api/registry（含实例在线状态）
    │       └─ 健康检查：GET /api/health
    │
    ├─ ManagerProperties（@ConfigurationProperties prefix="niming.lite.config.center"）
    │       ├─ namespace（运行时可修改）
    │       ├─ env（运行时可修改）
    │       ├─ redisHost / redisPort / redisPassword
    │       ├─ redisMode（standalone/sentinel，默认 standalone）
    │       ├─ sentinelMaster / sentinelNodes（哨兵模式专用）
    │       ├─ namespaceRootKeyDir（密钥目录，按 {namespace}-{env}-root.key 命名规则存放）
    │       ├─ envDbMapping（Map<String,List<Integer>>，env→DB 列表映射，默认 prod→[1,2]/staging→[3]/test→[4,5]/dev→[6]）
    │       └─ resolveEnvByDb(int db)（遍历 envDbMapping 反查 env，找不到返回全局 env 兜底）
    │
    ├─ EnvDbMappingPublisher（ApplicationReadyEvent 监听器）
    │       └─ 管理端启动完成后，将 envDbMapping 写入 DB0（Key: config-center:env-db-mapping）
    │           此 Key 供 /api/nav 的 scan-dbs 逻辑自动合并 DB 扫描范围使用；
    │           客户端 Starter 不读取此 Key，而是直接从准入记录（config-center:app:{namespace}）
    │           中按 `namespace + env` 精确查找 `assignedDb`（见 9.10 节）
    │
    ├─ MultiDbRedisManager（跨 DB 操作）
    │       ├─ 按 DB 缓存 StringRedisTemplate
    │       ├─ scanEachDb（跨所有 DB 扫描）
    │       └─ getFromDb / setToDb（指定 DB 读写）
    │
    ├─ MultiDbCekStoreAdapter（跨 DB CEK 读写）
    │       └─ 封装 MultiDbRedisManager，按指定 DB 读写 CEK
    │
    └─ 静态资源 index.html（单页管理 UI）
```

### 9.2 Namespace / Env 动态切换

`ManagerProperties` 的 `namespace` 和 `env` 字段提供 setter，`ConfigController` 在收到 `POST /api/context` 请求时直接修改实例字段，无需重启服务立即生效。后续所有 Redis 操作均通过 `ManagerProperties.buildRedisKey(key)` 构建 Key，自动使用最新的 `namespace` 和 `env`。

```java
// 切换后 buildRedisKey 立即使用新值
public String buildRedisKey(String key) {
    return namespace + ":" + key;
}
```

### 9.3 配置写入流程（save 接口）

`POST /api/configs/save` 接口流程（配置键通过请求体传递，避免含点号的 key 被 Spring MVC 路由截断；请求体中的 `key` 可为 `shortKey` 或完整 Redis key）：

```
接收 {key, value, type, desc, encrypted}
    │
    ├─ 校验配置键不为空
    │
    ├─ resolveFullConfigKey()：
    │       - 若 `key` 为 `shortKey`，则补全为 `namespace:shortKey`
    │       - 若 `key` 已是完整 Redis key，则直接透传
    │
    ├─ 若 encrypted=true：AesSecureTool.encrypt(value, cek) → cipherText
    │   否则：直接使用 value
    │
    ├─ 从 Redis 读取旧 ConfigMeta（若存在），取旧 version
    │
    ├─ 构建新 ConfigMeta：
    │       value    = cipherText 或 plainValue
    │       type     = 请求中的 type（默认 STRING）
    │       desc     = 请求中的 desc
    │       encrypted = 请求中的 encrypted
    │       version  = oldVersion + 1
    │       updatedAt = 当前时间 ISO-8601
    │
    ├─ 若 type=JSON：DataType.JSON.isValidValue(value) 校验，失败返回 400
    │
    └─ redisTemplate.opsForValue().set(redisKey, MAPPER.writeValueAsString(meta))
```

### 9.4 密文查看明文

`POST /api/configs/decrypt` 接口流程：

```
接收 {db, key}
    │
    ├─ 从指定 DB 读取 ConfigMeta，取 meta.getValue()
    ├─ 校验 value 是否为密文（AesSecureTool.isCipherText()）
    ├─ 解析 namespace（从 key 前缀提取）
    ├─ getCekManagerForNamespace(db, namespace)（按 db:namespace 缓存）
    ├─ cekManager.decryptWithFallback(cipherText)（自动尝试当前版本及前两个旧版本 CEK）
    └─ 返回 {key, plainText, cekVersion}
```

明文仅在响应中返回，不写入 Redis，不记录到日志。

### 9.5 应用注册设计（AppRegistryService）

`AppRegistryService` 位于 core 模块，随 Starter 自动装配。

**注册记录格式**：

```
Redis key:   config-center:registry:{env}:{namespace}:{appName}:{instanceId}
Value: {
  "appName": "my-app",
  "instanceId": "abc123",
  "ip": "10.0.0.1",
  "env": "prod",
  "namespace": "my-app",
  "online": true,
  "lastHeartbeat": 1714000000000,
  "startTime": "2026-04-30T10:00:00Z"
}
```

**生命周期**：

```
服务启动
    │
    ├─ 写入注册记录（online=true，不设置 TTL）
    ├─ 启动心跳线程（每 30 秒更新 lastHeartbeat，不设置 TTL）
    ├─ 注册 JVM ShutdownHook
    │
服务正常下线（ShutdownHook 触发）
    │
    └─ 将 online 置为 false，记录保留不删除
    │
服务异常宕机
    │
    └─ 记录永久保留，管理后台根据心跳超时判断离线
```

**在线判断规则**（管理后台 `/api/nav` 与 `/api/registry` 统一使用）：

```
online == true  且  (now - lastHeartbeat) ≤ 90_000ms
    → 实例在线
否则
    → 实例离线（记录保留）
```

`/api/nav` 中，一个 namespace 下只要有一个实例在线，整个 entry 就标记为在线。

**只读账号降级行为**：若客户端 Redis 账号无写权限（ACL NOPERM 或 READONLY 错误），`AppRegistryService` 会识别该错误并自动降级：连续 3 次心跳失败后停止心跳线程（幂等停止，不抛出异常），配置读取功能不受影响。可通过 `niming.lite.config.center.registry.enabled=false` 显式关闭注册功能，彻底避免写操作。

### 9.6 配置批量复制流程（copy 接口）

`POST /api/configs/copy` 接口接收以下请求体：

```json
{
  "keys": ["pay.timeout", "pay.secret.key"],
  "sourceDb": 0,
  "targetDb": 1,
  "targetNamespace": "my-app-staging",
  "targetEnv": "staging",
  "conflict": "skip"   // 或 "overwrite"
}
```

执行流程：

```
接收请求
    │
    ├─ 逐条遍历 keys
    │       │
    │       ├─ 从 sourceDb 读取源 ConfigMeta（源 Redis key = sourceNamespace:key）
    │       │       失败 → 记入 failed 列表，继续下一条
    │       │
    │       ├─ 构建目标 Redis key：targetNamespace:key（替换前缀）
    │       │
    │       ├─ 检查目标 Redis key 是否已存在（从 targetDb 读取）
    │       │       已存在 + conflict="skip"  → 记入 skipped 列表
    │       │       已存在 + conflict="overwrite" → 取旧 version，新 ConfigMeta.version = oldVersion + 1
    │       │       不存在 → version = 1
    │       │
    │       └─ 将新 ConfigMeta 写入 targetDb，记入 copied 列表
    │
    └─ 返回 { "copied": [...], "skipped": [...], "failed": [...] }
```

返回示例：

```json
{
  "success": true,
  "data": {
    "copied": ["pay.timeout"],
    "skipped": [],
    "failed": []
  }
}
```

跨 DB 复制通过 `MultiDbRedisManager.getFromDb(sourceDb, key)` 和 `MultiDbRedisManager.setToDb(targetDb, key, value)` 实现，无需额外配置。

### 9.7 HTTP 方法约束

管理后台所有接口仅使用 GET 和 POST，不使用 PUT、DELETE、PATCH 等方法，以兼容更多网络代理和防火墙策略。save/encrypt 接口的配置键通过请求体传递，避免含点号的 key（如 `alipay.mp.secret`）被 Spring MVC 识别为文件扩展名而截断。

| 语义 | 接口路径 | 方法 |
|------|---------|------|
| 查询列表 | `/api/configs` | GET |
| 查询单个 | `/api/configs/{key:.+}` | GET |
| 查询上下文 | `/api/context`, `/api/health` 等 | GET |
| 新增/更新 | `/api/configs/save`（key 在请求体） | POST |
| 删除 | `/api/configs/{key:.+}/delete` | POST |
| 加密保存 | `/api/configs/encrypt`（key 在请求体） | POST |
| 解密查看 | `/api/configs/{key:.+}/decrypt` | POST |
| 密文原文 | `/api/configs/{key:.+}/ciphertext` | GET |
| 批量复制 | `/api/configs/copy`（keys/sourceDb/targetDb/targetNamespace/targetEnv/conflict 在请求体） | POST |

### 9.8 管理后台启动脚本（start.sh）

为固化启动参数，manager 模块提供 `start.sh` 脚本，关键参数包括：

```bash
java \
  -jar niming-lite-config-center-manager-*.jar \
  --server.port=8081 \
  --niming.lite.config.center.redis-host=127.0.0.1 \
  --niming.lite.config.center.redis-port=6379 \
  --niming.lite.config.center.redis-username=${CONFIG_CENTER_REDIS_USERNAME} \
  --niming.lite.config.center.namespace=default \
  --niming.lite.config.center.env=prod \
  --niming.lite.config.center.namespace-root-key-dir=/secure/keys
```

> `redis-username` 为可选参数，仅在 Redis 服务端启用了 ACL 多用户认证时需要配置。

管理端使用 `namespace-root-key-dir` 指定密钥目录，目录下按 `{namespace}-{env}-root.key` 命名规则存放各应用的密钥文件，env 由 `resolveEnvByDb` 从 `env-db-mapping` 反查得到。

### 9.9 单机模式 DB→env 反查机制（resolveEnvByDb）

**问题背景**：单机模式下 Redis key 格式为 `{namespace}:{shortKey}`，不含 `env` 信息。管理端在解密某个 DB 下的配置时，需要知道该 DB 对应的 `env`，才能正确拼接 `{namespace}-{env}-root.key` 文件名。与此同时，管理端新增/编辑配置的交互已改为只输入业务 key（本文统一称为 `shortKey`），让 `namespace` 对运维用户保持透明，因此后端还需要在写接口中兼容 `shortKey` 与完整 Redis key 两种传法。

**根本原因**：以 DB5 中的 `mail-box` 应用为例，其准入记录中 `env=test`，对应 DB5。若管理端直接使用全局 `env`（如 `prod`），会尝试加载 `mail-box-prod-root.key`，而实际文件为 `mail-box-test-root.key`，导致解密失败。类似地，若写接口直接把 `shortKey` 当作 Redis key 落库，就会丢失 `namespace` 前缀，造成读写不一致。

**解决方案**：在 `ManagerProperties` 中新增 `resolveEnvByDb(int db)` 方法，遍历 `envDbMapping`（`Map<String, List<Integer>>`）反查 `env`；同时由 `ConfigController.resolveFullConfigKey(Map body)` 统一兼容配置键解析：当前端传入 `shortKey` 时，后端自动补全为完整 Redis key；当前端直接传入完整 Redis key 时，仍兼容旧调用方式。

```java
public String resolveEnvByDb(int db) {
    return envDbMapping.entrySet().stream()
        .filter(e -> e.getValue().contains(db))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(this.env);  // 找不到时返回全局 env 兜底
}

private String resolveFullConfigKey(Map<String, Object> body) {
    String key = parseRequiredString(body, "key");
    if (key.contains(":")) {
        return key;
    }
    String namespace = parseRequiredString(body, "namespace");
    return namespace + ":" + key;
}
```

`resolveFullConfigKey()` 用于 `/api/configs/save` 与 `/api/configs/encrypt` 两个写接口：当前端传完整 Redis key 时直接兼容旧调用方式；当前端只传 `shortKey` 时，后端基于请求体中的 `namespace` 自动补全为完整 Redis key，从而保持 `namespace` 对界面用户透明。`ConfigController.getCekManagerForNamespace(int db, String namespace, String env)` 签名中的 `env` 参数仍由 `resolveEnvByDb` 或准入记录解析结果提供，按 `db:namespace:env` 三元组缓存 CekManager，确保不同 DB 下同名 `namespace` 的 CekManager 不会互相覆盖。

**配置要求**：管理端 `application.yml` 中的 `env-db-mapping` 必须覆盖所有实际使用的 DB，包括非默认 DB（如 `dev: 5`）。缺少映射时 `resolveEnvByDb` 返回全局 `env` 兜底，可能导致 `root.key` 文件定位错误。

```yaml
niming:
  lite:
    config:
      center:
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
```

> **注意**：`env-db-mapping` 仅供管理端内部使用（注册应用时分配 DB、解密时反查 env）。客户端 Starter 不读取此配置，而是直接从 DB0 的准入记录（`config-center:app:{namespace}`）中按 namespace+env 精确查找 `assignedDb`，无需在业务系统中配置 `env-db-mapping`。

### 9.10 客户端 DB 自动发现机制

**设计目标**：业务系统只需配置 `namespace`+`env`，无需配置 `redis-db`，DB 分配对业务开发者完全透明。

**核心流程**：

```
管理端注册应用
    │
    └─ AppAdminService.doRegisterApp(namespace, env, assignedDb, rootKeyFile)
            └─ 将 env 条目写入 DB0
               Key: config-center:app:{namespace}
               Value: [{"env":"prod","assignedDb":1,"status":"active",...}, ...]

业务系统启动
    │
    ├─ configCenterSystemRedisConnectionFactory（固定连接 DB0）
    │
    ├─ configCenterRedisConnectionFactory（依赖 systemFactory）
    │       │
    │       └─ resolveDbFromSystemRedis(systemFactory)
    │               ├─ 从 DB0 读取 config-center:app:{namespace}
    │               ├─ 解析 JSON 数组，按 namespace+env 精确匹配
    │               ├─ 校验 status 不为 disabled
    │               └─ 校验 assignedDb 不为 0（系统保留库）
    │
    └─ 用匹配到的 assignedDb 建立业务连接，后续所有操作在此 DB 上进行
```

**Bean 初始化顺序**：`configCenterSystemRedisConnectionFactory` 通过方法参数注入到 `configCenterRedisConnectionFactory`，Spring 自动保证系统连接工厂先于业务连接工厂初始化，无需额外的 `@DependsOn` 注解。

**失败策略**：以下情况均拒绝启动并给出明确错误信息：
- DB0 连接失败（Redis 不可达）
- DB0 中不存在 `config-center:app:{namespace}` Key（应用尚未注册）
- 准入记录中找不到当前 `env` 的条目（该 env 尚未注册）
- 匹配到的条目 `status` 为 `disabled`（准入已被禁用）
- `assignedDb` 为 0（系统保留库，业务应用不得使用）

**DB0 中的 Key 规范**：

| Key | 写入方 | 读取方 | 说明 |
|-----|--------|--------|------|
| `config-center:app:{namespace}` | 管理端（AppAdminService） | 客户端 Starter | 应用准入记录，JSON 数组格式 |
| `config-center:registry:*` | 客户端（AppRegistryService） | 管理端 | 应用注册/心跳记录 |

### 9.11 哨兵（Sentinel）连接模式

**适用场景**：生产环境使用 Redis 哨兵集群（Sentinel）时，通过哨兵自动发现主节点，实现主从切换对业务透明。

**配置方式**：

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
        redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}  # 主从节点密码
```

**连接工厂构建**：`redis-mode=sentinel` 时，`ConfigCenterAutoConfiguration` 使用 `RedisSentinelConfiguration` 替代 `RedisStandaloneConfiguration` 构建 Lettuce 连接工厂，`redis-host`/`redis-port` 在此模式下不生效。若配置了 `redis-username`，连接工厂会调用 `setUsername()` 传入用户名，Lettuce 在认证时自动使用 `AUTH username password`（Redis 6+ ACL 三参数认证）；未配置时使用 `AUTH password`（传统两参数认证）。单机模式（`RedisStandaloneConfiguration`）的认证逻辑与此相同。

**DB 隔离**：哨兵模式下 DB 隔离策略与单机模式完全一致，仍通过 DB0 准入记录自动发现 `assignedDb`，`env-db-mapping` 配置语义不变。

---

## 十、线程模型

| 线程名 | 数量 | 职责 |
|--------|------|------|
| `niming-lite-config-center-sync-*` | 1 | 定时全量同步（`ThreadPoolTaskScheduler`） |
| `niming-lite-config-center-retry` | 2 | 配置刷新异步重试 |
| `niming-lite-config-center-redis-probe` | 1（守护） | Redis 探活 |
| Lettuce I/O 线程 | Lettuce 管理 | Redis 连接 I/O |
| `RedisMessageListenerContainer` 线程 | Spring 管理 | Keyspace 通知监听 |

所有后台线程均为守护线程，不阻塞 JVM 退出。

---

## 十、类型转换

`ConfigInjector` 支持以下字段类型的自动转换：

| 目标类型 | 转换方式 |
|---------|----------|
| `String` | 直接赋值 |
| `Integer` / `int` | `Integer.parseInt()` |
| `Long` / `long` | `Long.parseLong()` |
| `Boolean` / `boolean` | `Boolean.parseBoolean()` |
| `Double` / `double` | `Double.parseDouble()` |
| `Float` / `float` | `Float.parseFloat()` |
| POJO / `List<T>` / `Map<K,V>` 等复合类型 | Jackson `objectMapper.readValue(value, fieldType)` |

类型转换失败时：有默认值则使用默认值并打印 WARN；无默认值则在启动校验阶段抛出异常。

---

## 十一、健康检查

端点：`GET /actuator/health`（需引入 `spring-boot-starter-actuator`）

响应示例：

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

Redis 不可用时 `status` 为 `DEGRADED`，并附加 `degradeReason` 字段。

管理后台健康检查端点：`GET /api/health`，响应示例：

```json
{
  "success": true,
  "data": {
    "status": "UP",
    "redis": "connected",
    "namespace": "my-app",
    "env": "prod",
    "cekVersion": 1
  }
}
```

---

## 十二、审计日志

使用独立 Logger `niming.lite.config.center.audit`，日志格式：

```
# 普通配置变更
[CONFIG-AUDIT] time=2024-01-01T10:00:00Z source=KEYSPACE_NOTIFY namespace=my-app key=pay.timeout result=SUCCESS before=5000 after=3000

# 加密配置变更（值脱敏）
[CONFIG-AUDIT] time=2024-01-01T10:00:00Z source=SCHEDULED_SYNC namespace=my-app key=pay.secret result=SUCCESS before=[REDACTED] after=[REDACTED]

# 变更失败
[CONFIG-AUDIT] time=2024-01-01T10:00:00Z source=KEYSPACE_NOTIFY namespace=my-app key=pay.timeout result=FAILED reason=重试 3 次后仍失败: ...
```

变更来源（`source`）枚举：`KEYSPACE_NOTIFY`（Keyspace 通知）、`SCHEDULED_SYNC`（定时同步）、`STARTUP`（启动加载）。

**变化检测与语义比较**：`ConfigInjector` 在字段刷新前先读取旧值并调用 `semanticEquals()` 判断是否真正变化。对于加密配置，旧值取密文字符串直接比较；对于复合对象字段，旧值先用 Jackson 序列化为 JSON 字符串，再通过 `JsonNode.equals` 与新值做语义比较，消除字段顺序差异导致的误判。值未变化时跳过字段写入和审计日志记录。

配置值超过 200 字符时自动截断，防止大型 JSON 配置撑爆日志文件。

---

## 十三、扩展点

### 13.1 自定义持久化源

实现 `ConfigPersistent` 接口并声明为 Spring Bean：

```java
@Component
public class MysqlConfigPersistent implements ConfigPersistent {
    public String load(String namespace, String key) { /* 从 MySQL 读取 */ }
    public void save(String namespace, String key, String value) { /* 写入 MySQL */ }
    public void delete(String namespace, String key) { /* 从 MySQL 删除 */ }
    public int order() { return 50; }  // 优先级高于本地 YAML（order=100）
}
```

### 13.2 配置驱动持有者

继承 `AbstractConfigDrivenHolder<T>`，实现 `buildInstance()` 方法：

```java
@Component
public class AlipayClientHolder extends AbstractConfigDrivenHolder<AlipayClient> {

    @ConfigValue("alipay.app-id")
    private volatile String appId;

    @ConfigValue(value = "alipay.private-key", encrypted = true)
    private volatile String privateKey;

    @Override
    protected AlipayClient buildInstance() {
        return new DefaultAlipayClient(appId, privateKey);
    }
}
```

配置中心在字段刷新完成后自动调用 `rebuild()`，无需手动监听变更。

---

## 十四、命令行工具

安全模块（`niming-lite-config-center-security`）提供以下命令行工具，便于在 CI/CD 流程或脚本中使用：

### 14.1 RootKeyGenTool（根密钥生成）

**类路径**：`study.niming.lite.config.center.security.tool.RootKeyGenTool`

生成符合安全要求的 32 字节随机根密钥文件，自动设置文件权限为 400（仅 POSIX 系统）。

```bash
java -cp niming-lite-config-center-security-*.jar \
  study.niming.lite.config.center.security.tool.RootKeyGenTool \
  --output /secure/root.key
```

**参数说明**：
| 参数 | 必填 | 说明 |
|------|------|------|
| `--output, -o` | 是 | 根密钥输出文件路径 |

### 14.2 ConfigEncryptTool（配置加密）

**类路径**：`study.niming.lite.config.center.security.tool.ConfigEncryptTool`

将明文加密为密文，明文通过环境变量传入，防止进程列表泄露。

```bash
# 明文通过环境变量传入
export CONFIG_PLAIN_VALUE="your-secret-value"

java -cp niming-lite-config-center-security-*.jar \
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

### 14.3 CekRotateTool（CEK 轮换）

**类路径**：`study.niming.lite.config.center.security.tool.CekRotateTool`

定期轮换 CEK，自动完成新 CEK 生成、历史密文重加密。

```bash
java -cp niming-lite-config-center-security-*.jar \
  study.niming.lite.config.center.security.tool.CekRotateTool \
  --root-key-path /secure/root.key \
  --redis-host 127.0.0.1 \
  --redis-port 6379 \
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

---

## 十五、依赖说明

| 依赖 | 版本 | 说明 |
|------|------|------|
| `spring-boot-autoconfigure` | 2.7.18 | 自动装配，provided |
| `spring-boot-starter-data-redis` | 2.7.18 | Redis 客户端（Lettuce） |
| `spring-boot-starter-web` | 2.7.18 | manager 模块 Web 支持 |
| `spring-boot-starter-actuator` | 2.7.18 | 健康检查，optional |
| `snakeyaml` | 随 Spring Boot | 本地 YAML 缓存解析 |
| `jackson-databind` | 随 Spring Boot | JSON 序列化；common 模块用于 ConfigMeta 解析与 JSON 类型校验 |
| `commons-lang3` | 3.12.0 | 工具类 |
| `slf4j-api` | 随 Spring Boot | 日志，provided |
