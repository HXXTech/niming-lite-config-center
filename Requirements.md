# 轻量级配置中心 — 需求文档

> 版本：1.2.0 | 状态：已完成

---

## 目录

1. [背景与目标](#1-背景与目标)
2. [术语定义](#2-术语定义)
3. [功能需求](#3-功能需求)
4. [非功能需求](#4-非功能需求)
5. [约束与边界](#5-约束与边界)

---

## 1. 背景与目标

### 1.1 背景

在微服务架构下，各服务的运行参数（超时时间、功能开关、限流阈值等）和敏感配置（数据库密码、第三方密钥等）分散在各自的 `application.yml` 中，存在以下问题：

- **变更成本高**：修改任何配置都需要重新打包、发布、重启服务，发布窗口受限
- **安全风险大**：数据库密码、API 密钥等敏感信息以明文形式存在于代码仓库和配置文件中，存在泄露风险
- **管理混乱**：多环境（开发、测试、预发、生产）配置分散，容易出现环境配置错用的问题
- **缺乏审计**：配置变更无记录，出现问题时难以追溯

### 1.2 目标

构建一个轻量级配置中心 Spring Boot Starter，满足以下核心目标：

- 配置集中存储，支持运行时动态变更，无需重启服务
- 敏感配置加密存储，业务代码无感知地使用明文
- 连接类配置（数据库、ES、MQ 等）在服务启动时即可正确加载
- Redis 不可用时服务可降级运行，不因配置中心故障导致业务中断
- 以 Spring Boot Starter 形式交付，业务方零侵入接入

---

## 2. 术语定义

| 术语 | 说明 |
|------|------|
| Namespace | 命名空间，用于隔离不同服务的配置，默认取 `spring.application.name` |
| ConfigKey | 配置键，不含 namespace 前缀，如 `order.timeout.ms` |
| Redis Key | 实际存储在 Redis 中的完整键，格式为 `{namespace}:{key}` 或 `{env}:{namespace}:{key}` |
| RootKey | 根密钥，32 字节随机数，存储在服务器本地文件，用于加密 CEK |
| CEK | 配置加密密钥（Content Encryption Key），存储在 Redis（密文），用于加密实际配置值 |
| 密文格式 | `v1:{Base64(IV)}:{Base64(CipherText)}`，AES-256-CBC 加密 |
| EagerValue | 需要在 Bean 初始化前就绪的连接类配置 |
| 降级 | Redis 不可用时，自动切换到本地 YAML 缓存读取配置 |

---

## 3. 功能需求

### 3.1 配置存储与读取

**FR-01 集中存储**
配置以 Key-Value 形式存储在 Redis 中，Key 格式为 `{namespace}:{configKey}`，Value 为配置值字符串（明文或密文）。

**FR-02 普通配置注入**
提供 `@ConfigValue` 注解，标注在 Bean 字段上，服务启动后自动将 Redis 中对应的配置值注入该字段。支持以下字段类型：`String`、`Integer`/`int`、`Long`/`long`、`Boolean`/`boolean`、任意 POJO（JSON 反序列化）。

**FR-03 默认值支持**
`@ConfigValue` 和 `@EncryptedValue` 均支持 `defaultValue` 属性。配置不存在时使用默认值，不触发启动失败。

**FR-04 主动查询**
提供 `ConfigContext` 接口，支持业务代码主动查询配置值，适用于 Prototype Bean 或无法使用注解注入的场景。接口方法包括 `get(key)`、`get(key, defaultValue)`、`getSecure(key)`、`exists(key)`。

### 3.2 加密配置

**FR-05 加密存储**
敏感配置（数据库密码、第三方密钥等）以密文形式存储在 Redis，密文格式为 `v1:{Base64(IV)}:{Base64(CipherText)}`，采用 AES-256-CBC 算法。

**FR-06 透明解密注入**
提供 `@EncryptedValue` 注解，组件自动完成"读取密文 → AES 解密 → 注入明文"全流程，业务代码直接使用明文，无需关心加密细节。

**FR-07 双层密钥体系**
采用 RootKey + CEK 双层密钥体系：RootKey 存储在服务器本地文件（权限 400），CEK 以 RootKey 加密后存储在 Redis。CEK 支持版本化管理，便于轮换。

**FR-08 CEK 版本化轮换**
支持 CEK 版本升级，轮换时自动重加密所有历史密文配置。过渡期内同时支持新旧版本 CEK 解密（最多兼容 2 个旧版本），保证滚动发布期间各实例均可正常工作。

**FR-09 加密工具**
提供命令行工具 `ConfigEncryptTool`，运维人员可对明文进行加密，产出可直接写入 Redis 的密文。明文通过环境变量传入，不在命令行参数中出现，防止进程列表泄露。

**FR-10 CEK 轮换工具**
提供命令行工具 `CekRotateTool`，自动完成新 CEK 生成、历史密文重加密、版本提示更新全流程。使用 Redis SCAN 命令分批扫描，不阻塞 Redis 正常服务。

**FR-11 根密钥生成工具**
提供命令行工具 `RootKeyGenTool`，生成 32 字节随机根密钥文件，自动设置文件权限为 400。

### 3.3 动态刷新

**FR-12 Keyspace Notification 实时刷新**
订阅 Redis Keyspace Notification，当配置 Key 发生 `SET` 或 `DEL` 操作时，实时触发对应 Bean 字段的热更新，无需重启服务。

**FR-13 定时全量同步**
作为 Keyspace Notification 的兜底机制，按可配置的间隔（默认 30 秒）执行全量配置同步，保证最终一致性。

**FR-14 刷新失败重试**
刷新失败时自动进行指数退避重试，最多重试 3 次，间隔依次为 1s、2s、4s。重试在独立线程池中异步执行，不阻塞 Keyspace 监听线程。

**FR-15 Keyspace Notification 降级**
若 Redis 未开启 Keyspace Notification，组件自动退化为纯定时轮询模式，功能不受影响，仅实时性降低。

### 3.4 连接类配置优先加载

**FR-16 @EagerValue 注解**
提供 `@EagerValue` 注解，标注需要在 Spring Bean 初始化之前就绪的连接类配置字段（数据库地址/密码、ES 地址、MQ 连接参数等）。

**FR-17 EnvironmentPostProcessor 阶段加载**
`@EagerValue` 标注的配置在 Spring `prepareEnvironment()` 阶段（早于 `refreshContext()`）同步从 Redis 拉取，注册到 Spring `Environment`，使数据库连接池等 Bean 初始化时可通过标准 `@Value("${key}")` 读取到正确值。

**FR-18 EagerValue 加密支持**
`@EagerValue` 支持 `encrypted = true` 属性，标记该配置为密文，组件自动解密后再注入 `Environment`。

**FR-19 EagerValue 降级策略**
EagerValue 加载优先级：Redis → 本地 YAML 缓存 → `defaultValue`。三者均无值时启动直接失败，快速暴露问题。

### 3.5 高可用降级

**FR-20 本地 YAML 缓存**
每次从 Redis 成功读取配置后，自动同步到本地 YAML 文件（`~/.config-center/cache/`）。普通配置和加密配置分文件存储（`config-plain.yml` / `config-secure.yml`）。

**FR-21 Redis 熔断与自动恢复**
Redis 发生异常时自动标记为不可用，降级读取本地缓存。后台探活线程每 30 秒发起 PING 探测，成功后自动恢复，避免瞬时抖动导致永久降级。

**FR-22 原子文件写入**
本地缓存文件采用"写临时文件 + 原子 rename"策略，进程崩溃时不产生损坏的缓存文件，降级缓存始终可读。

**FR-23 自定义配置源**
支持业务方实现 `ConfigPersistent` 接口注入自定义配置源（如数据库、Consul 等），通过 `order()` 控制加载优先级。

### 3.6 启动校验

**FR-24 必填配置检查**
服务启动时（`ContextRefreshedEvent` 阶段）自动扫描所有 Bean 字段，对无默认值的 `@ConfigValue` / `@EncryptedValue` 字段检查配置是否存在，缺失则抛出异常，启动失败，给出明确的缺失 Key 列表。

**FR-25 类型转换校验**
启动时同步校验配置值能否成功转换为目标字段类型，转换失败且无默认值时启动失败。

**FR-26 Namespace 校验**
启动时校验 `namespace` 不为空且不为字符串 `"null"`，否则快速失败并给出明确错误信息。

### 3.7 审计日志

**FR-27 配置变更审计**
每次配置注入或刷新均记录审计日志，包含时间、来源（Keyspace 通知 / 定时同步 / 启动加载）、Key、变更结果。

**FR-28 敏感信息脱敏**
加密配置（`@EncryptedValue`）的审计日志只记录 Key 名称，不记录任何值（包括密文）。普通配置的值超过 200 字符时自动截断，防止大型 JSON 撑爆日志文件。

### 3.8 健康检查

**FR-29 Actuator 健康端点**
集成 Spring Boot Actuator，暴露配置中心健康状态，包含 Redis 连接状态、是否降级、上次同步时间、同步结果、CEK 版本、Keyspace Notification 是否启用等信息。

### 3.9 多环境隔离

**FR-30 单机模式环境隔离**
通过 Redis DB 编号隔离不同环境（默认：prod→DB0，staging→DB1，test→DB2），支持自定义映射。

**FR-31 Cluster 模式环境隔离**
Redis Cluster 模式下通过 Key 前缀隔离（格式：`{env}:{namespace}:{key}`），不依赖多 DB。

**FR-32 禁用开关**
支持通过 `config.center.enabled=false` 完全禁用配置中心，回退到本地 `application.yml`，适用于本地开发场景。

---

## 4. 非功能需求

### 4.1 性能

- **NFR-01** 配置读取命中内存缓存时，延迟应 < 1ms，不引入额外 Redis 网络开销
- **NFR-02** 全量 Bean 扫描时，无目标注解的 Bean 通过快速过滤跳过，避免无效反射开销
- **NFR-03** Redis SCAN 扫描（CEK 轮换工具）每批不超过 100 个 Key，不阻塞 Redis 正常服务

### 4.2 可靠性

- **NFR-04** Redis 不可用时，服务应能基于本地缓存继续运行，不因配置中心故障导致业务中断
- **NFR-05** 配置刷新失败时，保留字段旧值，不将 null 或错误值注入 Bean
- **NFR-06** 本地缓存文件写入采用原子操作，进程崩溃不产生损坏文件

### 4.3 安全性

- **NFR-07** Redis 密码禁止明文写入配置文件，必须通过环境变量注入；内存中使用 `char[]` 存储，建立连接后立即清零
- **NFR-08** 根密钥文件权限设置为 400，仅所有者可读
- **NFR-09** 加密配置的明文值不得出现在任何日志中（包括审计日志、应用日志、异常堆栈）
- **NFR-10** 加密工具的明文输入通过环境变量传入，不在命令行参数或进程列表中出现
- **NFR-11** CEK 在内存中使用后立即清零（`Arrays.fill(cek, (byte) 0)`），减少内存暴露时间
- **NFR-12** 根密钥采用短时内存缓存（5 分钟），平衡安全性与 I/O 性能

### 4.4 可观测性

- **NFR-13** 提供 Actuator 健康端点，实时反映配置中心运行状态
- **NFR-14** 审计日志使用独立 Logger（`config.center.audit`），支持通过日志框架配置输出到独立文件
- **NFR-15** 关键操作（启动完成、Redis 熔断/恢复、配置刷新失败）均有明确的日志输出

### 4.5 可维护性

- **NFR-16** 以 Spring Boot Starter 形式交付，业务方只需添加依赖和最小化配置即可接入，无需修改现有代码
- **NFR-17** 支持通过 `config.center.enabled=false` 一键禁用，不影响本地开发
- **NFR-18** 提供完整的命令行运维工具（根密钥生成、配置加密、CEK 轮换），运维操作有据可查

---

## 5. 约束与边界

### 5.1 技术约束

- 运行环境：Java 8+，Spring Boot 2.x
- 配置存储：依赖 Redis（单机或 Cluster），不支持其他存储后端
- 加密算法：AES-256-CBC，密钥长度固定 32 字节，不支持其他算法（可通过版本前缀 `v1` 扩展）
- 动态刷新实时性：依赖 Redis Keyspace Notification，Redis 未开启时退化为定时轮询（最大延迟等于 `sync-interval-seconds`）

### 5.2 不在范围内

- 不提供配置管理 Web 控制台（配置的写入通过 `redis-cli` 或运维工具完成）
- 不支持配置版本历史和回滚（需借助 Redis 外部备份实现）
- 不支持配置变更的审批流程
- `@EagerValue` 标注的配置不支持动态刷新（启动时一次性加载）
- 不支持 Redis Sentinel 模式（支持单机和 Cluster）
