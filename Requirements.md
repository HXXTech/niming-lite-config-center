# 轻量级配置中心 · 需求文档

**项目名称**：niming-lite-config-center  
**版本**：1.0.2  
**Maven 坐标**（多模块）：

| 模块 | artifactId | 说明 |
|------|-----------|------|
| 父 POM | `niming-lite-config-center` | 多模块聚合，统一版本管理 |
| 公共模块 | `niming-lite-config-center-common` | 共享数据模型：ConfigMeta、DataType，无 Spring 依赖 |
| 安全模块 | `niming-lite-config-center-security` | AES-256 加解密、CEK 管理 |
| 核心模块 | `niming-lite-config-center-core` | Spring Boot Starter，配置注入与动态刷新 |
| 管理后台 | `niming-lite-config-center-manager` | 独立 Web 服务，提供配置管理 UI 与 REST API |

**版本变更记录**：

| 版本 | 变更说明 |
|------|----------|
| 1.0.2 | 安全加固：Redis 密码改用 `char[]` 存储并在连接后清零；管理后台 `KEYS *` 改为 `SCAN` 游标迭代；save/encrypt 接口 key 移入请求体，彻底规避含点号 key 的路由截断问题 |
| 1.0.1 | 初始版本 |

---

## 一、背景与目标

在微服务架构中，各服务存在大量需要在运行时动态调整的配置参数，例如限流阈值、开关标志、第三方服务密钥等。传统做法是将配置写死在 `application.yml` 中，每次修改都需要重新打包部署，效率低且风险高。

本项目旨在提供一个**轻量级、零侵入、开箱即用**的分布式配置中心解决方案，以 Redis 为配置存储后端，满足以下核心目标：

- 无需搭建独立的配置中心服务，引入 Starter 即可使用
- 支持配置热更新，变更后秒级生效，无需重启服务
- 支持敏感配置加密存储，业务代码无感知
- Redis 不可用时自动降级，保障服务可用性
- 提供完整的安全机制，防止密钥泄露
- 提供可视化管理后台，支持配置的增删改查、加密操作与多环境切换
- 配置值以结构化 JSON 格式存储，携带类型、描述、版本等元数据，便于管理与审计

---

## 二、功能需求

### 2.1 配置注入

**FR-01 配置注入**：支持通过 `@ConfigValue` 注解将 Redis 中的配置值注入到 Spring Bean 的字段中，字段类型支持 `String`、`Integer`、`Long`、`Boolean`、`Double` 等常用类型。`@ConfigValue` 提供 `encrypted` 属性（默认 `false`），设为 `true` 时组件自动完成"读取密文 → AES-256 解密 → 注入明文"全流程，业务代码直接使用明文值，无需区分两种注解。

**FR-03 优先加载配置**：支持通过 `@EagerValue` 注解标注需要在 Spring Bean 初始化之前就绪的配置字段（如数据库连接参数、Redis 连接参数等），在 `EnvironmentPostProcessor` 阶段同步从 Redis 拉取并注册到 Spring `Environment`，确保连接类 Bean 初始化时能拿到正确的值。`@EagerValue` 支持 `String` 及复合对象（POJO、`List`、`Map` 等）类型字段，复合对象通过 Jackson 反序列化自动完成类型转换。

**FR-04 默认值支持**：`@ConfigValue` 和 `@EagerValue` 均支持 `defaultValue` 属性，配置不存在或类型转换失败时使用默认值，空字符串表示无默认值。

**FR-05 编程式查询**：提供 `ConfigContext` 接口，支持通过代码主动查询配置值，适用于无法使用字段注入的场景（如 `@Prototype` Bean、动态 Key 查询）。

### 2.2 动态刷新

**FR-06 实时刷新**：通过 Redis Keyspace Notification 监听配置变更事件，在 Redis 中修改配置后，相关 Bean 字段秒级自动更新，无需重启服务。

**FR-07 定时全量同步**：除实时监听外，支持配置定时全量同步间隔（默认 30 秒），作为 Keyspace 通知的兜底机制，防止通知丢失导致配置不一致。

**FR-08 变更回调**：支持通过 `@OnConfigChanged` 注解标注无参方法，当指定配置 Key 发生变更时，在字段刷新完成后自动调用该方法，适合用于重建依赖配置的客户端对象（如重建支付 SDK 客户端）。

**FR-09 配置驱动持有者**：提供 `AbstractConfigDrivenHolder<T>` 抽象基类，业务方继承并实现 `buildInstance()` 方法，配置中心在配置变更后自动重建持有对象，无需手动监听变更。

### 2.3 加密安全

**FR-10 两级密钥体系**：采用 RootKey → CEK（配置加密密钥）两级密钥体系。RootKey 存储在本地文件系统，CEK 由 RootKey 加密后存储在 Redis，实际配置值由 CEK 加密。

**FR-11 CEK 版本管理**：支持 CEK 版本号管理，轮换时新旧版本并存，保证滚动发布期间各实例均可正常解密。

**FR-12 CEK 轮换**：提供 `CekRotateTool` 命令行工具，自动完成新 CEK 生成、历史密文重加密、版本号提示更新全流程。

**FR-13 配置加密工具**：提供 `ConfigEncryptTool` 命令行工具，运维人员可用其将明文配置加密为密文，再写入 Redis。明文通过环境变量传入，不在命令行中直接传值，防止进程列表泄露。

**FR-14 根密钥生成工具**：提供 `RootKeyGenTool` 命令行工具，生成 32 字节随机根密钥文件，自动设置文件权限为 400。

### 2.4 高可用与降级

**FR-15 本地 YAML 降级缓存**：Redis 成功读取配置后，自动同步到本地 YAML 文件（`~/.niming-lite-config-center/cache/`）。Redis 不可用时，自动降级到本地缓存，保障服务可用性。

**FR-16 Redis 熔断与自动恢复**：Redis 连接异常时立即标记不可用并降级，后台探活线程每 30 秒发起 PING 探测，成功后自动恢复，避免瞬时抖动导致永久降级。

**FR-17 内存读缓存**：Redis 成功读取后写入内存缓存，后续读取优先命中缓存，降低 Redis 读压力；Keyspace 通知或定时同步触发时主动刷新缓存。

**FR-18 自定义持久化扩展**：提供 `ConfigPersistent` 扩展接口，业务方可实现自定义配置源（如 MySQL、Nacos），声明为 Spring Bean 后自动注册到加载链，通过 `order()` 控制优先级。

### 2.5 启动校验

**FR-19 必填配置校验**：应用启动时全量扫描所有 Bean 字段，对无默认值的必填配置执行存在性校验，缺失时快速失败并给出明确错误信息，避免带着错误配置启动后在运行时才暴露问题。

**FR-20 Namespace 校验**：`niming.lite.config.center.namespace` 为空或值为字符串 `"null"` 时，启动直接失败，给出明确错误提示。

**FR-21 EagerValue 快速失败**：`@EagerValue` 标注的必填配置在 Redis 和本地缓存中均不存在且无默认值时，启动直接失败。

### 2.6 可观测性

**FR-22 健康检查端点**：集成 Spring Boot Actuator，提供 `/actuator/health` 健康检查，暴露 Redis 连接状态、是否降级、上次同步时间、CEK 版本等信息。

**FR-23 审计日志**：配置变更时记录审计日志（变更来源、Key、变更前后值），使用独立 Logger `niming.lite.config.center.audit`，可通过日志框架配置输出到独立文件。`@ConfigValue(encrypted = true)` 的加密配置只记录 Key，不记录任何值，防止审计日志成为泄露渠道。**只有配置值真正发生变化时才写入审计日志**：普通字符串值直接比较，JSON 类型配置通过 `JsonNode.equals` 进行语义比较（消除字段顺序差异导致的误判），复合对象先序列化为 JSON 再做语义比较；值未变化时跳过字段刷新与审计日志记录。

### 2.7 多环境隔离

**FR-24 单机多 DB 隔离**：非 Cluster 模式下，通过 `env-db-mapping` 配置不同环境（prod/staging/test）对应不同 Redis DB 编号，实现环境隔离。

**FR-25 Cluster 模式 Key 隔离**：Cluster 模式下，Redis Key 格式切换为 `env:namespace:key`，通过 Key 前缀实现环境隔离。

### 2.8 结构化配置存储（ConfigMeta）

**FR-26 结构化 Value 格式**：Redis 中的配置值不再存储裸字符串，而是存储 JSON 格式的 `ConfigMeta` 对象，包含以下字段：

| 字段 | 类型 | 说明 |
|------|------|------|
| `value` | String | 配置的实际值（明文或密文） |
| `type` | String | 数据类型，取值为 `DataType` 枚举名称 |
| `desc` | String | 配置说明，可为空 |
| `encrypted` | boolean | 是否为加密配置 |
| `version` | int | 版本号，每次保存自动递增 |
| `updatedAt` | String | 最后更新时间（ISO-8601 格式） |
| `updatedBy` | String | 最后更新人，可为空 |

**FR-27 DataType 枚举**：支持以下数据类型，由 `DataType` 枚举定义：`STRING`、`INTEGER`、`LONG`、`BOOLEAN`、`DOUBLE`、`FLOAT`、`JSON`。

**FR-28 JSON 类型严格校验**：当 `type` 为 `JSON` 时，保存前必须对 `value` 进行严格的 JSON 语法校验（使用 Jackson `ObjectMapper.readTree()` 真正解析），拒绝任何非法 JSON，包括含有全角逗号（`，`）等非标准字符的字符串。

### 2.9 管理后台（manager 模块）

**FR-30 配置列表查看**：管理后台提供配置列表页面，展示当前 namespace 下所有配置的 Key、Value（密文显示完整密文原文）、数据类型（DataType）、说明（desc）、版本号（version）、加密状态。

**FR-31 配置增删改**：支持通过 Web 界面新增、编辑、删除配置项，保存时可指定数据类型（type）和说明（desc），并可选择是否自动加密。

**FR-32 密文查看明文**：对于加密类型的配置，提供「查看明文」操作，调用后端解密接口实时解密并展示明文，同时展示密文原文，支持一键复制明文。

**FR-33 加密工具**：管理后台内置加密工具，输入明文后调用后端接口生成密文，支持一键复制密文，便于手动写入 Redis。

**FR-34 Namespace / 环境动态切换**：管理后台支持在不重启服务的情况下，通过界面切换当前操作的 namespace 和环境（env），切换后配置列表立即刷新，展示目标 namespace/env 下的配置。

**FR-35 管理后台 REST API**：所有管理操作均通过 REST API 提供，HTTP 方法仅使用 GET 和 POST，接口列表如下：

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/health` | GET | 健康检查，返回 Redis 状态、namespace、env、CEK 版本 |
| `/api/context` | GET | 获取当前 namespace / env / clusterMode |
| `/api/context` | POST | 动态切换 namespace 和/或 env |
| `/api/configs` | GET | 获取当前 namespace 下所有配置（返回完整 ConfigMeta） |
| `/api/configs/{key:.+}` | GET | 获取单个配置（返回完整 ConfigMeta） |
| `/api/configs/save` | POST | 新增或更新配置，请求体含 key/value/type/desc/encrypted 字段 |
| `/api/configs/{key:.+}/delete` | POST | 删除配置 |
| `/api/configs/encrypt` | POST | 加密明文并写入 Redis，请求体含 key/plainText/type/desc 字段 |
| `/api/configs/{key:.+}/decrypt` | POST | 解密指定 key 的密文，返回明文（不修改 Redis） |
| `/api/configs/{key:.+}/ciphertext` | GET | 获取密文原文（不解密） |
| `/api/encrypt` | POST | 加密明文，返回密文（不写入 Redis） |
| `/api/cek/version` | GET | 查询当前 CEK 版本 |
| `/api/cek/init` | POST | 初始化 CEK（若不存在则生成） |

---

## 三、非功能需求

**NFR-01 零侵入**：通过 `spring.factories` 自动装配，业务方只需引入依赖，无需手动注册任何 Bean 或配置类。

**NFR-02 可禁用**：支持通过 `niming.lite.config.center.enabled=false` 完全禁用配置中心，不影响宿主工程正常启动。

**NFR-03 独立 Redis 连接**：配置中心使用独立的 Redis 连接工厂（`configCenterRedisConnectionFactory`），与宿主工程的 Redis 连接完全隔离，互不干扰。

**NFR-04 密码安全**：Redis 密码通过 `char[]` 存储，建立连接后立即调用 `wipePassword()` 清零，`getRedisPasswordAsString()` 每次从 `char[]` 重新构造临时字符串，不缓存 `String` 对象；根密钥使用后在 `finally` 块中调用 `Arrays.fill(key, (byte)0)` 清零，不以 `String` 形式存储，防止 JVM 字符串常量池泄露。

**NFR-05 刷新失败重试**：配置刷新失败时最多重试 3 次，采用指数退避（1s/2s/4s），重试在独立后台线程池中异步执行，不阻塞 Keyspace 监听线程。

**NFR-06 父子容器安全**：使用 `AtomicBoolean` 防止 `ContextRefreshedEvent` 在父子容器场景下被触发多次，导致重复初始化。

**NFR-07 兼容性**：支持 Java 8+，Spring Boot 2.x。

---

## 四、约束与边界

- 配置存储后端固定为 Redis，不支持其他存储（可通过 `ConfigPersistent` 扩展）
- 加密算法固定为 AES-256-CBC，密文格式为 `v1:{Base64(IV)}:{Base64(CipherText)}`
- 根密钥文件必须为 32 字节，建议权限设置为 400；路径通过 JVM 参数 `-Dconfig.root.key.path` 指定
- `@EagerValue` 支持 `String` 及复合对象（POJO、`List`、`Map` 等）类型字段；`String` 类型注册到 Environment 后由 Spring 完成类型转换，复合对象通过 Jackson 反序列化直接注入字段
- 定时同步和 Keyspace 监听为互补机制，建议同时启用
- CEK 轮换期间最多兼容回退 2 个旧版本
- 管理后台 REST API 仅使用 GET 和 POST 两种 HTTP 方法
- save/encrypt 接口的 key 通过请求体传递，不放在 URL 路径中，避免含点号的 key 被 Spring MVC 截断
- Redis Value 统一存储为 `ConfigMeta` JSON 格式
- 管理后台配置列表使用 `SCAN` 游标迭代替代 `KEYS *`，避免阻塞 Redis 主线程
