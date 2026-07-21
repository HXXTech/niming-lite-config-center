# 轻量级配置中心 niming-lite-config-center

> 一个轻量级、零侵入、开箱即用的分布式配置中心。以 Redis 为配置存储后端，支持配置热更新、敏感配置加密存储、Redis 不可用时自动降级，并提供可视化管理后台。

## 特性

- **零侵入**：Spring Boot Starter 自动装配，引入依赖即可使用，无需手动注册 Bean。
- **配置热更新**：基于 Redis Keyspace Notification + 定时全量同步（默认 30s），变更秒级生效，无需重启。
- **敏感配置加密**：AES-256-CBC + RootKey → CEK 两级密钥体系，业务代码无感知。
- **高可用降级**：Redis 不可用时自动降级到本地 YAML 缓存，服务不中断。
- **可视化管理后台**：配置增删改查、加密操作、多环境隔离、应用注册与在线感知。
- **结构化存储**：配置以 `ConfigMeta` JSON 存储，携带类型、说明、版本等元数据。
- **多环境隔离**：同一 Redis 实例按 DB 隔离，客户端仅需配置 `env`，无需关心 `redis-db`。
- **可观测性**：Actuator 健康端点 + 独立审计日志。

## 模块划分

| 模块 | artifactId | 说明 |
|------|-----------|------|
| 父 POM | `niming-lite-config-center` | 多模块聚合，统一版本管理 |
| 公共模块 | `niming-lite-config-center-common` | 共享模型 `ConfigMeta` / `DataType`，无 Spring 依赖 |
| 安全模块 | `niming-lite-config-center-security` | AES-256 加解密、CEK 管理 |
| 安全工具模块 | `niming-lite-config-center-security-tool` | 独立命令行安全工具（不传递引入到业务 Starter） |
| 核心模块 | `niming-lite-config-center-core` | Spring Boot Starter：注入、刷新、降级 |
| 示例模块 | `niming-lite-config-center-example` | 使用示例 |
| 管理后台 | `niming-lite-config-center-manager` | 独立 Web 服务，配置管理 UI 与 REST API |

## 架构概览

```mermaid
flowchart TB
    subgraph App[宿主 Spring Boot 应用]
        A1["@ConfigValue / @EagerValue / @OnConfigChanged"]
        A2["ConfigCenterAutoConfiguration<br/>BeanConfigIndex → ConfigInjector → ConfigRefresher"]
        A1 --> A2
    end
    A2 --> Redis[(Redis<br/>ConfigMeta JSON)]
    A2 --> Local[(本地 YAML 缓存<br/>~/.niming-lite-config-center/cache)]
    A2 --> Custom[(自定义扩展源<br/>ConfigPersistent)]
    subgraph Mgr[niming-lite-config-center-manager :8081]
        M1["ConfigController (REST API)"]
        M2["管理 UI (index.html)"]
        M2 --> M1
        M1 --> Redis
    end
```

## 快速开始

### 1. 引入依赖

仅业务服务引入核心 Starter（安全模块已被 core 自动依赖）：

```xml
<dependency>
    <groupId>study.niming</groupId>
    <artifactId>niming-lite-config-center-core</artifactId>
    <version>1.0.0</version>
</dependency>
```

> 安全工具模块 `niming-lite-config-center-security-tool` 仅供管理后台或运维工具工程按需引入，业务服务不要引入。

### 2. 最小配置（application.yml）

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
        # Redis 密码 / 用户名通过环境变量注入，禁止明文写入
        # redis-password: ${CONFIG_CENTER_REDIS_PASSWORD:}
        env: prod           # 环境标识（prod/staging/test/dev），必填
```

客户端只需配置 `namespace`（默认取 `spring.application.name`）和 `env`，**无需配置 `redis-db`** —— Starter 启动时自动从 DB0 的准入记录（`config-center:app:{namespace}`）中按 `namespace + env` 查找 `assignedDb`，找不到则直接快速失败。

### 3. 使用

```java
@Component
public class PayService {
    // volatile 保证动态刷新的内存可见性
    @ConfigValue(value = "pay.timeout", defaultValue = "5000")
    private volatile Integer payTimeout;

    // 加密配置：框架自动解密后注入明文，业务代码直接使用
    @ConfigValue(value = "pay.alipay.secret.key", encrypted = true)
    private volatile String alipaySecretKey;
}
```

## 核心注解

| 注解 / 接口 | 作用 |
|------|------|
| `@ConfigValue` | 注入 Redis 配置值；支持 `defaultValue`、`encrypted=true`、实例/静态字段、POJO / List / Map |
| `@EagerValue` | 在 `EnvironmentPostProcessor` 阶段（Bean 初始化前）优先加载连接类配置（DB / Redis / MQ） |
| `@OnConfigChanged` | 指定 key 变更后自动回调（字段刷新完成后触发） |
| `AbstractConfigDrivenHolder<T>` | 多配置共同构建的对象，配置变更后自动 `rebuild()` |
| `ConfigContext` | 编程式查询：`get(key)` / `get(key, default)` / `getSecure(key)` / `exists(key)` |

> 所有 `@ConfigValue` 字段必须声明为 `volatile`（含 `encrypted=true`）。`@EagerValue` 的 `String` 类型字段本身不注入值，实际通过 `@Value("${key}")` 从 Environment 读取。

更完整的用法、REST API、多环境、健康检查、审计日志与常见问题见 [User Guide.md](User Guide.md)。

## 加密与安全

采用 **RootKey → CEK** 两级密钥体系：

- **RootKey**：32 字节随机文件，权限 400，本地存储，不入库。
- **CEK**：由 RootKey 加密后存于 Redis（Key 格式 `{namespace}:cek:{version}`），客户端仅读取解密，不执行任何写操作。
- **密文格式**：`v1:{Base64(IV)}:{Base64(CipherText)}`（AES-256-CBC，每次随机 IV，相同明文产生不同密文）。

命令行工具（独立模块 `security-tool`）：

| 工具 | 用途 |
|------|------|
| `RootKeyGenTool` | 生成 32 字节根密钥文件（权限 400） |
| `ConfigEncryptTool` | 明文 → 密文（明文走环境变量，不落命令行） |
| `CekRotateTool` | 轮换 CEK：新密钥生成 + 历史密文重加密 |

客户端 Redis 账号建议**仅授予读权限**（`~* &* +@read`），CEK 初始化等写操作由管理端负责 —— 这样即使客户端账号泄露也无法篡改配置或 CEK。

## 管理后台

独立 Spring Boot 应用（默认端口 8081）：

```bash
cd niming-lite-config-center-manager
bash start.sh
# 或手动
java -jar niming-lite-config-center-manager-1.0.0.jar \
  --server.port=8081 \
  --niming.lite.config.center.redis-host=127.0.0.1 \
  --niming.lite.config.center.namespace=default \
  --niming.lite.config.center.env=prod \
  --niming.lite.config.center.root-key-dir=/secure/keys
```

启动后访问 http://localhost:8081 。功能包括：配置列表 / 增删改 / 加密配置查看明文 / 批量复制 / Namespace·Env 动态切换 / 应用注册与在线感知 / 加密工具卡片。

主要 REST API：

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/health` | GET | 健康检查 |
| `/api/configs` | GET | 配置列表 |
| `/api/configs/save` | POST | 保存配置（key 在请求体，兼容 shortKey 与完整 Redis key） |
| `/api/configs/{key}/delete` | POST | 删除配置 |
| `/api/configs/encrypt` | POST | 加密并保存 |
| `/api/configs/decrypt` | POST | 解密查看明文（不写入 Redis） |
| `/api/configs/copy` | POST | 批量复制配置到指定 DB / Namespace / Env |
| `/api/context` | GET / POST | 获取 / 切换 namespace·env |
| `/api/nav` | GET | 导航树（跨 DB 聚合，含在线状态） |
| `/api/registry` | GET | 应用注册列表 |
| `/api/admin/app/*` | GET / POST | 应用准入注册 / 启禁用 / 导出密钥 |

> 管理端写接口仅用 GET / POST（兼容代理与防火墙）；含点号的 key 通过请求体传递，避免被 Spring MVC 识别为文件扩展名而截断。
> 管理后台仅供内部运维使用，生产环境建议通过 VPN / 防火墙限制访问，不要暴露公网。

## 部署与运维

- **Redis 模式**：支持 `standalone`（单机/主从，默认）与 `sentinel`（哨兵），**不支持 Cluster 模式**。哨兵模式通过 `sentinel-master` / `sentinel-nodes` 配置，DB 隔离策略与单机一致。
- **多环境隔离**：同一 Redis 实例按 DB 隔离，由管理端在 DB0 维护准入记录，客户端零配置 `redis-db`。
- **健康检查**：引入 `spring-boot-starter-actuator` 后访问 `/actuator/health`，Redis 不可用时状态为 `DEGRADED` 并附降级原因。
- **审计日志**：独立 Logger `niming.lite.config.center.audit`，加密配置值显示为 `[REDACTED]`，仅值真正变化时记录。

## 与其他配置中心对比

niming-lite-config-center 以 **Redis 为唯一强依赖**，专注配置管理（不做服务发现）。与 Apollo / Nacos / Consul / Spring Cloud Config / 云厂商 Nacos 相比：

| 维度 | nlc | 主流方案 |
| --- | --- | --- |
| 部署形态 | **1 个 Manager 进程 + 1 个 Redis** | Apollo 9+ 节点 / Nacos 3 节点 + MySQL / Consul 3~5 节点 |
| 配置加密 | 原生 **CEK + RootKey**，默认开启、客户端只读 | Nacos/Apollo 支持（需接插件/加密组件） |
| 复杂类型 | `@EagerValue` 原生支持 POJO/List/Map | 多数需自行反序列化 |
| 经济成本（年） | **¥0~3,000**（已有 Redis 近乎零增量） | 云 Nacos ≈ ¥1.9~2.6 万；自托管更高 |
| 厂商锁定 | 无（完全自托管、可私有化） | 云托管版强锁定 |

**核心优势**：极致轻量（仅依赖 Redis）、经济成本最低（约为云 Nacos 的 1/10~1/20）、原生加密默认开启、零侵入注解客户端、无厂商锁定。

> 完整对比（架构速览、功能矩阵、运维与经济成本、选型建议、本地部署）见 [配置中心对比分析.md](配置中心对比分析.md)。

## 兼容性

| 项 | 要求 |
|----|------|
| Java | 8+ |
| Spring Boot | 2.x |
| Redis | 单机 / 主从 或 哨兵（不支持 Cluster） |
| 构建工具 | Maven |

## 构建

```bash
mvn clean package
# 管理后台产物：niming-lite-config-center-manager/target/*.jar
```

应用接入配置中心前，必须由管理员在管理后台「应用管理」完成注册（namespace + env），未注册应用启动时将被拒绝。

## 安全须知

- 根密钥文件权限设为 `400`，**绝不提交到代码仓库**，建议通过 KMS / Secret 管理工具分发。
- Redis 密码、根密钥路径等敏感信息通过环境变量注入，不写明文配置文件。
- CEK 建议定期轮换（如每季度），滚动发布期间新旧版本并存可正常解密；旧版本建议保留至少 24 小时后再删除。
- 管理后台生产环境不要暴露到公网。

## 文档

- [Requirements.md](Requirements.md) —— 需求文档（用户故事、非功能需求、约束与边界）
- [User Guide.md](User Guide.md) —— 用户使用指南（注解详解、加密、管理后台、FAQ）
- [Technical Design.md](Technical Design.md) —— 技术设计文档（架构、刷新机制、加密设计、管理后台设计）

## 许可证

本项目采用 [Apache License 2.0](LICENSE)。
