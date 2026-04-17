# 轻量级配置中心 — 技术设计文档

> 版本：1.2.0 | 状态：已完成

---

## 目录

1. [整体架构](#1-整体架构)
2. [模块设计](#2-模块设计)
3. [核心流程](#3-核心流程)
4. [加密体系设计](#4-加密体系设计)
5. [数据模型](#5-数据模型)
6. [配置项设计](#6-配置项设计)
7. [关键设计决策](#7-关键设计决策)

---

## 1. 整体架构

### 1.1 分层架构

```
┌──────────────────────────────────────────────────────────────────┐
│                         业务服务（接入方）                         │
│   @ConfigValue  @EncryptedValue  @EagerValue  ConfigContext API   │
└────────────────────────────┬─────────────────────────────────────┘
                             │
┌────────────────────────────▼─────────────────────────────────────┐
│                      配置中心 Starter                             │
│                                                                  │
│  ┌─────────────────┐  ┌──────────────────┐  ┌────────────────┐  │
│  │   注解层         │  │   自动装配层      │  │   安全层       │  │
│  │ @ConfigValue    │  │ AutoConfiguration │  │ AesSecureTool  │  │
│  │ @EncryptedValue │  │ EnvironmentPost   │  │ CekManager     │  │
│  │ @EagerValue     │  │ Processor         │  │ RootKeyLoader  │  │
│  └────────┬────────┘  └────────┬─────────┘  └───────┬────────┘  │
│           │                   │                     │           │
│  ┌────────▼───────────────────▼─────────────────────▼────────┐  │
│  │                         核心层                             │  │
│  │  ConfigContextImpl  ConfigInjector  ConfigRefresher        │  │
│  │  ConfigChecker      LocalYamlPersistent  AuditLogger       │  │
│  └────────────────────────────┬───────────────────────────────┘  │
└───────────────────────────────┼──────────────────────────────────┘
                                │
              ┌─────────────────┼─────────────────┐
              ▼                 ▼                 ▼
           Redis           本地文件系统        Spring Environment
      (配置存储/CEK)     (~/.config-center)   (EagerValue 注入目标)
```

### 1.2 启动时序

```
JVM 启动
  │
  ├─ [阶段1] prepareEnvironment()
  │    └─ ConfigCenterEnvironmentPostProcessor.postProcessEnvironment()
  │         ├─ 读取 Redis 连接参数（从 Environment 手动解析）
  │         ├─ 扫描 classpath 中所有 @EagerValue 字段
  │         ├─ 建立临时 Redis 连接，同步拉取配置（超时 5s）
  │         │    └─ 失败 → 降级读本地 YAML 缓存
  │         ├─ 解密 encrypted=true 的字段值
  │         ├─ 注入 MapPropertySource("configCenterEagerProperties") 到 Environment
  │         └─ 缺失必填配置 → 抛出 IllegalStateException，启动失败
  │
  ├─ [阶段2] refreshContext()
  │    ├─ 数据库/ES/MQ Bean 初始化
  │    │    └─ @Value("${db.password}") ← 从 Environment 读取（已由阶段1注入）✓
  │    └─ ConfigCenterAutoConfiguration Bean 初始化
  │         ├─ 建立正式 Redis 连接（LettuceConnectionFactory）
  │         ├─ 初始化 CekManager、SecureConfigLoader
  │         ├─ 初始化 ConfigContextImpl（启动探活线程）
  │         ├─ 初始化 ConfigInjector、ConfigChecker、ConfigRefresher
  │         └─ 初始化 RedisKeyListener（订阅 Keyspace Notification）
  │
  └─ [阶段3] ContextRefreshedEvent
       └─ ConfigCenterAutoConfiguration.onApplicationEvent()
            ├─ validateNamespace()（namespace 为空则快速失败）
            ├─ 全量注入所有 Bean 的 @ConfigValue / @EncryptedValue 字段
            ├─ ConfigChecker.check()（必填配置校验、类型转换校验）
            └─ 启动定时同步 TaskScheduler（每 30s 全量同步）
```

---

## 2. 模块设计

### 2.1 注解层（annotation）

| 类 | 职责 |
|----|------|
| `@ConfigValue` | 标注普通配置字段，支持 `value`（Key）和 `defaultValue` |
| `@EncryptedValue` | 标注加密配置字段，组件自动解密后注入明文 |
| `@EagerValue` | 标注连接类配置字段，在 `prepareEnvironment()` 阶段优先加载；支持 `encrypted` 属性 |

### 2.2 自动装配层（autoconfigure）

**`ConfigCenterAutoConfiguration`**

实现 `ApplicationListener<ContextRefreshedEvent>`，在所有 Bean 初始化完成后执行全量注入和校验。使用 `AtomicBoolean` 防止父子容器场景下重复触发。负责声明所有核心 Bean（Redis 连接、CekManager、ConfigContext、ConfigInjector 等）。

**`ConfigCenterEnvironmentPostProcessor`**

实现 `EnvironmentPostProcessor`，在 `prepareEnvironment()` 阶段执行。通过 classpath 扫描（支持 file 目录和 JAR 包）找到所有 `@EagerValue` 字段，建立临时 Redis 连接拉取配置，注册到 Spring `Environment`。执行完毕后立即销毁临时连接。

**`ConfigCenterProperties`**

`@ConfigurationProperties(prefix = "config.center")` 绑定所有配置项。Redis 密码使用 `char[]` 存储，建立连接后调用 `wipePassword()` 清零。`toString()` 对密码字段脱敏输出。

### 2.3 核心层（core）

**`ConfigContextImpl`**

`ConfigContext` 接口的默认实现，核心职责：

- 按 `loadOrder`（默认 `redis,local,custom`）顺序从各配置源加载
- 维护内存读缓存（`ConcurrentHashMap`），Redis 成功读取后回填，降低 Redis 读压力
- Redis 熔断：异常时标记不可用，后台探活线程（守护线程，30s 间隔）定期 PING 恢复
- 提供 `invalidateCache(key)` / `invalidateAllCache()` / `refreshCache(key)` 供 ConfigRefresher 调用

**`ConfigInjector`**

统一处理 `@ConfigValue` 和 `@EncryptedValue` 的字段注入与刷新：

- `inject(bean)`：启动时全量注入
- `refreshField(...)`：动态刷新单个字段，加类级别写锁（以类名为 Key 的 `ConcurrentHashMap<String, ReentrantReadWriteLock>`）防止并发撕裂
- `convertType()`：String → 目标类型转换，POJO 类型通过 Jackson 反序列化
- 快速过滤：`hasConfigAnnotation()` 先判断类是否有目标注解，无则跳过，避免对 Spring 内部 Bean 做无效反射扫描

**`ConfigRefresher`**

负责配置变更时的热更新：

- `refreshByKey(key)`：Keyspace 通知触发，先失效该 key 的内存缓存，再异步刷新匹配字段
- `refreshAll()`：定时同步触发，先清空全量内存缓存，再全量刷新所有 Bean 字段
- 异步重试：独立线程池（2 线程，守护线程），指数退避（1s/2s/4s），最多 3 次

**`ConfigChecker`**

启动时全量校验：

- 必填配置缺失（无 `defaultValue` 且 Redis/缓存均无值）→ 收集后统一抛出，列出所有缺失 Key
- 类型转换失败且有默认值 → WARN 日志，使用默认值
- 类型转换失败且无默认值 → 加入缺失列表，启动失败

**`LocalYamlPersistent`**

本地 YAML 降级缓存，`ConfigPersistent` 接口实现（order=100）：

- 普通配置存 `config-plain.yml`，加密配置存 `config-secure.yml`（密文，不解密）
- 读写均通过 `ReentrantReadWriteLock` 保护（多读单写）
- 写入采用"写 `.tmp` 临时文件 + `ATOMIC_MOVE` rename"策略，保证原子性

**`AuditLogger`**

独立审计日志（Logger 名：`config.center.audit`）：

- `logPlain()`：记录普通配置变更，值超 200 字符自动截断
- `logSecure()`：记录加密配置变更，值显示为 `[REDACTED]`
- `logFailure()`：记录变更失败，不记录任何值

**`RedisKeyListener`**

实现 `MessageListener`，订阅 Redis Keyspace Notification：

- 监听当前 namespace 对应 DB 的 `__keyevent@{db}__:set` 和 `__keyevent@{db}__:del` 事件
- 过滤非当前 namespace 的 Key 和 CEK 相关 Key（`cek:` 前缀）
- 订阅失败时自动退化为纯定时轮询模式

**`SyncTask`**

定时全量同步任务，记录上次同步时间、结果、失败原因，供健康检查端点使用。

### 2.4 安全层（security）

**`AesSecureTool`**

AES-256-CBC 加解密工具：

- 每次加密生成随机 16 字节 IV，密文格式：`v1:{Base64(IV)}:{Base64(CipherText)}`
- 版本前缀 `v1` 用于后续算法升级时的兼容识别
- 中间变量（IV、密文字节、明文字节）在 `finally` 块中清零

**`CekManager`**

CEK 生命周期管理：

- `getCek(version)`：从内存缓存或 Redis 加载指定版本 CEK，返回副本（防止调用方清零影响缓存）
- `decryptWithFallback(cipherText)`：优先用当前版本解密，失败则依次尝试 `currentVersion-1`、`currentVersion-2`（过渡期兼容）
- `setCurrentVersion(newVersion)`：更新版本号，同时清除早于 `newVersion-2` 的旧版本缓存
- `loadRootKey()`：根密钥短时缓存（5 分钟），双重检查锁防止并发重复加载，缓存过期后清零旧值

**`RootKeyLoader`**

从本地文件加载根密钥，路径通过系统属性 `config.root.key.path` 或环境变量 `CONFIG_ROOT_KEY_PATH` 指定。

**`SecureConfigLoader`**

封装 `CekManager.decryptWithFallback()`，提供统一的解密入口供 `ConfigInjector` 和 `ConfigContextImpl` 调用。

### 2.5 运维工具层（tool）

| 工具类 | 职责 |
|--------|------|
| `RootKeyGenTool` | 生成 32 字节随机根密钥文件，设置权限 400 |
| `ConfigEncryptTool` | 连接 Redis 读取 CEK，对明文加密，输出密文 |
| `CekRotateTool` | 生成新版本 CEK，用 SCAN 扫描并重加密所有密文配置 |

### 2.6 健康检查层（actuator）

**`ConfigCenterHealthIndicator`**

实现 `HealthIndicator`，聚合以下信息：Redis 连接状态（来自 `ConfigContextImpl`）、是否降级、上次同步时间和结果（来自 `SyncTask`）、CEK 版本（来自 `CekManager`）、Keyspace Notification 状态（来自 `RedisKeyListener`）。Redis 不可用时返回 `DEGRADED` 状态而非 `DOWN`，区分"降级运行"与"完全不可用"。

---

## 3. 核心流程

### 3.1 配置读取流程

```
ConfigContextImpl.loadRaw(key)
  │
  ├─ 命中内存缓存？
  │    └─ YES → 直接返回（< 1ms）
  │
  └─ NO → 按 loadOrder 顺序穿透
       ├─ redis（redisAvailable=true）
       │    ├─ 成功 → 回填内存缓存 + 同步到本地 YAML → 返回
       │    └─ 异常 → markRedisUnavailable() → 继续下一源
       ├─ local（LocalYamlPersistent）
       │    ├─ 命中 → 返回
       │    └─ 未命中 → 继续
       └─ custom（order < 100 的自定义实现）
            ├─ 命中 → 返回
            └─ 未命中 → 返回 null
```

### 3.2 配置注入流程

```
ConfigInjector.inject(bean)
  │
  ├─ hasConfigAnnotation(bean.class)？
  │    └─ NO → 直接返回（快速过滤）
  │
  └─ YES → 遍历所有字段（含父类）
       ├─ @ConfigValue 字段
       │    ├─ configContext.get(key, defaultValue)
       │    ├─ convertType(value, fieldType)
       │    └─ field.setAccessible(true); field.set(bean, converted)
       └─ @EncryptedValue 字段
            ├─ configContext.getSecure(key, defaultValue)
            │    └─ loadRaw(key) → secureConfigLoader.decrypt(rawValue)
            ├─ convertType(decryptedValue, fieldType)
            └─ field.setAccessible(true); field.set(bean, converted)
```

### 3.3 动态刷新流程

```
Redis 配置变更（SET/DEL）
  │
  └─ RedisKeyListener.onMessage()
       ├─ 过滤非当前 namespace 的 Key
       ├─ 过滤 CEK 相关 Key（cek: 前缀）
       └─ configRefresher.refreshByKey(configKey)
            ├─ configContext.invalidateCache(configKey)（先失效缓存）
            └─ 遍历所有 Bean，提交异步刷新任务
                 └─ retryScheduler.submit(...)
                      ├─ configInjector.refreshField(bean, field, key, ...)
                      │    ├─ 加写锁（类级别）
                      │    ├─ 读取新值（穿透缓存到 Redis）
                      │    ├─ 解密（如为 @EncryptedValue）
                      │    ├─ 类型转换
                      │    ├─ 字段赋值
                      │    └─ 写审计日志
                      └─ 失败 → 指数退避重试（最多 3 次）
```

### 3.4 EagerValue 加载流程

```
ConfigCenterEnvironmentPostProcessor.postProcessEnvironment()
  │
  ├─ config.center.enabled=false？→ 跳过
  ├─ namespace 未配置？→ 跳过（后续 AutoConfiguration 会完整校验）
  │
  ├─ 扫描 classpath（与主类同包及子包）
  │    └─ 找到所有 @EagerValue 字段，收集 {key, defaultValue, encrypted}
  │
  ├─ 无 @EagerValue 字段？→ 跳过
  │
  ├─ 建立临时 Redis 连接（超时 eagerTimeoutMs，默认 5s）
  │    └─ 失败 → redisTemplate = null，降级到本地缓存
  │
  ├─ 加载本地 YAML 缓存（config-plain.yml / config-secure.yml）
  │
  ├─ 遍历每个 EagerKeyMeta：
  │    ├─ 1. 从 Redis 读取
  │    ├─ 2. Redis 无值 → 读本地 secure 缓存
  │    ├─ 3. 仍无值 → 读本地 plain 缓存
  │    ├─ 4. 仍无值 → 使用 defaultValue
  │    ├─ 5. 仍无值 → 加入 missingKeys 列表
  │    └─ encrypted=true → CekManager.decryptWithFallback(value)
  │
  ├─ 销毁临时 Redis 连接
  │
  ├─ missingKeys 非空？→ 抛出 IllegalStateException（列出所有缺失 Key），启动失败
  │
  └─ 注册 MapPropertySource("configCenterEagerProperties") 到 Environment
       └─ systemEnvironment 存在 → addAfter；否则 → addFirst
```

---

## 4. 加密体系设计

### 4.1 密钥层级

```
RootKey（32 字节随机数）
  │  存储：服务器本地文件（/secure/root.key），权限 400
  │  用途：加密/解密 CEK
  │  缓存：内存短时缓存 5 分钟，过期后重新从文件加载
  │
  └─ CEK v1（32 字节随机数）
  │    存储：Redis Key = {namespace}:cek:1，Value = RootKey 加密的 CEK 密文
  │    用途：加密/解密实际配置值
  │    缓存：内存永久缓存（直到版本切换时清除）
  │
  └─ CEK v2（轮换后）
       存储：Redis Key = {namespace}:cek:2
       过渡期：同时支持 v1、v2 解密（最多兼容 2 个旧版本）
```

### 4.2 密文格式

```
v1:{Base64(IV)}:{Base64(CipherText)}

示例：
v1:abc123...==:xyz789...==
│   │            └─ AES-256-CBC 加密后的密文（Base64）
│   └─ 16 字节随机 IV（Base64）
└─ 版本前缀，用于后续算法升级时的兼容识别
```

### 4.3 加密流程（ConfigEncryptTool）

```
1. 从环境变量读取明文
2. 连接 Redis，读取 {namespace}:cek:{version} 的密文
3. 加载 RootKey，解密得到 CEK 明文字节
4. 生成随机 16 字节 IV
5. AES-256-CBC 加密：cipherBytes = AES(plainText, CEK, IV)
6. 输出：v1:{Base64(IV)}:{Base64(cipherBytes)}
7. 清零 CEK、IV、cipherBytes 内存
```

### 4.4 解密流程（运行时）

```
1. 从 Redis 读取密文字符串
2. 解析格式：v1:{ivBase64}:{cipherBase64}
3. 从 CekManager 获取当前版本 CEK（内存缓存 → Redis）
4. AES-256-CBC 解密：plainBytes = AES_DECRYPT(cipherBytes, CEK, IV)
5. 返回 new String(plainBytes, UTF-8)
6. 清零 IV、cipherBytes、plainBytes 内存
7. 解密失败 → 尝试旧版本 CEK（最多回退 2 个版本）
```

### 4.5 CEK 轮换流程（CekRotateTool）

```
1. 生成新版本 CEK（newVersion = currentVersion + 1）
2. 用 RootKey 加密新 CEK，存入 Redis：{namespace}:cek:{newVersion}
3. SCAN 扫描 {namespace}:* 下所有 Key（每批 100 个，非阻塞）
4. 跳过 CEK Key（含 :cek: 的 Key）
5. 对每个密文配置：
   a. 用旧版本 CEK 解密得到明文
   b. 用新版本 CEK 重新加密
   c. 写回 Redis
6. 提示运维人员更新 config.center.cek.current-version
7. 24 小时后可安全删除旧版本 CEK
```

---

## 5. 数据模型

### 5.1 Redis Key 规范

| 类型 | 单机模式 Key 格式 | Cluster 模式 Key 格式 |
|------|-----------------|---------------------|
| 普通/加密配置 | `{namespace}:{configKey}` | `{env}:{namespace}:{configKey}` |
| CEK | `{namespace}:cek:{version}` | `{namespace}:cek:{version}` |

示例（namespace=`my-service`，env=`prod`）：

```
my-service:db.primary.password     → 加密配置密文
my-service:order.timeout.ms        → 普通配置值
my-service:cek:1                   → CEK v1 密文
prod:my-service:db.password        → Cluster 模式下的加密配置
```

### 5.2 本地缓存文件结构

```yaml
# ~/.config-center/cache/config-plain.yml
my-service:
  order.timeout.ms: "5000"
  app.greeting: "Hello, World!"
  feature.enabled: "true"

# ~/.config-center/cache/config-secure.yml
my-service:
  db.primary.password: "v1:abc...==:xyz...=="   # 密文，不解密存储
  pay.alipay.secret.key: "v1:def...==:uvw...=="
```

### 5.3 核心接口

**`ConfigContext`**

```java
public interface ConfigContext {
    String get(String key);
    String get(String key, String defaultValue);
    String getSecure(String key);                    // 读取并解密
    String getSecure(String key, String defaultValue);
    boolean exists(String key);
}
```

**`ConfigPersistent`**

```java
public interface ConfigPersistent {
    String load(String namespace, String key);
    void save(String namespace, String key, String value);
    void delete(String namespace, String key);
    int order();   // 数值越小优先级越高，内置 LocalYamlPersistent = 100
}
```

---

## 6. 配置项设计

完整配置项及默认值（前缀：`config.center`）：

```yaml
config:
  center:
    # ── 开关 ────────────────────────────────────────────────────────────────
    enabled: true
    # 是否启用配置中心。false 时所有注解（@ConfigValue/@EncryptedValue/@EagerValue）
    # 均不生效，服务完全依赖本地 application.yml，适用于本地开发场景。

    # ── Redis 连接 ───────────────────────────────────────────────────────────
    redis-host: 127.0.0.1
    # Redis 服务地址，支持 IP 或域名。

    redis-port: 6379
    # Redis 服务端口。

    redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}
    # Redis 认证密码。必须通过环境变量注入，禁止明文写入配置文件。
    # 内部使用 char[] 存储，建立连接后立即清零，减少内存暴露时间。

    redis-db: 0
    # Redis DB 编号，仅在非 cluster-mode 且 env 未命中 env-db-mapping 时作为兜底值使用。
    # 通常不需要手动设置，由 env-db-mapping 自动决定。

    # ── 环境与命名空间 ────────────────────────────────────────────────────────
    namespace: ${spring.application.name}
    # 命名空间，作为所有 Redis Key 的前缀（格式：{namespace}:{key}）。
    # 默认取 spring.application.name，不同服务之间配置天然隔离。
    # 不能为空或字符串 "null"，否则启动时快速失败。

    env: prod
    # 当前环境标识，取值通常为 prod / staging / test / dev。
    # 单机模式下用于查找 env-db-mapping 对应的 Redis DB；
    # Cluster 模式下作为 Redis Key 的第一段前缀（{env}:{namespace}:{key}）。

    cluster-mode: false
    # 是否使用 Redis Cluster 模式。
    # false（默认）：通过 Redis DB 编号隔离不同环境，Key 格式为 {namespace}:{key}。
    # true：通过 Key 前缀隔离，Key 格式为 {env}:{namespace}:{key}，强制使用 DB 0。

    env-db-mapping:
    # 各环境到 Redis DB 编号的映射，仅在 cluster-mode=false 时生效。
    # 可按需增减环境，未命中时回退到 redis-db 的值。
      prod: 0       # 生产环境 → DB 0
      staging: 1    # 预发环境 → DB 1
      test: 2       # 测试环境 → DB 2

    # ── 加载策略 ─────────────────────────────────────────────────────────────
    load-order: redis,local,custom
    # 配置源加载顺序，逗号分隔，按顺序尝试，取到有效值即停止。
    # redis：从 Redis 读取（优先，实时性最高）。
    # local：从本地 YAML 缓存读取（~/.config-center/cache/，Redis 不可用时的降级来源）。
    # custom：从业务方自定义 ConfigPersistent 实现读取（order < 100 的 Bean）。

    connect-timeout-ms: 3000
    # 正式 Redis 连接超时时间（毫秒）。超时后降级到本地缓存，后台探活线程持续尝试恢复。

    sync-interval-seconds: 30
    # 定时全量同步间隔（秒）。作为 Keyspace Notification 的兜底机制，
    # 保证即使错过实时通知，配置也能在此间隔内最终一致。

    eager-timeout-ms: 5000
    # @EagerValue 优先加载阶段的 Redis 连接超时（毫秒）。
    # 此阶段在 prepareEnvironment() 中同步执行，超时后降级到本地缓存；
    # 若本地缓存也无值且无 defaultValue，则启动直接失败。

    # ── 加密密钥 ─────────────────────────────────────────────────────────────
    cek:
      current-version: 1
      # 当前使用的 CEK（配置加密密钥）版本号。
      # CEK 轮换后需将此值更新为新版本号并滚动重启服务。
      # 过渡期内组件自动兼容 current-version-1 和 current-version-2 两个旧版本解密。
```

---

## 7. 关键设计决策

### 7.1 为什么用 ContextRefreshedEvent 而非 @PostConstruct

`@PostConstruct` 在单个 Bean 初始化完成后立即执行，此时其他 Bean 可能尚未就绪，注入到半初始化 Bean 会引发问题。`ContextRefreshedEvent` 在所有 Bean 完全初始化后触发，保证注入时机的安全性。同时使用 `AtomicBoolean` 防止父子容器场景下重复触发。

### 7.2 为什么内存缓存不设 TTL

内存缓存的失效由两个机制主动触发：Keyspace Notification（配置变更时立即失效对应 Key）和定时全量同步（每 30s 清空全量缓存重新加载）。主动失效比 TTL 过期更精准，且避免了 TTL 到期时的缓存击穿问题。

### 7.3 为什么 lockMap 以类名为 Key 而非 Bean 实例

以 Bean 实例为 Key 会对 prototype 作用域 Bean 产生强引用，导致 Bean 无法被 GC 回收，造成内存泄漏。以类名（`Class.getName()`）为 Key，同类 Bean 共享一把锁，对单例 Bean（绝大多数场景）完全满足并发安全要求。

### 7.4 为什么 EagerValue 建立独立的临时 Redis 连接

`EnvironmentPostProcessor` 执行时 Spring 容器尚未初始化，无法使用 `@Autowired` 注入 Bean。因此需要手动读取 `Environment` 中的连接参数，建立临时连接，使用完毕后立即销毁，不复用正式的 `configCenterRedisConnectionFactory`。

### 7.5 为什么 CEK 缓存返回副本而非原始引用

调用方（`ConfigInjector`、`CekRotateTool` 等）在使用完 CEK 后会调用 `Arrays.fill(cek, (byte) 0)` 清零，如果返回原始引用，清零操作会破坏缓存中的 CEK，导致后续解密失败。返回 `Arrays.copyOf()` 副本可以让调用方安全清零，同时保护缓存中的原始值。

### 7.6 为什么 probeRedis 使用 RedisCallback 而非 getConnection()

`redisTemplate.getConnectionFactory().getConnection()` 获取的连接需要调用方手动关闭，探活线程中容易遗漏，造成连接泄漏。`redisTemplate.execute(RedisCallback)` 由 Spring 统一管理连接的获取和归还，是更安全的使用方式。

### 7.7 为什么本地缓存文件写入使用 ATOMIC_MOVE

普通文件写入（`FileWriter` 直接覆盖）在写入过程中如果进程崩溃，会产生内容不完整的损坏文件。下次降级读取时会解析失败，导致配置全部丢失。`ATOMIC_MOVE`（先写 `.tmp` 临时文件，再原子 rename）保证文件要么是完整的旧版本，要么是完整的新版本，不存在中间状态。
