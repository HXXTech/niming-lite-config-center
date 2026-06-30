# 轻量级配置中心 · 需求文档

**项目名称**：niming-lite-config-center
**版本**：1.0.0

---

## 一、背景与目标

在微服务架构中，各服务存在大量需要在运行时动态调整的配置参数，例如限流阈值、功能开关、第三方服务密钥等。传统做法是将配置写死在 `application.yml` 中，每次修改都需要重新打包部署，效率低且风险高。

本项目旨在提供一个**轻量级、零侵入、开箱即用**的分布式配置中心解决方案，以 Redis 为配置存储后端，核心目标如下：

无需搭建独立的配置中心服务，引入 Starter 即可使用；支持配置热更新，变更后秒级生效，无需重启服务；支持敏感配置加密存储，业务代码无感知；Redis 不可用时自动降级到本地缓存，保障服务可用性；提供可视化管理后台，支持配置的增删改查、加密操作与多环境切换；配置值以结构化 JSON 格式存储，携带类型、描述、版本等元数据，便于管理与审计。

> **定位说明**：本项目为轻量级方案，适合中小团队、单实例或少量实例部署场景，不适合大团队多服务实例高并发写入场景。

### 模块划分

| 模块 | artifactId | 说明 |
|------|-----------|------|
| 父 POM | `niming-lite-config-center` | 多模块聚合，统一版本管理 |
| 公共模块 | `niming-lite-config-center-common` | 共享数据模型：ConfigMeta、DataType，无 Spring 依赖 |
| 安全模块 | `niming-lite-config-center-security` | AES-256 加解密、CEK 管理等核心安全能力 |
| 安全工具模块 | `niming-lite-config-center-security-tool` | 可独立执行的命令行安全工具，避免被业务 Starter 传递引入 |
| 核心模块 | `niming-lite-config-center-core` | Spring Boot Starter，配置注入与动态刷新 |
| 管理后台 | `niming-lite-config-center-manager` | 独立 Web 服务，提供配置管理 UI 与 REST API，并显式依赖 security-tool |

---

## 二、用户故事

### 角色定义

本系统涉及两类使用者：**业务开发者**（负责在业务服务中接入配置中心 Starter）和**运维人员**（负责通过管理后台维护配置内容）。

---

### 2.1 配置注入

**US-01 普通配置注入**
作为业务开发者，我希望通过一个注解就能把 Redis 中的配置值注入到 Bean 字段里，这样我就不需要手动读取 Redis 或解析字符串，可以像使用普通字段一样直接使用配置值。

验收标准：在字段上标注 `@ConfigValue("key")`，应用启动后字段自动被赋值；支持 `String`、`Integer`、`Long`、`Boolean`、`Double`、`Float` 等常用类型；支持实例字段和 `static` 字段注入；配置不存在且无默认值时启动失败并给出明确提示。

> **static 字段注入说明**：`@ConfigValue` 支持标注在 `static` 字段上，框架通过 `StaticConfigIndex` 单独管理 static 字段绑定。static 字段属于类而非实例，不受 GC 影响，因此无需清理死条目。static 字段同样支持动态刷新，但字段必须声明为 `volatile` 以保证内存可见性；同时，声明该字段的类必须已经注册为 Spring Bean（如 `@Component`、`@Configuration` 或被 `@Bean` 创建），这样 `BeanConfigIndex.build()` 才能扫描到该字段并建立绑定关系。仅存在于普通工具类或未纳入 Spring 容器的类上的 `@ConfigValue static` 字段不会生效。

**US-02 加密配置注入**
作为业务开发者，我希望使用加密配置时和普通配置的用法完全一致，不需要在代码里手动解密，这样密钥管理逻辑就不会散落在业务代码中。

验收标准：在字段上标注 `@ConfigValue(value = "key", encrypted = true)`，框架自动完成"读取密文 → AES-256 解密 → 注入明文"全流程；业务代码直接使用明文值，无需感知加密细节；审计日志中该字段的值显示为 `[REDACTED]`，不记录任何明文或密文。

**US-03 优先加载配置**
作为业务开发者，我希望数据库连接参数、Redis 连接参数等在 Spring Bean 初始化之前就能从配置中心拿到，这样连接池 Bean 就能用上配置中心里的值，而不是只能写死在 `application.yml` 里。

验收标准：在字段上标注 `@EagerValue("key")`，框架在 `EnvironmentPostProcessor` 阶段（Bean 初始化之前）同步拉取并注册到 Spring `Environment`；支持 `String` 类型（注册到 Environment 后通过 `@Value` 读取）和复合对象类型（POJO、`List`、`Map` 等，通过 Jackson 直接注入字段）；必填配置缺失时启动直接失败。

**US-04 默认值兜底**
作为业务开发者，我希望为配置设置默认值，这样在配置中心还没有写入该配置时，服务也能正常启动并使用合理的默认行为，而不是直接报错。

验收标准：`@ConfigValue` 和 `@EagerValue` 均支持 `defaultValue` 属性；配置不存在或类型转换失败时自动使用默认值并打印 WARN 日志；空字符串表示无默认值（即必填）。

**US-05 编程式查询**
作为业务开发者，我希望在无法使用字段注入的场景（如 `@Prototype` Bean、运行时动态 Key）下，也能通过代码主动查询配置值。

验收标准：注入 `ConfigContext` 接口后，可调用 `get(key)`、`get(key, defaultValue)`、`getSecure(key)`、`exists(key)` 等方法；查询结果与字段注入保持一致，走相同的缓存和降级逻辑。

---

### 2.2 动态刷新

**US-06 配置变更实时生效**
作为业务开发者，我希望在管理后台修改配置后，业务服务的字段值能在几秒内自动更新，不需要重启服务，这样就能快速调整线上行为（如修改限流阈值、切换功能开关）。

验收标准：通过 Redis Keyspace Notification 监听变更事件，字段刷新延迟在秒级以内；字段必须声明为 `volatile` 以保证内存可见性；值未发生实际变化时不触发刷新和审计日志。

**US-07 定时兜底同步**
作为业务开发者，我希望即使 Keyspace 通知偶尔丢失，配置也能在一定时间内自动同步到最新状态，不需要人工干预。

验收标准：支持配置定时全量同步间隔（默认 30 秒）；定时同步与 Keyspace 通知互为补充，任一机制触发均可完成刷新。

**US-08 配置变更回调**
作为业务开发者，我希望在某个配置变更后自动触发一段逻辑（如重建第三方 SDK 客户端），而不需要自己写轮询或监听代码。

验收标准：在无参方法上标注 `@OnConfigChanged(keys = {"key1", "key2"})`，任意指定 key 变更时，在所有字段刷新完成后自动调用该方法；回调执行时字段已是最新值。

**US-09 配置驱动对象自动重建**
作为业务开发者，当一个对象（如支付客户端）依赖多个配置共同构建时，我希望任意一个配置变更后框架能自动重建该对象，不需要我手动监听每个 key 的变更。

验收标准：继承 `AbstractConfigDrivenHolder<T>` 并实现 `buildInstance()` 方法，框架在字段刷新完成后自动调用 `rebuild()`；通过 `get()` 或 `require()` 获取当前持有对象。

---

### 2.3 加密安全

**US-10 敏感配置加密存储**
作为运维人员，我希望将数据库密码、第三方密钥等敏感配置以密文形式存储在 Redis 中，即使 Redis 被未授权访问，攻击者也无法直接获取明文。

验收标准：采用 AES-256-CBC 加密，密文格式为 `v1:{Base64(IV)}:{Base64(CipherText)}`；每次加密随机生成 IV，相同明文产生不同密文；加密配置在 Redis 中的 `ConfigMeta.encrypted` 字段标记为 `true`。

**US-11 两级密钥保护**
作为运维人员，我希望加密密钥本身也受到保护，不直接以明文存储在 Redis 中，这样即使 Redis 数据泄露，攻击者也无法解密配置。

验收标准：采用 RootKey → CEK 两级密钥体系；RootKey 存储在本地文件系统（建议权限 400），CEK 由 RootKey 加密后存储在 Redis；实际配置值由 CEK 加密；RootKey 使用后立即在 `finally` 块中清零，不以 `String` 形式存储。CEK 的生成与初始化（`initIfAbsent`）由管理端负责，客户端 Starter 不执行任何 CEK 写操作，仅读取和解密 CEK，从而支持客户端 Redis 账号仅授予读权限。

**US-12 密钥轮换**
作为运维人员，我希望定期更换加密密钥，并且轮换过程不影响线上服务的正常解密，不需要停机维护。

验收标准：提供 `CekRotateTool` 命令行工具，自动完成新 CEK 生成、历史密文重加密、版本号提示更新全流程；轮换期间新旧版本 CEK 并存，最多兼容回退 2 个旧版本；滚动发布期间各实例均可正常解密。

> **工具位置**：独立安全工具模块 `niming-lite-config-center-security-tool`（工具类：`study.niming.lite.config.center.security.tool.CekRotateTool`）
> 
> **使用示例**：
> ```bash
> java -cp niming-lite-config-center-security-tool-*.jar:niming-lite-config-center-security-*.jar \
>   study.niming.lite.config.center.security.tool.CekRotateTool \
>   --root-key-path /secure/root.key \
>   --redis-host 127.0.0.1 \
>   --redis-port 6379 \
>   --namespace my-app \
>   --current-version 1
> ```

**US-13 命令行加密工具**
作为运维人员，我希望在不启动管理后台的情况下，也能通过命令行将明文加密为密文，便于在 CI/CD 流程或脚本中使用。

验收标准：提供 `ConfigEncryptTool` 命令行工具；明文通过环境变量传入，不在命令行参数中直接传值，防止进程列表泄露；输出密文字符串可直接写入 Redis。

> **工具位置**：独立安全工具模块 `niming-lite-config-center-security-tool`（工具类：`study.niming.lite.config.center.security.tool.ConfigEncryptTool`）
>
> **使用示例**：
> ```bash
> # 明文通过环境变量传入
> export CONFIG_PLAIN_VALUE="your-secret-value"
>
> java -cp niming-lite-config-center-security-tool-*.jar:niming-lite-config-center-security-*.jar \
>   study.niming.lite.config.center.security.tool.ConfigEncryptTool \
>   --root-key-path /secure/root.key \
>   --value-env CONFIG_PLAIN_VALUE \
>   --namespace my-app \
>   --cek-version 1
>
> # 使用完毕后清除环境变量
> unset CONFIG_PLAIN_VALUE
> ```

**US-14 根密钥生成**
作为运维人员，我希望有一个工具帮我生成符合安全要求的根密钥文件，不需要自己写脚本生成随机字节。

验收标准：提供 `RootKeyGenTool` 命令行工具，生成 32 字节随机根密钥文件，自动设置文件权限为 400。

> **工具位置**：独立安全工具模块 `niming-lite-config-center-security-tool`（工具类：`study.niming.lite.config.center.security.tool.RootKeyGenTool`）
>
> **使用示例**：
> ```bash
> java -cp niming-lite-config-center-security-tool-*.jar \
>   study.niming.lite.config.center.security.tool.RootKeyGenTool \
>   --output /secure/root.key
> ```
>
> **输出示例**：
> ```
> [OK] 根密钥已生成: /secure/root.key
> [INFO] 文件大小: 32 字节
> [INFO] 权限已设置为 400（仅所有者可读）
> [WARN] 请妥善保管此文件，不要提交到代码仓库！
> ```

---

### 2.4 高可用与降级

**US-15 Redis 不可用时服务不中断**
作为业务开发者，我希望 Redis 临时不可用时，业务服务仍能正常运行并使用上一次成功读取的配置，不因为配置中心故障而导致业务中断。

验收标准：Redis 成功读取配置后自动同步到本地 YAML 文件（`~/.niming-lite-config-center/cache/`）；Redis 不可用时自动降级到本地缓存；降级状态在健康检查端点中可见。

**US-16 Redis 恢复后自动切回**
作为业务开发者，我希望 Redis 恢复后配置中心能自动重新连接并切回主配置源，不需要重启服务。

验收标准：后台探活线程每 30 秒发起 PING 探测；Redis 恢复后自动标记可用并恢复正常读取流程；整个过程无需人工干预。

**US-17 自定义配置源扩展**
作为业务开发者，我希望在特殊场景下能接入自定义配置源（如 MySQL、Nacos），并控制其在加载链中的优先级。

验收标准：实现 `ConfigPersistent` 接口并声明为 Spring Bean 后自动注册到加载链；通过 `order()` 方法控制优先级（数值越小优先级越高）；本地 YAML 缓存的 `order` 为 100，自定义源可设置更小的值以提高优先级。

---

### 2.5 启动校验

**US-18 必填配置缺失时快速失败**
作为业务开发者，我希望应用在启动阶段就能发现配置缺失问题，而不是等到运行时某个功能被调用时才报错，这样能更早暴露问题、减少排查成本。

验收标准：启动时全量扫描所有 Bean 字段，对无默认值的 `@ConfigValue` 字段执行存在性校验；缺失时启动失败并列出所有缺失的 key；`@EagerValue` 必填配置在 `EnvironmentPostProcessor` 阶段即快速失败。

**US-19 Namespace 配置校验**
作为业务开发者，我希望忘记配置 namespace 时能立刻得到明确的错误提示，而不是启动成功后读取到错误的配置。

验收标准：`namespace` 为空或值为字符串 `"null"` 时，启动直接失败并给出明确错误提示。

---

### 2.6 可观测性

**US-20 健康检查**
作为业务开发者，我希望通过标准的 Spring Boot Actuator 健康端点就能查看配置中心的运行状态，方便接入监控系统。

验收标准：集成 Spring Boot Actuator，`/actuator/health` 端点暴露 Redis 连接状态、是否降级、上次同步时间、CEK 版本等信息；Redis 不可用时 `status` 为 `DEGRADED` 并附加降级原因。

**US-21 配置变更审计**
作为运维人员，我希望每次配置变更都有日志记录，包括变更来源、变更前后的值，这样出现问题时能快速追溯是哪次变更导致的。

验收标准：使用独立 Logger `niming.lite.config.center.audit`，可通过日志框架配置输出到独立文件；记录变更来源（Keyspace 通知 / 定时同步 / 启动加载）、key、变更前后值；加密配置的值显示为 `[REDACTED]`；只有值真正发生变化时才写入审计日志（JSON 类型通过 `JsonNode.equals` 做语义比较，消除字段顺序差异导致的误判）；配置值超过 200 字符时自动截断。

---

### 2.7 多环境隔离

**US-22 多环境配置隔离**
作为运维人员，我希望生产、预发、测试环境的配置互相隔离，不会因为误操作修改了错误环境的配置。

验收标准：不同环境使用同一 Redis 实例的不同 DB，DB 分配由管理端集中维护（写入 DB0 准入记录），客户端只需配置 `namespace` 和 `env`，无需配置 `redis-db`，Starter 启动时自动从 DB0 准入记录中按 `namespace + env` 查找 `assignedDb`；管理后台支持动态切换 `namespace` 和 `env`，切换后立即生效。

---

### 2.8 管理后台

**US-23 配置列表查看**
作为运维人员，我希望通过一个 Web 界面就能看到当前 namespace 下所有配置的完整信息，不需要登录服务器执行 redis-cli 命令。

验收标准：展示配置键、Value（加密配置显示密文原文）、数据类型、说明、版本号、加密状态；使用 `SCAN` 游标迭代获取配置列表，不阻塞 Redis 主线程；支持按配置键排序展示。

**US-24 配置增删改**
作为运维人员，我希望通过 Web 界面直接新增、编辑、删除配置项，不需要手动构建 JSON 写入 Redis。

验收标准：支持填写配置键、Value、数据类型（type）和说明（desc）；保存时自动构建 ConfigMeta 结构并写入 Redis；版本号每次保存自动递增；`type=JSON` 时保存前进行严格 JSON 语法校验，非法 JSON（包括含全角逗号等非标准字符）被拒绝并给出提示。

**US-25 加密配置管理**
作为运维人员，我希望在管理后台就能完成加密配置的写入和明文查看，不需要在命令行和界面之间来回切换。

验收标准：新增/编辑配置时勾选「自动加密」，保存时自动对 Value 加密后存储；加密配置行提供「查看明文」操作，弹窗中展示解密后的明文及密文原文，支持一键复制；内置加密工具卡片，输入明文即可生成密文，便于手动写入 Redis。

**US-26 应用自动注册**
作为业务开发者，我希望服务启动后自动向配置中心注册自身信息，这样运维人员无需手动维护应用列表，管理后台就能感知到哪些应用在使用配置中心，且历史下线记录也能保留以便管理后台更新配置。

验收标准：Starter 初始化完成后向 Redis 写入注册记录（不设置 TTL，永久保留），Redis key 格式为 `config-center:registry:{env}:{namespace}:{appName}:{instanceId}`，Value 包含 appName、instanceId、IP、env、namespace、online、lastHeartbeat、startTime；后台线程每 30 秒更新 lastHeartbeat（不设置 TTL）；服务正常下线时通过 JVM ShutdownHook 将 `online` 字段置为 `false`，记录保留不删除；服务异常宕机时记录永久保留，管理后台根据心跳时间判断离线；注册功能可通过 `niming.lite.config.center.registry.enabled=false` 单独关闭。若客户端 Redis 账号无写权限（ACL NOPERM 或 READONLY 错误），注册与心跳功能自动降级：连续 3 次心跳失败后停止心跳线程，不影响配置读取功能；可通过 `registry.enabled=false` 显式关闭以彻底避免写操作。

**US-27 应用感知与快速切换**
作为运维人员，我希望管理后台能展示所有应用（含历史离线应用），并通过在线/离线状态区分，切换 namespace/env 时直接从列表选择，不需要凭记忆手动输入，这样能减少误操作、提升效率。

验收标准：管理后台通过 `SCAN` 扫描 `config-center:registry:*` 前缀，展示所有应用列表（在线 + 离线），包含应用名、实例数、env、namespace、最近心跳时间、在线状态；在线判断规则：`online == true` 且 `lastHeartbeat` 距今 ≤ 90 秒；切换时从下拉列表选择目标 namespace/env，确认后立即生效，配置列表自动刷新；同一 namespace/env 下有多个实例时合并展示（去重），不重复列出；注册记录永久保留，不会自动消失，方便管理后台随时查看历史应用；切换仅影响管理后台当前会话，不影响业务服务的配置读取。

**US-28 配置批量复制**
作为运维人员，我希望能在管理后台多选配置项，一键将它们复制到指定的 DB / Namespace / Env 下，这样在新建环境或迁移配置时不需要逐条手动录入，大幅减少重复操作。

验收标准：配置列表支持多选（行级 checkbox + 表头全选）；选中后工具栏出现「复制到...」按钮；弹窗中填写目标 DB、Namespace、Env 及冲突策略（跳过/覆盖）；点击「开始复制」后逐条执行，返回每条的 copied / skipped / failed 状态及原因；复制成功后自动刷新左侧导航树；支持跨 DB 复制（源 DB 与目标 DB 可不同）；冲突策略默认为「跳过」，选择「覆盖」时目标已有记录版本号递增。

**US-29 DB0 系统保留库**
作为运维人员，我希望单机 Redis 的 DB0 被配置中心系统独占，业务应用无法在 DB0 读写配置，这样系统元数据（应用注册记录、准入白名单）与业务配置之间有明确的物理隔离，避免误操作污染系统数据。

验收标准：DB0 固定为系统保留库，存放应用注册记录（`config-center:registry:*`）和应用准入记录（`config-center:app:*`）；业务应用的 `envDbMapping` 默认值为 prod→1, staging→2, test→3，不使用 DB0；Starter 启动时若 `resolveRedisDb()` 结果为 0，直接抛出异常拒绝启动并给出明确提示；管理后台写操作接口（save/delete/encrypt）拒绝 `db=0` 的请求；`AppRegistryService` 的注册记录固定写入 DB0；管理后台 `/api/nav` 中注册记录固定从 DB0 读取。

**US-30 应用准入注册**
作为运维人员，我希望在管理后台为每个应用显式分配接入资质（namespace、DB、env、root.key），未经注册的应用无法启动接入配置中心，这样可以管控哪些应用有权使用配置中心，防止未授权接入。

验收标准：管理后台新增「应用管理」Tab，支持注册新应用（填写 `namespace`、`env`、分配 DB 编号、上传 `root.key` 文件、填写备注）；准入记录以 `config-center:app:{namespace}` 为 Redis key 存储在 DB0，Value 为 JSON 数组，每项包含 `env`、`assignedDb`、`status`（`active`/`disabled`）、`createdAt`、`remark`；同一 `namespace` 可注册多个 `env` 条目，每个 `env` 独立分配 DB；Starter 启动时在 `validateNamespace()` 之后新增 `validateAppRegistration()` 步骤，临时连接 DB0 查询准入记录，按 `namespace + env` 精确匹配，若不存在或 `status` 为 `disabled` 则启动失败并给出明确提示；准入校验失败时错误信息需包含 `namespace`/`env` 和联系管理员的提示；管理后台支持查看所有已注册应用列表、按 `env` 粒度禁用/启用应用（不删除配置）；管理端新增配置时，配置键输入框仅要求输入业务 key（下文统一称为 `shortKey`），`namespace` 对用户透明，保存时由前端自动补齐完整 Redis key（`namespace:shortKey`），后端再兼容 `shortKey` 与完整 Redis key 两种传法。

**US-31 应用名称唯一性校验**
作为运维人员，我希望同一 namespace 在同一 env 下不能被重复注册，这样可以避免因误操作导致多个应用共用同一套配置，产生配置污染或密钥冲突。

验收标准：管理后台注册应用时，后端校验 `config-center:app:{namespace}` 在 DB0 中是否已存在对应 env 的条目，若已存在且状态为 active，则拒绝注册并返回明确错误信息；允许同一 namespace 追加新的 env 条目（数组可扩展，但不能重复添加同一 env）；禁用状态的 env 条目不占用 namespace+env 的唯一性名额（即禁用后可重新注册同名 namespace+env）。

**US-32 应用注册文件上传模式**
作为运维人员，我希望在注册应用时可以直接上传 root.key 文件，而不是先用 Base64 编码再粘贴，这样操作更直观，也避免 Base64 转换出错。

验收标准：管理后台「应用管理」Tab 通过文件选择器上传 `root.key` 文件；后端 `POST /api/admin/app/register-upload`（multipart/form-data）接口接收 `namespace`、`env`、`assignedDb`、`rootKeyFile`（二进制文件）、`remark` 字段；文件字节直接写入 `{namespace-root-key-dir}/{namespace}-{env}-root.key`，不经过 Base64 中转；准入记录以 `env` 条目数组格式写入 DB0。

**US-33 管理端 env-db-mapping 配置**
作为运维人员，我希望管理端能正确识别各 DB 对应的环境，这样在查看或操作跨 DB 的加密配置时，管理端能自动找到正确的 root.key 文件，不需要手动指定 env。

验收标准：`ManagerProperties` 提供 `envDbMapping` 配置项（`Map<String, List<Integer>>`，一个 `env` 可对应多个 DB），默认值 prod→[1,2], staging→[3], test→[4,5], dev→[6]；可在 `application.yml` 中通过 `env-db-mapping` 覆盖；`ManagerProperties` 提供 `resolveEnvByDb(int db)` 方法，按 DB 编号反查 `env` 名称，找不到时返回全局 `env` 作为兜底；此配置项仅供管理端内部使用（注册应用时分配 DB、解密时反查 `env`），客户端 Starter 不读取此配置，而是直接从 DB0 准入记录中按 `namespace + env` 自动查找 `assignedDb`。

---

## 三、非功能需求

**NFR-01 零侵入**：通过 `spring.factories` 自动装配，业务方只需引入依赖，无需手动注册任何 Bean 或配置类。

**NFR-02 可禁用**：支持通过 `niming.lite.config.center.enabled=false` 完全禁用配置中心，不影响宿主工程正常启动，便于单元测试场景使用。

**NFR-03 独立 Redis 连接**：配置中心使用独立的 Redis 连接工厂（`configCenterRedisConnectionFactory`），与宿主工程的 Redis 连接完全隔离，互不干扰。

**NFR-04 密码安全**：Redis 密码通过 `char[]` 存储，建立连接后立即调用 `wipePassword()` 清零；根密钥使用后在 `finally` 块中调用 `Arrays.fill(key, (byte)0)` 清零，不以 `String` 形式存储，防止 JVM 字符串常量池泄露。

**NFR-05 刷新失败重试**：配置刷新失败时最多重试 3 次，采用指数退避（1s/2s/4s），重试在独立后台线程池中异步执行，不阻塞 Keyspace 监听线程。

**NFR-06 父子容器安全**：使用 `AtomicBoolean` 防止 `ContextRefreshedEvent` 在父子容器场景下被触发多次，导致重复初始化。

**NFR-07 兼容性**：支持 Java 8+，Spring Boot 2.x。

**NFR-08 Redis 连接模式**：支持单机/主从（standalone）和哨兵（sentinel）两种连接模式，通过 `redis-mode` 配置项切换，不支持 Cluster 模式。

---

## 四、约束与边界

配置存储后端固定为 Redis，不支持其他存储（可通过 `ConfigPersistent` 扩展接入自定义源）。加密算法固定为 AES-256-CBC，密文格式为 `v1:{Base64(IV)}:{Base64(CipherText)}`。根密钥文件必须为 32 字节，建议权限设置为 400。CEK 轮换期间最多兼容回退 2 个旧版本。定时同步和 Keyspace 监听为互补机制，建议同时启用。管理后台仅供内部运维使用，生产环境建议通过网络层（VPN/防火墙）限制访问，不要暴露到公网。Redis Value 统一存储为 `ConfigMeta` JSON 格式，推荐通过管理后台写入，直接用 redis-cli 写入时需自行构建完整 JSON。DB0 为系统保留库，业务配置从 DB1 开始分配，不可将业务 `env` 映射到 DB0。应用接入配置中心前必须由管理员在管理后台完成注册，未注册应用启动时将被硬拒绝。管理端写接口需兼容 `shortKey` 与完整 Redis key 两种传法：当请求体传入 `shortKey` 时，后端通过 `resolveFullConfigKey()` 结合 `namespace` 自动补全完整 Redis key；`env` 通过请求体或 DB 准入关系参与解析，但不要求用户手工写入到 key 中，从而保证 `namespace` 对界面用户保持透明。本项目不支持多实例并发写入场景，适合单实例或极少实例部署。
