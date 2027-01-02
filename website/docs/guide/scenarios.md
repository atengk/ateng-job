# 典型业务场景与选型矩阵

> **场景痛点**：任务调度在不同团队与业务线中的诉求差异很大——有的只需要单服务内嵌替代 `@Scheduled`，有的要做电商订单同事务延迟关单，有的要为数百个 SaaS 商户动态建定时任务，还有的要在跨库微服务零 DB 隔离、海量动态切片批处理、跨微服务条件工作流编排、ES/ClickHouse 全局日志检索与信创合规下投产。本页将 AtengJob M1 + M2 + M3 全部已落地能力按 **14 大典型真实场景** 拆解，帮你一页找准最佳实践组合。

## 14 大业务场景速配矩阵

| 业务场景 | 推荐部署形态与角色开关 | 核心使用能力 | 推荐配置模板与专题 |
| :--- | :--- | :--- | :--- |
| **1. 单体 / 中小型业务替代 `@Scheduled` + ShedLock** | 嵌入式全能节点（`scheduler=true`, `worker=true`, `console=true`） | `@AtengJob`、DB-Wins、默认 `SKIP` 防重叠、单 Jar 控制台 | [场景模板 1/2](../reference/configuration.md#场景-2-生产嵌入式多副本集群-推荐) · [从 `@Scheduled` 迁移](../migration/from-scheduled.md) |
| **2. 电商 / 支付订单超时自动关单（延迟任务）** | 嵌入式共享业务库 + Spring `@Transactional` | `TransactionalEnqueue`、活跃态 `bizKey` 幂等/改期/取消、Savepoint 局部回滚 | [动态管控与同事务延迟](./handlers-and-enqueue.md) |
| **3. SaaS 多商户 / 动态规则自定义定时报表** | 嵌入式多租户 + `TenantScopeResolver` | `JobClient` 动态 CRUD / `saveOrUpdateDefinition` / 乐观锁 / Cron 预演、`DefinitionSource.API` | [动态管控与同事务延迟](./handlers-and-enqueue.md) · [多租户鉴权](./host-integration.md) |
| **4. 多数据源宿主（业务库与调度库分离或精准绑定）** | 嵌入式 + 专用 `atengJobDataSource` Bean | `atengJobDataSource` 优先绑定、`auto-migrate=false`、独立 Schema | [场景模板 3](../reference/configuration.md#场景-3-多数据源宿主与独立-schema-隔离) · [多库与 DBA 运维](./databases-and-dba.md) |
| **5. 多副本业务微服务高可用 + 宕机自动接管** | 嵌入式 P2P 集群（多副本同库 Active-Active） | `SKIP LOCKED` / ANSI CAS、`ExecutionLease` 续期、`failoverMaxRetries`、`WorkerNode` 心跳 | [嵌入式多副本集群](../deploy/embedded-cluster.md) · [并发与自愈](./resilience-and-concurrency.md) |
| **6. 运维集中控制面 + 同库纯执行器解耦** | 独立 `ateng-job-server`（`worker=false`）+ 业务服务（`scheduler=false, console=false, worker=true`） | 共享同库分工、独立态 `ACCESS_TOKEN` 分级签发与 0 秒吊销或 SSO 网关 `TRUSTED_HEADER`、多副本 Helm/Docker | [场景模板 4/5](../reference/configuration.md#场景-4-独立-ateng-job-server-access-token-推荐) · [部署总览](../deploy/index.md) |
| **7. 跨库微服务零 DB 集中调度与防火墙穿透** | 双副本 `ateng-job-server` + `ateng-job-worker-spring-boot-starter` | 单向出站 HTTP 长轮询、零 `DataSource`/零入站端口、`HMAC_SHA256` 按组鉴权、远程 `HttpJobClient` | [场景模板 7](../reference/configuration.md#场景-7-跨库云原生分布式集群-云原生插件组合-独立中心-零-db-微服务) · [零 DB 跨库执行器](./remote-worker.md) |
| **8. 高频亚 20ms 唤醒、海量日志降载与全局全文检索** | `ateng-job-server` 或嵌入式按需开启官方云原生插件 | Redis 无状态唤醒、Loki 3.0+ / S3 冷归档 / ES 8-9 与 OpenSearch / ClickHouse 全局检索（四日志互斥）、4 类旁路事件 | [官方云原生插件](./cloud-native-plugins.md) · [公开性能基准](../reference/benchmarks.md) |
| **9. 缓存广播、节假日跳过、审计回滚与零代码 HTTP** | 全形态开箱内置（`V002`） | `BROADCAST` 父子广播、`ExclusionCalendar` 4 类规则、`DefinitionRevision` Diff 回滚、`HttpJob` 防 SSRF 与 10 类 JSONPath 断言 | [广播、日历、审计与 `HttpJob`](./m2-governance-features.md) |
| **10. 把调度台免登无缝嵌入现有企业后台门户** | 嵌入式或独立控制面 + `@atengk/job-embed` | 8 消息安全握手、内存态 Token 静默续期、`sidebar: 'hidden'` 隐藏双侧栏、`setToken(..., tenantId)` 原子切租户 | [宿主权限与多租户](./host-integration.md) · [免登 `iframe` 与 SDK](./embed-sdk.md) |
| **11. 纯 Java 批处理 CLI / 非 Spring 框架（Vert.x / Javalin 等）** | 仅引 `ateng-job-engine` + `ateng-job-storage-jdbc`（或 `ateng-job-transport-http`） | `JobEngine.builder()`、`ThreadBoundConnectionProvider`、`DatabaseSyncedClock`、虚拟线程 | [纯 Java 零 Spring 嵌入](./pure-java.md) |
| **12. 国产信创数据库 + DBA 零 DDL 审批生产规范** | 嵌入式或 `ateng-job-server` + `-Dloader.path=./drivers` | 达梦 DM8 / 人大金仓 / Oracle / `ansi` / `SqlDialectProvider` SPI、`export-ddl.sh`、`verify-xinchuang.sh`（六阶段 `V001..V004`） | [多库方言、扩展与 DBA 运维](./databases-and-dba.md) |
| **13. 日终百万级账单/对账动态切片与失败片续跑** | 嵌入式多副本或跨库零 DB 集群（`V003` 开箱可用） | `ShardingJobHandler` 三阶段 Pull、`shardMaxConcurrency` 公平配额、流式 `ShardReduceContext`、一键「续跑失败分片」 | [动态切片批处理](./dynamic-sharding.md) · [M3 编排集群实战](../deploy/m3-orchestration.md) |
| **14. 跨微服务多步条件编排与零重算断点续跑** | 嵌入式或独立中心 + 零 DB 微服务（按需开 `CEL`） | `WorkflowDag`（`TASK`/`CONDITION`/`DELAY`）、零反射 `RULE_TREE` + `CEL` 沙箱、`ALL_ACTIVE_SUCCESS` 菱形汇聚与断点续跑 | [轻量工作流 DAG](./workflow-dag.md) · [M3 编排集群实战](../deploy/m3-orchestration.md) |

---

## 高频组合场景实战拆解

### 电商订单 30 分钟未支付自动关单（含改期与支付后撤单）

**核心痛点**：订单写库后发 MQ 延迟消息容易因网络闪断导致双写不一致；用户提前支付或申请延期时需要安全撤销或顺延原延迟任务。

**推荐落地方案**：
1. 在订单服务的 `@Transactional` 下单方法中，直接调用 `jobClient.enqueue(...)` 并指定唯一 `bizKey = "order-close-" + orderId` 与 `BizKeyConflictPolicy.IGNORE_EXISTING`，确保订单行与热冷任务表**同提交、同回滚**；
2. 用户申请延长支付期限时，以相同 `bizKey` + `BizKeyConflictPolicy.RESCHEDULE_IF_PENDING` 原地顺延计划执行时刻（若已进入 `RUNNING` 则显式抛出 `ExecutionAlreadyRunningException`）；
3. 支付回调成功落库的同时，在同事务中调用 `jobClient.cancelByBizKey("order-timeout-close", "order-close-" + orderId)` 原子撤销未执行的延迟任务。

详见：[动态管控与同事务延迟](./handlers-and-enqueue.md)。

### SaaS 多租户平台按商家自定义结算周期

**核心痛点**：每个入驻商户的结算 Cron、入参和启停时间由运营后台在运行期动态维护，且 A 租户绝不能看到或误操作 B 租户的任务。

**推荐落地方案**：
1. 在业务代码中编写通用处理逻辑 `@AtengJob(name = "merchant-settlement", enabled = false)` 作为执行器模板，不把各商户 Cron 写死在代码里；
2. 商家开通/修改结算规则时，业务代码先调 `jobClient.previewCron(cron, ZoneId.of("Asia/Shanghai"), 5)` 预演校验，再调用 `jobClient.saveOrUpdateDefinition(...)` 传入各自 `tenantId`、`workerGroup` 与 `defaultParams`（落库来源标记为 `DefinitionSource.API`，重启严格遵循 DB-Wins 不被覆盖）；
3. 控制面注册 `TenantScopeResolver` 与 `AtengJobAuthProvider`，普通商户运营仅能读写自身租户任务，平台超管凭 `ateng-job:tenant:admin` 切换租户或管理 `global` 公共任务。

详见：[动态管控与同事务延迟](./handlers-and-enqueue.md) · [宿主权限与多租户](./host-integration.md)。

### 中大型企业统一管理后台免登嵌入（无双侧栏、无本地存储泄露）

**核心痛点**：企业已有 Vue/React 统一运营门户和 Sa-Token/Spring Security 权限中心，不接受维护第二套账号密码，也不接受把调度控制台嵌进去后出现“左右两层菜单栏”或把 JWT 写进 `localStorage`。

**推荐落地方案**：
1. 后端通过 Spring Security `authority-mappings` 零代码桥接，或注册 `AtengJobAuthProvider`（适配 Sa-Token / Shiro / 自研 JWT），将既有角色映射为 6 项权限原子与 `allowedWorkerGroups` 部门数据域；
2. 后端在 `ateng.job.console.frame-ancestors` 中配置宿主门户精确起源白名单（如 `https://portal.example.com`），并关闭 Spring Security 默认 `X-Frame-Options: DENY`；
3. 宿主前端安装 `@atengk/job-embed`（或直接引入 `/ateng-job/embed-sdk.js`），挂载时传入 `sidebar: 'hidden'` 由宿主左侧菜单接管导航（调用 `bridge.navigate('/definitions')`），并通过 `getAccessToken` 与 `setToken(token, expiresAt, tenantId)` 全部在内存闭包中完成令牌续期与租户原子切换。

详见：[免登 `iframe` 与 `@atengk/job-embed` SDK](./embed-sdk.md)。

### 高吞吐 I/O 密集任务与全链路可观测生产架构

**核心痛点**：大量调用外部 HTTP/RPC 接口的定时任务容易打满平台线程池；任务延迟、失败暴增、业务 Service 内普通 SLF4J 日志无法在控制台看到，且无法串联上游 HTTP 请求的 Trace ID。

**推荐落地方案**：
1. JDK 21/25 环境开启 `ateng.job.virtual-threads: true`，合理配置 `ateng.job.worker.max-concurrency`（`Semaphore` 并发背压）与数据库连接池大小；
2. PostgreSQL 直连或 Session Pooling 场景下开启 `ateng.job.wakeup.postgres-listen-enabled: true` 降低触发延迟与空轮询 DB 压力；
3. 按需开启 `ateng.job.log.mdc-bridge-enabled: true` 自动把业务 Service 内的普通 `log.info/error` 汇聚至控制台 SSE 实时终端（内置防回环护栏，与默认 `mirror-to-slf4j: true` 共存零双打）；
4. 接入 Prometheus 抓取 `ateng.job.*` 9 项内置指标，依赖 `micrometer-tracing` 或 SLF4J MDC 自动完成 W3C `traceparent` 跨节点透传，并注册自定义 `ExecutionEventSink` Bean 接收三阶防风暴 `ALERT_TRIGGERED` / `ALERT_RECOVERED` 推送飞书/钉钉/企微。

详见：[可观测性、双通道日志与告警 SPI](./observability-and-alerts.md) · [场景模板 6](../reference/configuration.md#场景-6-高并发虚拟线程与全链路可观测调优-jdk-21-25)。

### 强合规金融/政企信创环境（DBA 审批建表 + 零 DDL + 自定义库）

**核心痛点**：目标库为达梦 DM8、人大金仓、Oracle、OceanBase、TiDB 或 SQL Server；生产 DBA 要求独立 Schema、提前审批全部建表 SQL、运行账号严禁持有 `CREATE`/`ALTER`/`DROP` 权限。

**推荐落地方案**：
1. 关闭 `ateng.job.schema.auto-migrate: false`，使用 `bash scripts/export-ddl.sh --dialect <方言名> --out ./ddl` 导出带 64 位 SHA-256 校验账本的幂等 SQL 交 DBA 审批执行；
2. 内置 8 库之外的协议兼容库通过 `ateng.job.storage.dialect` 显式映射（`mysql`/`postgresql`/`oracle`/`ansi`），差异较大的专有库继承 `AbstractAnsiSqlDialect` 并实现 `SqlDialectProvider` SPI 打包放入外置 `./drivers` 目录；
3. 上线前使用 `bash scripts/verify-xinchuang.sh` 六阶段剧本验证 `V001 → V002 → V003 → V004` 平滑升级与幂等重入、双空 `bizKey`、并发 CAS 抢占、`SAVEPOINT` 局部回滚及 12 表直建一致性。

详见：[多库方言、扩展与 DBA 运维](./databases-and-dba.md)。
