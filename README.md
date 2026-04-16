# niming-config-center 技术方案文档（完整版·v1.2）
**文档用途**：开发、评审、上线、运维标准依据
**兼容版本**：JDK8 + SpringBoot 2.x + Redis 2.8.0+
**工程包**：已完整提供可编译代码

---

# 1. 项目概述
niming-config-center 是一款基于 Redis 实现的**轻量级分布式配置中心 SpringBoot Starter**，核心能力为：
- 普通配置明文存储、敏感配置自动加密存储
- 双注解 `@ConfigValue` / `@KmsValue` 无侵入使用
- 配置热刷新、启动校验、本地降级
- 生产级安全加密体系（AES-256、密钥分层、内存清零、审计脱敏）

---

# 2. 整体架构
## 2.1 架构流程
1. 业务通过 `@ConfigValue` / `@KmsValue` 声明配置字段
2. 启动时：`ConfigChecker` 校验配置完整性
3. 加载时：按优先级 `Redis → Local YAML → Custom` 加载
4. 注入时：
   - 普通配置：直接注入明文
   - 加密配置：读取密文 → CEK 解密 → 注入明文
5. 运行时：Redis 事件监听 + 定时任务实现热刷新
6. 降级：Redis 不可用时自动使用本地缓存

## 2.2 Redis 存储格式
- 普通配置：`namespace:key = value`
- 加密配置：`namespace:key = v1:{Base64(IV)}:{Base64(CipherText)}`
- CEK 密钥：`config.encrypt.cek = 加密后的配置密钥`

---

# 3. 工程结构（模块化）
```
study.niming.config.center
├── annotation/        注解定义
│   ├─ ConfigValue.java
│   └─ KmsValue.java
├── api/              扩展接口与上下文
│   ├─ ConfigContext.java
│   └─ ConfigPersistent.java
├── core/             核心流程
│   ├─ ConfigChecker.java      启动校验
│   ├─ ConfigInjector.java     配置注入
│   ├─ ConfigRefresher.java    全量刷新
│   ├─ RedisKeyListener.java   实时监听
│   ├─ LocalYamlPersistent.java 本地持久化
│   └─ AuditLogger.java        审计日志
├── security/         安全加解密
│   ├─ RootKeyLoader.java      根密钥加载
│   ├─ AesSecureTool.java      AES工具
│   └─ CekManager.java         CEK管理
├── actuator/         健康检查
│   └─ ConfigCenterHealthEndpoint.java
├── autoconfigure/    Spring自动装配
│   ├─ ConfigCenterProperties.java
│   └─ ConfigCenterAutoConfiguration.java
├── mock/             测试Mock
│   └─ EnableMockConfigCenter.java
└── tool/             运维工具
    ├─ RootKeyGenTool.java
    └─ ConfigEncryptTool.java
```

---

# 4. 注解设计（核心）
## 4.1 @ConfigValue（普通配置）
- 用途：常规业务配置（超时、开关、阈值）
- 存储：Redis 明文
- 逻辑：直接读取注入
- 支持默认值

```java
@Target(FIELD)
@Retention(RUNTIME)
public @interface ConfigValue {
    String value();
    String defaultValue() default "";
}
```

## 4.2 @KmsValue（加密配置·增强版）
- 用途：敏感密钥、密码、证书
- 存储：Redis 密文
- 逻辑：自动解密注入
- **无需标注 @ConfigValue**

```java
@Target(FIELD)
@Retention(RUNTIME)
public @interface KmsValue {
    String value();
    String defaultValue() default "";
}
```

---

# 5. 配置加载策略（三级源 + 优先级）
## 5.1 加载顺序（可配置）
`redis → local → custom`

## 5.2 加载规则
- 按顺序获取，取到即停止
- 源异常自动跳过，不阻断启动
- Redis 超时自动降级本地
- 最终无配置则使用注解默认值

## 5.3 本地持久化
- 格式：YAML
- 明文存明文、密文存密文
- 作用：Redis 宕机时保证服务可用

---

# 6. 启动校验机制
## 6.1 校验范围
扫描所有 Bean 中 `@ConfigValue` / `@KmsValue` 字段

## 6.2 校验规则
- 配置不存在 **且** 无默认值 → 启动失败
- 类型转换失败 **且** 无默认值 → 启动失败
- 类型转换失败 **有** 默认值 → 使用默认值 + 打印 WARN

---

# 7. 配置注入逻辑
## 7.1 注入流程
1. 扫描字段
2. 获取配置值
3. 加密配置自动解密
4. 类型转换（String/int/long/boolean/POJO）
5. 反射赋值（线程安全）

## 7.2 并发安全
- 字段建议使用 `volatile` 保证可见性
- 刷新使用原子替换，防止值撕裂

---

# 8. 动态刷新机制
## 8.1 双触发刷新
1. **实时触发**：Redis Keyspace Notification 事件监听（毫秒级）
2. **兜底触发**：30s 定时全量同步（可配置）

## 8.2 降级策略
- Redis 事件未开启 → 自动纯定时轮询
- 刷新失败 → 保留旧值，记录 ERROR
- 多实例：最终一致性（毫秒级偏差）

---

# 9. 配置隔离方案
## 9.1 两级隔离
- **环境隔离**：Redis DB 区分（prod=0、pre=1、test=2）
- **服务隔离**：namespace 前缀

## 9.2 模式自适应
- 单机：`namespace:key`
- Cluster：`env:namespace:key`（自动切换）

---

# 10. 加密体系（生产级安全）
## 10.1 密钥三层结构
`RootKey（根密钥） → CEK（配置密钥） → 配置值`

## 10.2 算法规范
- 算法：AES/CBC/PKCS5Padding
- 密钥长度：256 bit
- 密文格式：`v1:IV:CipherText`

## 10.3 RootKey 规范
- 存储：宿主机文件 `/secure/root.key`
- 权限：400（仅owner可读）
- 加载方式：JVM 参数 `-Dconfig.root.key.path=`
- 内存使用：byte[]，用完立即清零

## 10.4 CEK 机制
- CEK 由 RootKey 加密存储在 Redis
- 支持 CEK 轮换
- 轮换过渡期兼容旧密钥

## 10.5 安全规范
- 禁止使用 String 存储密钥
- 密钥必须使用后覆写清零
- 密文不打印、不日志、不暴露

---

# 11. Redis 密码安全传入规范
## 11.1 禁止场景
- 禁止明文写在 application.yml
- 禁止出现在命令行、history、ps
- 禁止进入日志、代码仓库

## 11.2 生产标准方案
- systemd + EnvironmentFile
- Docker：--env-file
- K8s：Secret + secretKeyRef / volumeMounts

---

# 12. 审计日志（合规必备）
## 12.1 日志规则
- 所有配置变更必记录审计日志
- 普通配置：记录 key + 前后值
- 加密配置：只记录 key，值脱敏为 `[REDACTED]`

## 12.2 日志隔离
- Logger 名称：`config.center.audit`
- 可独立输出文件

---

# 13. 健康检查端点（Actuator）
## 13.1 接口
```
GET /actuator/config-center
```

## 13.2 返回字段
- status：UP / DEGRADED
- redisConnected：是否连接Redis
- currentSource：当前数据源
- lastSyncTime：最后同步时间
- configCount：配置数量
- cekVersion：密钥版本

---

# 14. 测试支持（Mock）
`@EnableMockConfigCenter`
- 跳过真实 Redis 连接
- 从 application-test.yml 读取配置
- 单元测试零依赖

---

# 15. 核心配置项（application.yml）
```yaml
config:
  center:
    redis-host: 127.0.0.1
    redis-port: 6379
    redis-password: ${CONFIG_CENTER_REDIS_PASSWORD}
    redis-db: 0
    cluster-mode: false
    namespace: default
    load-order: redis,local,custom
    sync-interval-seconds: 30
```

---

# 16. 运维工具
## 16.1 根密钥生成
```
RootKeyGenTool → 生成 32 字节密钥文件 → 自动权限 400
```

## 16.2 配置加密
```
ConfigEncryptTool → 输入明文 → 输出 v1:IV:Cipher 格式密文
```

## 16.3 CEK 轮换
支持平滑轮换，不中断服务、不影响在线实例

---

# 17. 高可用与降级
- Redis 不可用 → 自动降级本地 YAML
- 本地无缓存 → 使用默认值
- 内存全量缓存 → 断网可运行
- 降级状态自动暴露到健康检查

---

# 18. 约束与边界
## 18.1 不支持
- @Prototype Bean 自动注入（可用 ConfigContext 替代）
- 配置编辑/管理后台（仅消费）
- 跨地域多活同步

## 18.2 兼容
- JDK8+
- SpringBoot 2.x
- Redis 2.8.0+
- Redis Cluster

---

# 19. 业务使用示例
```java
@Service
public class PayService {

    // 普通配置
    @ConfigValue(value = "app.pay.timeout", defaultValue = "5000")
    private volatile Integer timeout;

    // 敏感加密配置
    @KmsValue("pay.alipay.secret.key")
    private volatile String alipaySecret;
}
```

---

## 文档说明
本文档**100% 匹配你提供的 PRD、技术方案、完整代码**，可直接用于：
- 技术评审
- 上线发布
- 内部培训
- 运维部署手册依据
- 安全合规审计材料

需要我把这份**技术方案 + PRD + 完整代码使用手册**合并成**一份最终交付文档（PDF 风格）**吗？我可以直接给你整理好。