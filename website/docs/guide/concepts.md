# 核心概念与架构原理

> **场景痛点**：团队在协作与排查问题时，常因混用 `JobInfo`、`JobLog`、`Executor` 等历史别名产生语义歧义，或在未理解热冷分表与 DB-Wins 规则前误判“重启为什么没覆盖在线改过的 Cron”。

本页严格对齐仓库单一真源 [`CONTEXT.md`](https://github.com/atengk/ateng-job/blob/main/CONTEXT.md) 的 **13 个核心领域术语**，并解释 `ateng-job` 的分层架构、热冷分离持久化与不可变执行状态机。

## 整体三层架构与四大插件接缝

<DocDiagram
  src="/images/diagrams/architecture-overview.svg"
  alt="ateng-job 三层物理依赖隔离与四大插件接缝架构图"
  caption="图 1：三层物理依赖隔离与四大插件接缝（M1 首发闭环 → M2 插件化分布式中心 → M3 高阶编排）"
/>

## 13 项核心领域术语表

| 规范术语 | 领域定义 | 建议规避词 |
| :--- | :--- | :--- |
| **`JobHandler`** | 业务代码中声明的可执行任务逻辑单元（如 `@AtengJob` 方法或纯 Java `JobHandler<P>`），启动期自动暴露元数据与入参契约。 | ~~Executor / Worker / TaskRunner / JobBean~~ |
| **`JobDefinition`** | 绑定至特定 `JobHandler` 的受管调度配置，承载触发计划、默认参数、启停状态与租户归属；首次发现自动建档，入库后 **DB-Wins**（数据库配置为真源）。 | ~~JobInfo / TaskConfig / ScheduleTemplate / CronJob~~ |
| **`JobExecution`** | 单次触发（周期计划、人工手动或业务同事务延迟入队）产生的**不可变运行实例**，独立记录入参快照、状态流转、租约心跳与执行日志流。 | ~~JobLog / TaskRun / ExecutionHistory / InstanceRecord~~ |
| **`TenantScope`** | 标识任务定义与执行实例的隔离归属维度：单租户缺省域 `default`（零感知）、租户专属隔离域、以及平台级全局作用域 `global`。 | ~~Namespace / GroupId / OrgScope / AppGroup~~ |
| **`TransactionalEnqueue`** | 业务数据变更与一次性或延迟 `JobExecution` 创建在同一个关系数据库事务内原子提交的入队模式，根除双写不一致。 | ~~AsyncPush / DelayMessage / LocalMessageTable~~ |
| **`WorkerGroup`** | 共享同一组 `JobHandler` 代码集合的执行节点逻辑分组，防止节点误抢无本地实现的任务，也用于数据域权限隔离。 | ~~AppGroup / ExecutorCluster / JobNamespace / ServiceTag~~ |
| **`ExecutionLease`** | 节点认领 `JobExecution` 后持有的有期限独占执行权凭证，依托周期心跳续期、超时自动回收重派及随心跳透传的协作取消信号。 | ~~JobLock / WorkerLock / RunningToken / HeartbeatLock~~ |
| **`WorkerNode`** | 归属于某个 `WorkerGroup` 的运行进程实例，通过周期心跳登记在线存活状态，支撑节点观测与容量追踪。 | ~~ExecutorInstance / MachineNode / HostAgent / ServerInstance~~ |
| **`OverlappingPolicy`** | 前一次执行未进入终态而新一轮触发时刻到达时的并发裁决策略：`SKIP`、`QUEUE`、`CONCURRENT`、`CANCEL_PREVIOUS`。 | ~~ConcurrencyMode / ConflictStrategy / BlockStrategy~~ |
| **`MisfirePolicy`** | 因停机、过载或暂停恢复错过触发窗口时的漏跑补偿策略：`IGNORE` 与 `FIRE_ONCE`。 | ~~CatchupMode / MissedTriggerPolicy / CompensationStrategy~~ |
| **`ExclusionCalendar`** | 挂接于 `JobDefinition` 的业务排除时间规则集合（如法定节假日与维护窗口；M1 已预留 `calendar_key` 列，M2 交付）。 | ~~HolidayRule / BlackoutWindow / CronFilter~~ |
| **`DynamicSharding`** | 由父 `JobExecution` 动态拆分子分片供集群并发认领的批处理模式（M1 已预留父子关联列，M3 交付）。 | ~~MapReduceEngine / StaticShard / PartitionTask~~ |
| **`WorkflowDag`** | 面向多任务依赖编排的轻量无环有向图定义（M3 交付，前端按需懒加载 `@xyflow/react`）。 | ~~ApprovalFlow / BpmnProcess / PipelineScript~~ |

## DB-Wins 运行态真源语义

在 `ateng-job` 中，代码声明与运行态运维严格分层：

- **首次发现建档**：应用启动时扫描 `@AtengJob` 或手动注册的 `JobHandler`，若数据库中尚无对应 `(tenant_id, definition_key)`，则自动写入 `ateng_job_definition` 并推导 Draft 2020-12 JSON Schema；
- **重启不覆盖在线配置（DB-Wins）**：如果运维已经在控制台修改了 Cron 表达式、重试次数、并发策略或暂停了该任务，服务重启或发版**不会**用代码默认值覆盖数据库记录；
- **孤儿定义安全保留**：代码侧下线某处理器后，既有 `JobDefinition` 不会报错或丢失，而是在控制台高亮展示「处理器未注册」告警徽标，提示人工核查处理。

## 热冷物理分表与跨 8 库唯一性

<DocDiagram
  src="/images/diagrams/hot-cold-storage.svg"
  alt="ateng-job 热冷物理分表与高并发抢占架构图"
  caption="图 2：6 张核心表热冷分离设计——调度抢占与心跳恒定扫描活跃集，免疫千万级历史数据膨胀"
/>

关键底层不变量（详见 [ADR-0008](https://github.com/atengk/ateng-job/blob/main/docs/adr/0008-storage-schema-clock-and-auth-invariants.md)）：

- **双表热冷分离**：`ateng_job_execution_active` 仅存 `PENDING` / `RUNNING` 活跃行，进入终态时同事务 `DELETE` 并归档更新冷表 `ateng_job_execution`；
- **跨 8 库单列 `active_biz_key_hash` 唯一键**：对长度定界的 `(tenant_id, definition_key, biz_key)` 计算 SHA-256 十六进制存入可空单列 `UNIQUE` 索引；无 `bizKey` 时置 `NULL`，彻底规避 Oracle 与达梦 DM8 对复合唯一索引含 `NULL` 判重的生产陷阱；
- **统一物理数据类型**：主键统一采用时间有序 **UUIDv7（`VARCHAR(36)`）**，时间统一 **UTC 毫秒（`BIGINT`）**，布尔统一 **`SMALLINT`（`0`/`1`）**，杜绝跨库时区漂移与机器号分配难题；
- **数据库校准时钟（`DatabaseSyncedClock`）与原子配额（`running_count`）**：多副本默认每 60 秒校准 DB 时间偏移（带连续 3 次跳变保护），并在定义行维护原子 `running_count` 杜绝并发超发。

## 6 态不可变 `JobExecution` 状态机

所有触发最终收敛为 6 态执行记录：**活跃态**（`PENDING`、`RUNNING`）与**终态**（`SUCCEEDED`、`FAILED`、`CANCELLED`、`DISCARDED`）。终态记录不可变——**人工重跑绝不会覆写历史结果，而是派生一条全新的 `JobExecution`（新 `execution_id`）**：

```mermaid
stateDiagram-v2
    [*] --> PENDING: 周期触发 / 手动触发 / ONE_SHOT 入队
    [*] --> DISCARDED: SKIP 策略 / QUEUE 超上限（仅落冷表）

    PENDING --> RUNNING: 节点抢占成功 & 签发 ExecutionLease
    PENDING --> CANCELLED: 人工取消 / cancelByBizKey / CANCEL_PREVIOUS

    RUNNING --> SUCCEEDED: 执行返回 ok（清零失败计数并触发恢复告警）
    RUNNING --> PENDING: 业务异常退避重试（attempt+1）或租约过期 Failover
    RUNNING --> FAILED: 达 maxRetries 上限 / 致命异常短路 / 硬超时强终
    RUNNING --> CANCELLED: 协作式取消确认（context.isCancelled()）

    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    DISCARDED --> [*]

    note right of FAILED
      人工重跑不会原地修改旧行
      而是派生全新 execution_id（trigger_source=MANUAL）
    end note
```

## M1 → M2 → M3 插件化演进路线

| 阶段 | 核心里程碑 | 是否改造业务代码 / 重构内核 |
| :--- | :--- | :--- |
| **M1（当前）** | 嵌入式核心闭环、React 19 控制台、免登 `iframe`、`ateng-job-server` 多形态发行物与 8 库方言 | 首发基线 |
| **M2** | `HttpPullTransport` 跨库微服务 Worker、`Lettuce` Redis 无状态唤醒、`Loki 3.0+` / `S3` 日志插件、旁路 MQ/Webhook 事件、广播模式、排除日历、`HttpJob` 与配置变更审计 | **零内核重构、零表推倒、零业务 `JobHandler` 改造** |
| **M3** | 数据库集中式状态机驱动 `DynamicSharding` 动态切片、`WorkflowDag` 轻量 JSON 编排（`@xyflow/react` 懒加载）、ES/OpenSearch 与可选 `cel-java` 扩展 | 复用 M1 预埋 `parent_execution_id` / `root_execution_id` / `target_node_id` / `calendar_key` |
