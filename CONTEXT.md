# ateng-job

`ateng-job` 是一款嵌入式极简起步、插件化云原生升维的现代 Java 任务调度与轻量编排平台，默认仅需单个关系数据库即可无感融入三方业务系统（共用宿主鉴权、多租户与管理界面），内置动态切片与轻量工作流 DAG 编排，并可经四大一等插件接缝平滑演进为跨库分布式调度中心，填补无 UI 轻量嵌入库与重型独立调度中心之间的生态断层。

## Language

**JobHandler**:
业务代码中声明的可执行任务逻辑单元，由代码本身作为唯一真源并在启动期自动暴露元数据与入参契约。
_Avoid_: Executor, Worker, TaskRunner, JobBean

**JobDefinition**:
绑定至特定 `JobHandler`（或内置无代码执行器）的一条受管调度配置，承载触发计划、默认参数、启停状态与租户归属；首次发现时自动建档，入库后以持久化运行态配置作为真源。
_Avoid_: JobInfo, TaskConfig, ScheduleTemplate, CronJob

**JobExecution**:
单次触发（周期计划、人工手动或业务同事务延迟入队）产生的不可变运行实例，独立记录入参快照、状态流转、租约心跳与执行日志流，与 `JobDefinition` 严格解耦。
_Avoid_: JobLog, TaskRun, ExecutionHistory, InstanceRecord

**TenantScope**:
标识任务定义与执行实例在宿主系统中的租户隔离维度，支持单租户缺省域（`default`，零配置感知）、租户专属隔离域及平台级全局作用域（`global`）；与 `WorkerGroup` 共同构成二维逻辑隔离，环境隔离则交由物理库或独立 Schema 承担。
_Avoid_: Namespace, GroupId, OrgScope, AppGroup

**TransactionalEnqueue**:
业务数据变更与一次性或延迟 `JobExecution` 创建在同一个关系数据库事务内原子提交的入队模式，用于消除业务落库与异步任务触发之间的双写不一致。
_Avoid_: AsyncPush, DelayMessage, LocalMessageTable

**WorkerGroup**:
共享同一组 `JobHandler` 代码集合的执行节点逻辑分组，用于在单库多应用或集中调度模式下隔离任务认领归属，防止节点误抢无本地实现的任务。
_Avoid_: AppGroup, ExecutorCluster, JobNamespace, ServiceTag

**ExecutionLease**:
工作节点认领某次 `JobExecution` 后持有的有期限独占执行权凭证，依托周期心跳续期、超时自动回收重派以及随心跳透传的协作式取消信号，保障跨节点防重复执行与宕机自愈。
_Avoid_: JobLock, WorkerLock, RunningToken, HeartbeatLock

**WorkerNode**:
归属于某个 `WorkerGroup` 的具体运行进程实例，通过周期心跳登记在线存活状态并在优雅停机时主动注销下线，支撑节点健康观测与定向广播扇出。
_Avoid_: ExecutorInstance, MachineNode, HostAgent, ServerInstance

**OverlappingPolicy**:
当同一 `JobDefinition` 的前一次 `JobExecution` 尚未进入终态而新一轮触发时刻已到达时的并发裁决策略，包含跳过（`SKIP`）、排队（`QUEUE`）、并行（`CONCURRENT`）与取消前序（`CANCEL_PREVIOUS`）。
_Avoid_: ConcurrencyMode, ConflictStrategy, BlockStrategy, SerialPolicy

**MisfirePolicy**:
调度器因停机、过载或暂停恢复而错过计划触发窗口时的漏跑补偿策略，支持忽略过期触发（`IGNORE`）与合并补发一次（`FIRE_ONCE`）。
_Avoid_: CatchupMode, MissedTriggerPolicy, CompensationStrategy

**ExclusionCalendar**:
挂接于 `JobDefinition` 或 `WorkflowDefinition` 的业务排除时间规则集合（如法定节假日与发布维护窗口），用于在触发计算阶段跳过不应执行的日期或时段。
_Avoid_: HolidayRule, BlackoutWindow, CronFilter, MaintenanceSchedule

**DefinitionRevision**:
`JobDefinition` 受管配置每次人工或 API 变更产生的不可变顺序快照记录，承载配置全量快照、变更摘要与操作归因，支持按历史版本追加式回滚。
_Avoid_: AuditLog, JobHistory, ConfigSnapshot, VersionRecord

**HttpJob**:
内置于引擎的零代码受管 HTTP 回调 `JobHandler`（固定标识 `ateng.http`），受防 SSRF 护栏约束并支持响应状态码与结构化路径断言。
_Avoid_: WebhookTask, RestJob, CurlJob, UrlTrigger

**DynamicSharding**:
由父 `JobExecution` 将大批量作业动态拆分为多个子分片 `JobExecution` 供集群节点并发认领的分布式批处理模式，原生支持实时分片进度追踪、单片重试与终态汇总。
_Avoid_: MapReduceEngine, StaticShard, PartitionTask, SubJobBatch

**WorkflowDag**:
面向多任务依赖编排的轻量无环有向图拓扑模型，由任务节点、并行汇聚与条件分支组成，支持节点间上下文传递与失败节点断点续跑。
_Avoid_: ApprovalFlow, BpmnProcess, PipelineScript, OrchestrationEngine

**WorkflowDefinition**:
承载 `WorkflowDag` 及其触发计划、排除日历、并发防重叠策略与租户归属的一等受管工作流配置，可跨多个 `WorkerGroup` 编排已注册的 `JobDefinition`。
_Avoid_: DagConfig, FlowTemplate, PipelineSpec, WorkflowJob

**WorkflowRevision**:
`WorkflowDefinition` 受管配置与拓扑每次人工或 API 变更产生的不可变顺序快照记录，承载配置与 DAG 全量快照、变更摘要与操作归因，支持按历史版本追加式回滚。
_Avoid_: WorkflowAuditLog, DagHistory, FlowVersion, WorkflowSnapshot

**WorkflowRun**:
某条 `WorkflowDefinition` 单次触发或断点续跑产生的不可变运行实例，独立记录全局入参、节点状态快照、流转上下文与聚合终态，任务节点关联标准 `JobExecution`。
_Avoid_: DagInstance, FlowExecution, PipelineRun, WorkflowInstance

**AccessToken**:
独立服务端（`ateng-job-server`）托管的无用户访问凭据，承载操作主体标识、6 项控制面权限子集、可选 `WorkerGroup` 数据域、有效期与永久吊销状态，用于替代自建账号/RBAC 体系实现免重启分级授权与审计归因。
_Avoid_: ApiKey, UserAccount, PersonalToken, AuthSecret
