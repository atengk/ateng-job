# 核心概念与架构原理

> **场景痛点**：团队在协作与排查问题时，常因混用 `JobInfo`、`JobLog`、`Executor` 等历史别名产生语义歧义，或在未理解热冷分表与 DB-Wins 规则前误判“重启为什么没覆盖在线改过的 Cron”。

本页严格对齐仓库单一真源 [`CONTEXT.md`](https://github.com/atengk/ateng-job/blob/main/CONTEXT.md) 的 **19 个核心领域术语**，并解释 AtengJob 的分层架构、12 张核心表热冷分离持久化（`V001 → V002 → V003 → V004`，纯嵌入式零新增；独立服务端启用 `ACCESS_TOKEN` 或复合模式时按需附加专属单表 `SERVER_AUTH_V001`）与不可变执行状态机。

## 整体三层架构与四大插件接缝

<DocDiagram
  src="/images/diagrams/architecture-overview.svg"
  alt="AtengJob 三层物理依赖隔离与四大插件接缝架构图"
  caption="图 1：三层物理依赖隔离与四大插件接缝（M1 嵌入式内核 + M2/M3 跨库与 10 大官方插件 + 动态切片与轻量工作流 DAG 全量交付）"
/>

## 19 项核心领域术语表

| 规范术语 | 领域定义 | 建议规避词 |
| :--- | :--- | :--- |
| **`JobHandler`** | 业务代码中声明的可执行任务逻辑单元（如 `@AtengJob` 方法或纯 Java `JobHandler<P>`），启动期自动暴露元数据与入参契约。 | ~~Executor / Worker / TaskRunner / JobBean~~ |
| **`JobDefinition`** | 绑定至特定 `JobHandler` 的受管调度配置，承载触发计划、默认参数、启停状态与租户归属；首次发现自动建档，入库后 **DB-Wins**（数据库配置为真源）。 | ~~JobInfo / TaskConfig / ScheduleTemplate / CronJob~~ |
| **`JobExecution`** | 单次触发（周期计划、人工手动或业务同事务延迟入队）产生的**不可变运行实例**，独立记录入参快照、状态流转、租约心跳与执行日志流。 | ~~JobLog / TaskRun / ExecutionHistory / InstanceRecord~~ |
| **`TenantScope`** | 标识任务定义与执行实例的租户逻辑归属维度：单租户缺省域 `default`（零感知）、租户专属隔离域、以及平台级全局作用域 `global`；与 `WorkerGroup` 构成二维逻辑隔离（环境隔离由物理数据库/Schema 承担）。 | ~~Namespace / GroupId / OrgScope / AppGroup~~ |
| **`TransactionalEnqueue`** | 业务数据变更与一次性或延迟 `JobExecution` 创建在同一个关系数据库事务内原子提交的入队模式，根除双写不一致。 | ~~AsyncPush / DelayMessage / LocalMessageTable~~ |
| **`WorkerGroup`** | 共享同一组 `JobHandler` 代码集合的执行节点逻辑分组，防止节点误抢无本地实现的任务，也用于数据域权限隔离。 | ~~AppGroup / ExecutorCluster / JobNamespace / ServiceTag~~ |
| **`ExecutionLease`** | 节点认领 `JobExecution` 后持有的有期限独占执行权凭证，依托周期心跳续期、超时自动回收重派及随心跳透传的协作取消信号。 | ~~JobLock / WorkerLock / RunningToken / HeartbeatLock~~ |
| **`WorkerNode`** | 归属于某个 `WorkerGroup` 的运行进程实例，通过周期心跳登记在线存活状态，支撑节点观测与容量追踪。 | ~~ExecutorInstance / MachineNode / HostAgent / ServerInstance~~ |
| **`OverlappingPolicy`** | 前一次执行未进入终态而新一轮触发时刻到达时的并发裁决策略：`SKIP`、`QUEUE`、`CONCURRENT`、`CANCEL_PREVIOUS`。 | ~~ConcurrencyMode / ConflictStrategy / BlockStrategy~~ |
| **`MisfirePolicy`** | 因停机、过载或暂停恢复错过触发窗口时的漏跑补偿策略：`IGNORE` 与 `FIRE_ONCE`。 | ~~CatchupMode / MissedTriggerPolicy / CompensationStrategy~~ |
| **`ExclusionCalendar`** | 挂接于 `JobDefinition` 的业务排除时间规则集合（支持固定日期、精确区间、星期、每日跨午夜时段 4 类规则与 `global` 公共域只读复用，M2 已交付）。 | ~~HolidayRule / BlackoutWindow / CronFilter~~ |
| **`DefinitionRevision`** | 同事务 Append-Only 持久化记录 `JobDefinition` 受管配置变更（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`）的不可变审计快照，支持字段级 Diff 与乐观锁一键追加式回滚（M2 已交付）。 | ~~JobAuditLog / DefinitionHistory / ConfigChangeLog~~ |
| **`HttpJob`** | 内置受管零代码 HTTP 回调处理器（固定 `handlerName = "ateng.http"`，默认关闭），集成防 SSRF 四层护栏、`${ENV_VAR}` 内存密钥替换与 10 类确定性 JSONPath 断言（M2 已交付）。 | ~~HttpCallbackTask / WebhookJob / RestTask~~ |
| **`DynamicSharding`** | 由父 `JobExecution`（`SHARD_PARENT`）通过三阶段数据库集中 Pull 状态机（`SHARD_MAP` → `N × SHARD_TASK` → 可选 `SHARD_REDUCE`）动态拆分子分片供集群并发认领的批处理模式，支持流式汇聚与不可变续跑失败分片（M3 已交付，详见 [动态切片批处理](./dynamic-sharding.md)）。 | ~~MapReduceEngine / StaticShard / PartitionTask / SubJobBatch~~ |
| **`WorkflowDag`** | 面向多任务依赖编排的轻量无环有向图拓扑模型，由 `TASK`/`CONDITION`/`DELAY` 三类节点、并行汇聚与条件分支（`RULE_TREE` + 可选 `CEL` 沙箱）组成，支持上下文传递与失败节点断点续跑（M3 已交付，详见 [轻量工作流 DAG](./workflow-dag.md)）。 | ~~ApprovalFlow / BpmnProcess / PipelineScript / OrchestrationEngine~~ |
| **`WorkflowDefinition`** | 承载 `WorkflowDag` 及其触发计划、排除日历、并发防重叠策略与租户归属的一等受管工作流配置，可跨多个 `WorkerGroup` 编排已注册的 `JobDefinition`（M3 已交付）。 | ~~DagConfig / FlowTemplate / PipelineSpec / WorkflowJob~~ |
| **`WorkflowRevision`** | `WorkflowDefinition` 受管配置与拓扑每次人工或 API 变更产生的不可变 Append-Only 顺序快照记录，承载配置与 DAG 全量快照、`dagDiff` 与操作归因，支持追加式回滚（M3 已交付）。 | ~~WorkflowAuditLog / DagHistory / FlowVersion / WorkflowSnapshot~~ |
| **`WorkflowRun`** | 某条 `WorkflowDefinition` 单次触发或断点续跑产生的不可变运行实例，固化 `dag_snapshot_json`，独立记录全局入参、7 态节点快照、流转上下文与聚合终态，任务节点关联标准 `JobExecution`（M3 已交付）。 | ~~DagInstance / FlowExecution / PipelineRun / WorkflowInstance~~ |
| **`AccessToken`** | 仅属于独立服务端 `ateng-job-server` 的无用户托管访问凭据（`ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN`，独立迁移 `SERVER_AUTH_V001`，纯嵌入式业务库零新增），承载 `principalId`、6 项 `JobPermission` 子集、`allowedWorkerGroups`、有效期与吊销状态，库表仅持久化公开前缀与 `UNIQUE(token_hash)` SHA-256 哈希，不引入账号密码或 RBAC 角色体系（详见 [ADR-0014](https://github.com/atengk/ateng-job/blob/main/docs/adr/0014-server-managed-access-tokens-and-zero-user-boundary.md)）。 | ~~ApiKey / UserAccount / PersonalToken / AuthSecret~~ |

## 为什么不引入 `Namespace`？二维隔离模型与竞品概念对照

在分布式调度平台中，很多团队熟悉 `Namespace`（命名空间）概念，但在工程实践中 `Namespace` 往往同时混杂了**部署环境（dev/staging/prod）**、**业务微服务分组**和**多租户边界**三种完全不同的语义，容易导致开发/测试环境误共享生产库表、或业务在多套模型之间重复配置。

AtengJob 明确拒绝引入 `Namespace` 概念（详见 [ADR-0009](https://github.com/atengk/ateng-job/blob/main/docs/adr/0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md)），采用**三层清晰解耦的隔离边界**：

1. **物理环境隔离（dev / staging / prod）→ 物理数据库或独立 Schema**：不同环境的任务、锁与历史记录严禁混库，直接通过不同数据库实例或 DBA 独立 Schema 强隔离，天然杜绝测试环境误抢生产任务；
2. **租户与平台域隔离 → `TenantScope`**：在单库内按 `tenant_id` 划分逻辑归属——单租户系统零感知默认走 `default`，多租户 SaaS 按租户隔离，跨租户公共任务归属 `global`（受 `ateng-job:tenant:admin` 保护）；
3. **微服务代码边界与部门数据域 → `WorkerGroup`**：标识共享同一组 `JobHandler` 代码的执行节点分组（防止 A 服务误抢 B 服务的任务），并直接叠加 `JobPrincipal.allowedWorkerGroups` 实现零额外表的部门/业务线数据域权限隔离。

### 竞品隔离概念对照表

| 源框架与既有概念 | 常见用途 | 在 AtengJob 中的对应落点 | 迁移建议 |
| :--- | :--- | :--- | :--- |
| **PowerJob** `Namespace` / `AppInfo` | 隔离环境、隔离不同接入应用 | 环境 → **独立数据库/Schema**；不同业务应用 → **`WorkerGroup`** | 每个接入服务对应唯一 `ateng.job.worker-group`，禁止多环境共用一套表 |
| **SnailJob** `Namespace` + `GroupName` | `Namespace` 区分环境/租户，`GroupName` 区分执行组 | 环境 → **独立数据库/Schema**；租户 → **`TenantScope`**；`GroupName` → **`WorkerGroup`** | SaaS 租户用 `TenantScopeResolver` 映射，应用分组映射为 `WorkerGroup` |
| **XXL-JOB** `xxl_job_group`（执行器 `AppName`） | 按应用隔离执行器与任务列表 | **`WorkerGroup`**（默认继承 `ateng.job.worker-group`） | 将原 `xxl.job.executor.appname` 直接迁移为 `ateng.job.worker-group` |
| **Quartz** `schedulerName` / `jobGroup` | 区分调度集群与任务业务分组 | 集群/环境 → **独立数据库/Schema**；`jobGroup` → **`WorkerGroup`** 或 `definitionKey` 前缀 | 同一微服务多类业务任务可共享 `WorkerGroup`，用 `billing.reconcile` 命名区分 |

## DB-Wins 运行态真源语义

在 AtengJob 中，代码声明与运行态运维严格分层：

- **首次发现建档**：应用启动时扫描 `@AtengJob` 或手动注册的 `JobHandler`，若数据库中尚无对应 `(tenant_id, definition_key)`，则自动写入 `ateng_job_definition` 并推导 Draft 2020-12 JSON Schema；
- **重启不覆盖在线配置（DB-Wins）**：如果运维已经在控制台修改了 Cron 表达式、重试次数、并发策略或暂停了该任务，服务重启或发版**不会**用代码默认值覆盖数据库记录；
- **孤儿定义安全保留**：代码侧下线某处理器后，既有 `JobDefinition` 不会报错或丢失，而是在控制台高亮展示「处理器未注册」告警徽标，提示人工核查处理。

## 热冷物理分表与跨 8 库唯一性

<DocDiagram
  src="/images/diagrams/hot-cold-storage.svg"
  alt="AtengJob 热冷物理分表与高并发抢占架构图"
  caption="图 2：热冷分离与多版本演进表设计（V004）——调度抢占与心跳恒定扫描活跃集，V002 治理表、V003 四张工作流表、V004 节点观测列与 lease_owner 索引及外置 Loki / S3 / ES / ClickHouse 日志互不干扰"
/>

关键底层不变量（详见 [ADR-0008](https://github.com/atengk/ateng-job/blob/main/docs/adr/0008-storage-schema-clock-and-auth-invariants.md) 与 [ADR-0012](https://github.com/atengk/ateng-job/blob/main/docs/adr/0012-m3-dynamic-sharding-workflow-dag-and-v003-storage-contracts.md)）：

- **双表热冷分离与 12 核心表全景**：`ateng_job_execution_active` 仅存 `PENDING` / `RUNNING` 活跃行，进入终态时同事务 `DELETE` 并归档更新冷表 `ateng_job_execution`；在 M1 6 张核心表基础上，M2 增量新增 `ateng_job_calendar` / `ateng_job_definition_revision`，M3 增量新增 `ateng_job_workflow` / `ateng_job_workflow_revision` / `ateng_job_workflow_run` / `ateng_job_workflow_node_run` 共 **12 张核心表**（纯嵌入式业务库严格零新增；仅独立 `ateng-job-server` 启用 `ACCESS_TOKEN` 模式时按需附加 1 张无用户 `ateng_job_access_token` 表，通过独立迁移 `SERVER_AUTH_V001` 维护）；
- **跨 8 库单列 `active_biz_key_hash` 唯一键**：对长度定界的 `(tenant_id, definition_key, biz_key)` 计算 SHA-256 十六进制存入可空单列 `UNIQUE` 索引；无 `bizKey` 时置 `NULL`，彻底规避 Oracle 与达梦 DM8 对复合唯一索引含 `NULL` 判重的生产陷阱；
- **统一物理数据类型**：主键统一采用时间有序 **UUIDv7（`VARCHAR(36)`）**，时间统一 **UTC 毫秒（`BIGINT`）**，布尔统一 **`SMALLINT`（`0`/`1`）**，杜绝跨库时区漂移与机器号分配难题；
- **数据库校准时钟（`DatabaseSyncedClock`）与原子配额（`running_count`）**：多副本默认每 60 秒校准 DB 时间偏移（带连续 3 次跳变保护），并在定义行维护原子 `running_count` 杜绝并发超发。

## 6 态不可变 `JobExecution` 状态机

所有触发最终收敛为 6 态执行记录：**活跃态**（`PENDING`、`RUNNING`）与**终态**（`SUCCEEDED`、`FAILED`、`CANCELLED`、`DISCARDED`）。终态记录不可变——**人工重跑绝不会覆写历史结果，而是派生一条全新的 `JobExecution`（新 `execution_id`）**：

<DocDiagram
  src="/images/diagrams/execution-state-machine.svg"
  alt="AtengJob 6 态不可变 JobExecution 状态机流程图"
  caption="图 3：6 态不可变执行状态机——2 个活跃态驻留热表，4 个终态同事务删除热表并永久定格冷表，人工重跑派生新实例"
/>

## M1 → M2 → M3 插件化演进路线

| 阶段 | 核心里程碑 | 是否改造业务代码 / 重构内核 |
| :--- | :--- | :--- |
| **M1（已交付 `0.1.0`）** | 嵌入式核心闭环、React 19 控制台、免登 `iframe`、`ateng-job-server` 多形态发行物与 8 库方言 | 首发基线（6 张表 `V001`） |
| **M2（已交付 `0.2.0`）** | `HttpPullTransport` 跨库微服务 Worker、`Lettuce` Redis 无状态唤醒、`Loki 3.0+` / `S3` 日志插件、旁路 MQ/Webhook 事件、`BROADCAST` 父子广播、`ExclusionCalendar`、`DefinitionRevision` 审计回滚与零代码 `HttpJob` | **零内核重构、零表推倒、零业务 `JobHandler` 改造**（8 张表 `V002`） |
| **M3（`0.3.0`）** | 数据库集中状态机驱动 `DynamicSharding` 动态切片与失败分片续跑、`WorkflowDag` 轻量 JSON 编排与断点续跑（`@xyflow/react` 按需懒加载）、纯 JDK ES/OpenSearch 与 ClickHouse 跨执行全文日志检索、`cel-java` 沙箱表达式插件，以及独立 `ateng-job-server` 无用户托管 `AccessToken`（`ACCESS_TOKEN` 模式） | **零破坏纯增量 `V003`（12 张核心表；独立态按需可选 `SERVER_AUTH_V001` 单表），全量复用 M1 预留列与四大接缝** |
| **GA（`1.0.0`）** | 冻结 M1–M3 全能力与生产加固基线（`HttpJob` 环境变量白名单与纵深注入防护、双 Starter `ateng.job.mode` 原生切换、独立服务端五态复合鉴权 `TRUSTED_HEADER_OR_ACCESS_TOKEN`、Spring Boot 3.3–3.5.x 全兼容），确立 `1.x` 白名单语义化版本兼容契约 | **零 DDL 变更（保持 `V003` + 可选 `SERVER_AUTH_V001`），详见 [版本兼容性与支持策略](../reference/compatibility-and-support.md)** |
| **当前稳定（`1.1.0` / `V004`）** | 默认 `node-id` 端口防撞派生、离线 `WorkerNode` 原因区分（`GRACEFUL_SHUTDOWN` / `HEARTBEAT_TIMEOUT`）与进程元数据观测、离线节点 1h 默认清扫与控制台一键清理、全局 `WorkerGroup` 视角与 `Cmd/Ctrl+K` 命令面板、任务原地三 Tab 详情抽屉（详见 [ADR-0016](https://github.com/atengk/ateng-job/blob/main/docs/adr/0016-console-ux-worker-node-lifecycle-and-v004-observability.md)） | **纯增量 `V004`（保持 12 张核心表不变，仅追加节点观测列与 `lease_owner` 索引），向后兼容滚动升级** |
