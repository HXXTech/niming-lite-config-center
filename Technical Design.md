# 轻量级配置中心 · 技术设计文档

**项目名称**：niming-lite-config-center  
**版本**：1.0.2  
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
| 安全模块 | `niming-lite-config-center-security` | AES-256 加解密、CEK 管理，无 Spring 依赖，可独立使用 |
| 核心模块 | `niming-lite-config-center-core` | Spring Boot Starter，配置注入、动态刷新、降级缓存 |
| 管理后台 | `niming-lite-config-center-manager` | 独立 Spring Boot Web 应用，配置管理 UI 与 REST API |

### 核心类职责

| 模块 | 类 | 职责 |
|------|-----|------|
| 公共模块 | `ConfigMeta` | Redis Value 的结构化数据模型，含 value/type/desc/encrypted/version/updatedAt/updatedBy |
| 公共模块 | `DataType` | 数据类型枚举（STRING/INTEGER/LONG/BOOLEAN/DOUBLE/FLOAT/JSON），含 JSON 严格校验逻辑 |
| 自动装配 | `ConfigCenterAutoConfiguration` | Bean 注册、启动初始化、生命周期管理 |
| 优先加载 | `ConfigCenterEnvironmentPostProcessor` | `@EagerValue` 在 Bean 初始化前注入 Environment |
| 配置上下文 | `ConfigContextImpl` | 多源加载、内存缓存、Redis 熔断与探活，从 ConfigMeta 中提取 value 字段 |
| Bean 索引 | `BeanConfigIndex` | 启动时预建 configKey→字段/回调 映射表 |
| 配置注入 | `ConfigInjector` | 字段反射注入、类型转换，统一处理 `@ConfigValue`（含 `encrypted=true`） |
| 配置刷新 | `ConfigRefresher` | 索引驱动热更新、异步重试 |
| 启动校验 | `ConfigChecker` | 必填配置存在性与类型校验 |
| 本地缓存 | `LocalYamlPersistent` | YAML 降级缓存，原子写文件 |
| 安全模块 | `CekManager` + `AesSecureTool` | 两级密钥管理、AES-256 加解密 |
| 健康检查 | `ConfigCenterHealthIndicator` | Actuator 健康端点 |
| 审计日志 | `AuditLogger` | 配置变更审计，加密配置脱敏 |
| 管理后台 | `ConfigController` | 管理 REST API，GET/POST 方法，读写 ConfigMeta |
| 管理配置 | `ManagerProperties` | 管理后台属性，namespace/env 支持运行时修改 |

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
| 单机模式（默认） | `{namespace}:{key}` | `my-app:pay.timeout` |
| Cluster 模式 | `{env}:{namespace}:{key}` | `prod:my-app:pay.timeout` |
| CEK 存储 | `{namespace}:cek:{version}` | `my-app:cek:1` |

### 3.3 多环境隔离

**单机模式**：通过 `env-db-mapping` 将不同环境映射到不同 Redis DB：

```yaml
niming:
  lite:
    config:
      center:
        env-db-mapping:
          prod: 0
          staging: 1
          test: 2
```

**Cluster 模式**：`cluster-mode=true` 时，Key 格式自动切换为 `env:namespace:key`，强制使用 DB 0。

---

## 四、动态刷新机制

### 4.1 BeanConfigIndex（索引驱动）

启动时一次性扫描所有 Bean，建立两张映射表：

```
fieldIndex:   configKey → List<FieldBinding>   // 字段绑定
callbackIndex: configKey → List<MethodBinding>  // 回调方法绑定
```

`FieldBinding` 包含：Bean 实例、Field 对象（已预设 `setAccessible(true)`）、configKey、是否加密（取自 `@ConfigValue.encrypted()`）。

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

CEK 在 Redis 中的存储格式：Key = `{namespace}:cek:{version}`，Value = RootKey 加密后的 CEK 密文。

**内存缓存**：CEK 解密后缓存在 `ConcurrentHashMap<Integer, byte[]>` 中，避免每次解密都访问 Redis。

**根密钥短时缓存**：RootKey 从文件加载后缓存 5 分钟，平衡安全性与 I/O 性能，使用 `ReentrantLock` 双重检查防止并发重复加载。

**版本兼容**：`decryptWithFallback()` 优先使用当前版本 CEK，失败时依次尝试 `currentVersion-1`、`currentVersion-2`，保证 CEK 轮换过渡期内正常解密。

### 5.4 密钥安全规范

- Redis 密码以 `char[]` 存储，建立连接后调用 `wipePassword()` 清零；`getRedisPasswordAsString()` 每次从 `char[]` 重新构造临时字符串，不缓存 `String` 对象
- RootKey 以 `byte[]` 存储，使用后在 `finally` 块中调用 `Arrays.fill(key, (byte)0)` 清零
- CEK 从缓存取出时返回副本，调用方清零不影响缓存
- 审计日志中加密配置的值显示为 `[REDACTED]`，不记录密文或明文
- `ConfigCenterProperties.toString()` 中密码显示为 `***`
- 配置列表接口使用 `SCAN` 游标迭代（`count=100`）替代 `KEYS *`，分散扫描开销，不阻塞 Redis 主线程

### 5.5 CEK 轮换流程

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

早期版本 Redis Value 存储裸字符串，缺乏类型信息、说明、版本追踪等元数据，导致：管理后台无法展示类型、无法做类型校验、无法追踪变更历史。1.4.0 版本将 Value 升级为结构化 JSON，携带完整元数据。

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
    │       ├─ 配置列表：GET /api/configs（SCAN 游标迭代）
    │       ├─ 配置 CRUD：GET /api/configs/{key:.+}, POST /api/configs/save|/api/configs/encrypt
    │       ├─ 删除/解密：POST /api/configs/{key:.+}/delete|decrypt
    │       ├─ 密文查看：GET /api/configs/{key:.+}/ciphertext
    │       ├─ 加密工具：POST /api/encrypt
    │       ├─ CEK 管理：GET /api/cek/version, POST /api/cek/init
    │       └─ 健康检查：GET /api/health
    │
    ├─ ManagerProperties（@ConfigurationProperties prefix="niming.lite.config.center"）
    │       ├─ namespace（运行时可修改）
    │       ├─ env（运行时可修改）
    │       ├─ redisHost / redisPort / redisPassword / redisDb
    │       └─ clusterMode
    │
    └─ 静态资源 index.html（单页管理 UI）
```

### 9.2 Namespace / Env 动态切换

`ManagerProperties` 的 `namespace` 和 `env` 字段提供 setter，`ConfigController` 在收到 `POST /api/context` 请求时直接修改实例字段，无需重启服务立即生效。后续所有 Redis 操作均通过 `ManagerProperties.buildRedisKey(key)` 构建 Key，自动使用最新的 namespace/env。

```java
// 切换后 buildRedisKey 立即使用新值
public String buildRedisKey(String key) {
    if (clusterMode) {
        return env + ":" + namespace + ":" + key;
    }
    return namespace + ":" + key;
}
```

### 9.3 配置写入流程（save 接口）

`POST /api/configs/save` 接口流程（key 通过请求体传递，避免含点号的 key 被 Spring MVC 路由截断）：

```
接收 {key, value, type, desc, encrypted}
    │
    ├─ 校验 key 不为空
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

`POST /api/configs/{key:.+}/decrypt` 接口流程：

```
接收 key
    │
    ├─ 从 Redis 读取 ConfigMeta，取 meta.getValue()
    ├─ 校验 value 是否为密文（AesSecureTool.isCipherText()）
    ├─ 获取当前 CEK（cekManager.getCurrentCek()）
    ├─ AesSecureTool.decrypt(cipherText, cek)
    ├─ 在 finally 块中清零 cek byte[]
    └─ 返回 {key, plainText, cekVersion}
```

明文仅在响应中返回，不写入 Redis，不记录到日志。

### 9.5 密文原文查看（ciphertext）

`GET /api/configs/{key:.+}/ciphertext` 接口：返回 Redis 中存储的密文原文（不解密），供前端展示密文使用。

### 9.6 HTTP 方法约束

管理后台所有接口仅使用 GET 和 POST，不使用 PUT、DELETE、PATCH 等方法，以兼容更多网络代理和防火墙策略。save/encrypt 接口的 key 通过请求体传递，避免含点号的 key（如 `alipay.mp.secret`）被 Spring MVC 识别为文件扩展名而截断。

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

### 9.7 管理后台启动脚本（start.sh）

为固化启动参数，manager 模块提供 `start.sh` 脚本，关键参数包括：

```bash
java \
  -Dconfig.root.key.path=${ROOT_KEY_PATH:-$HOME/.niming-lite-config-center/root.key} \
  -jar niming-lite-config-center-manager-*.jar \
  --server.port=8081 \
  --niming.lite.config.center.redis-host=127.0.0.1 \
  --niming.lite.config.center.redis-port=6379 \
  --niming.lite.config.center.redis-db=3 \
  --niming.lite.config.center.namespace=my-app
```

`-Dconfig.root.key.path` 必须在 `-jar` 之前作为 JVM 参数传入，否则 security 模块无法读取根密钥文件，加密/解密接口将返回 400。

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

## 十四、依赖说明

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
