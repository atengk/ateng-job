---
status: accepted
date: 2026-12-30
---

# ADR-0012：M3 动态切片三阶段 Pull 状态机、`WorkflowDag` 一等聚合建模、不可变续跑与 `V003` 存储契约

在 [ADR-0004](./0004-capability-boundaries-and-execution-lifecycle.md)（不可变 6 态执行状态机与零返工预留列）、[ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md)（热冷物理分表、UUIDv7、UTC 毫秒与 6 项零表权限原子）、[ADR-0010](./0010-m2-distributed-transport-plugin-governance-and-middleware-architecture.md)（跨库 HTTP 长轮询传输与零业务代码 `ateng-job-server`）及 [ADR-0011](./0011-m2-broadcast-calendar-revision-and-http-job-contracts.md)（父子轻聚合执行分类与审计回滚）的基础上，面向 M3 高阶编排与计算跃迁阶段，我们确立以下七项长期架构与存储契约：

1. **统一结构化执行输出底座（`JobResult.output` / `output_json`）**：
   - 在 `JobResult`、`ExecutionCompletion`（含跨库 `/internal/worker/complete` 协议）与 `ateng_job_execution` 表统一新增受控上限（默认 `64 KB`，超限拒写报错）的结构化 JSON 输出列 `output_json`；
   - `output_json` 作为 `DynamicSharding` 单片结果回传与 `WorkflowDag` 条件求值/下游入参传递的唯一共享数据载体，严守“仅传递小体量元数据、统计摘要或游标，不将关系数据库用作大数据传输管道”的边界。
2. **`DynamicSharding` 三阶段 Pull 数据库状态机与大规模分片流控**：
   - 新增 `ExecutionMode.SHARDING` 与一等编程契约 `ShardingJobHandler<P, S>`，将动态切片拆解为 **固定两级深度** 的三阶段数据库状态机（`SHARD_MAP` → N × `SHARD_TASK` → 可选 `SHARD_REDUCE`），拒绝子分片无限递归裂变；
   - 触发时先创建 1 条父汇总 `JobExecution`（`execution_kind = SHARD_PARENT`）驻留热表承载防重叠、`running_count` 配额（1 次切片作业占 1 槽位）与实时聚合进度，且不被 Worker 认领；同步派生 1 条 `SHARD_MAP` 子执行由目标 `WorkerGroup` 任意 Worker 经统一 `ExecutionTransport` 拉取运行 `map()`，确保 `ateng-job-server` 始终零业务代码耦合、零 Worker 间 RPC 与零 Worker 内嵌 H2；
   - **规模、空片与幂等防重护栏**：单次 `MAP` 默认上限 `maxShards = 10_000`、单分片载荷上限 `16 KB`，超限直接结算 `SHARD_MAP = FAILED`（`SHARD_LIMIT_EXCEEDED`）；`map()` 返回 0 个分片属于合法空作业（启用 Reduce 时空输入调用一次 `SHARD_REDUCE`，否则父实例直接 `SUCCEEDED`）；拆片经分批幂等接口 `dispatchShards`（单批默认 500 片，按 `(parent_execution_id, shard_index)` 唯一防重）落库完成后再结算 `SHARD_MAP = SUCCEEDED`；定义支持可选 `shardMaxConcurrency` 限制单次父作业在集群内同时在跑的最大分片数，防大作业饿死同 `WorkerGroup` 低延迟任务；
   - **流式 Reduce、失败策略与不可变失败分片续跑**：`SHARD_REDUCE` 阶段经 `ExecutionTransport` 游标分页接口（`afterShardIndex` + `limit`，默认每页 200 条，同步提供 `ShardSummaryStats` 与便捷 `collectAll()`）流式消费分片输出，保障万片级大作业恒定 O(1) 内存零 OOM 与防 HTTP 网关 `413`；分片失败默认全量跑完其余分片再收口（可选 `shardFailFast = true` 级联协作取消剩余活跃分片），`SHARD_REDUCE` 默认仅在 100% 分片 `SUCCEEDED` 时触发（可选 `shardReduceOnPartialFailure = true` 覆写）；严守终态不可变，运维触发「续跑失败分片」时派生新父 `JobExecution`（`resumed_from_execution_id`），跳过 `SHARD_MAP` 并复用原父实例所有已 `SUCCEEDED` 分片的 `output_json` 快照，仅重派原 `FAILED`/`CANCELLED` 分片并在全成功后自动执行 `SHARD_REDUCE`。
3. **`WorkflowDefinition` / `WorkflowRun` 一等领域聚合建模与任务节点引用契约**：
   - 鉴于 `JobDefinition` 强绑定单一 `WorkerGroup` 与单一 `JobHandler`，而工作流天然需要跨多个 `WorkerGroup` 编排微服务任务，正式确立 `WorkflowDefinition`（独立表 `ateng_job_workflow`）、`WorkflowRevision`（独立 Append-Only 审计回滚表 `ateng_job_workflow_revision`）与 `WorkflowRun`（运行实例表 `ateng_job_workflow_run` + 节点快照表 `ateng_job_workflow_node_run`）为与 `JobDefinition` 平级的一等领域聚合；
   - DAG 中的 `TASK` 节点强制绑定同租户下已存在的 `JobDefinition`（通过 `definitionKey` 引用），支持节点级入参模板、超时、重试与 `continueOnFailure` 覆写，不允许绕过 `JobDefinition` 裸填 `handlerName + workerGroup`；由此普通 `CLUSTER`、内置 `HttpJob`、`BROADCAST` 与 `DynamicSharding` 任务天然可编排进同一张 `WorkflowDag`，且每个任务节点实际调度时仍生成标准 `JobExecution`（`execution_kind = WORKFLOW_NODE`，通过 `root_execution_id` 关联所属 `WorkflowRun`），100% 复用 Pull 认领、心跳租约、日志与 SSE 管线。
4. **`WorkflowDag` 三类节点、菱形防死锁汇聚与声明式上下文传参**：
   - 节点类型精准收口为 **`TASK`**、**`CONDITION`**（默认首命中 `FIRST_MATCH`，支持多命中与默认分支）与 **`DELAY`**（基于数据库 `resume_at` 零线程占用挂起）三类，单图节点上限默认 `200`，保存时强制 Kahn 拓扑排序防环，明确拒绝人工审批、循环边、在线动态脚本与嵌套子工作流；
   - 取消冗余空 Fork/Join 占位节点，出度 > 1 即并行扇出、入度 > 1 按节点声明的 `joinPolicy` 汇聚：`ALL_SUCCESS`（默认，任一上游 `SKIPPED` 则传播 `SKIPPED`）、`ALL_ACTIVE_SUCCESS`（条件分支菱形汇合专用：全部上游进入终态或跳过态、至少 1 个 `SUCCEEDED` 且无失败/取消上游时触发，彻底根治菱形分支汇合死锁）与 `ALL_DONE`（全上游终态或跳过态即触发）；
   - 向条件节点与参数模板暴露统一只读上下文（`workflow.input` / `workflow.runId` / `workflow.key` / `workflow.tenantId`、`nodes.<nodeId>.status` / `output` / `errorCode`）；下游 `TASK` 入参模板采用 `${...}` 声明式路径求值（复用内核 `DeterministicJsonPath`），整体单一占位符保留原始 JSON 类型，内嵌文本按字符串插值；内核暴露零依赖 `WorkflowConditionEvaluator` SPI，内置零反射结构化 JSON 条件树 **`RULE_TREE`**（`all`/`any`/`not` + 丰富比较/集合/正则/存在性算子）。
5. **`WorkflowRun` 失败收敛与不可变「断点续跑（Resume）」语义**：
   - 工作流级 `failurePolicy` 默认 `FAIL_FAST`（任一未开启 `continueOnFailure` 的节点失败即级联协作取消其他在途分支并收口 `FAILED`），可选 `WAIT_ACTIVE`（允许已启动的无依赖并行分支跑完后再收口 `FAILED`）；
   - 触发 `WorkflowRun` 时固化 `dag_snapshot_json` 快照，保障后续修改 `WorkflowDefinition` 不影响在途运行实例；对已终态失败/取消的历史 Run 执行「断点续跑」时绝不原地覆写历史，而是派生全新 `WorkflowRun`（记录 `resumed_from_run_id`），自动克隆原 Run 中已 `SUCCEEDED` 节点的 `output_json` 与 `reused_from_execution_id` 引用跳过重算，仅重新推进失败/取消/未达节点（或用户显式指定的起始重跑节点子图），并支持本次续跑按需覆写全局 `input`。
6. **对称编程门面、零扩容权限契约与告警去重边界**：
   - 新增与 `JobClient` 平级的 `WorkflowClient`（远程零 DB `ateng-job-worker-spring-boot-starter` 对称提供 `HttpWorkflowClient`），并在 `JobClient` 增量补充 `resumeShardingExecution` 与 `findShardExecutions`；`ExecutionEventType` 向后兼容追加 6 项工作流旁路事件（`WORKFLOW_STARTED` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `ALERT_TRIGGERED` / `ALERT_RECOVERED`）；
   - 严格守住 [ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 的 **6 项固定权限原子不扩容**；当 `JobPrincipal` 设置了 `allowedWorkerGroups` 白名单时，跨 `WorkerGroup` 工作流的读写与触发执行严格全包含校验（仅当工作流引用到的所有任务节点 `WorkerGroup` 均在白名单内才放行）；
   - 作为 `WORKFLOW_NODE` 派发的子执行失败时，默认不累加底层 `JobDefinition` 的连续失败告警计数，统一由所属 `WorkflowDefinition` 承载三阶防风暴聚合告警。
7. **9 方言同步 `V003` 平滑增量迁移、引用保护与 Retention 纳管**：
   - 新增 `V003__m3_sharding_and_workflow.sql`（同步维护 `ansi` + 8 内置方言共 9 套脚本，确保 `V001 → V002 → V003` 零破坏升级）：扩展 `ateng_job_definition`、`ateng_job_execution` 与 `ateng_job_execution_active`（冗余 `parent_execution_id` 与 `execution_kind` 支撑分片并发配额原子检查），并新增 `ateng_job_workflow`、`ateng_job_workflow_revision`、`ateng_job_workflow_run`、`ateng_job_workflow_node_run` 四张表；
   - 被任意 `WorkflowDefinition` 引用的 `JobDefinition` 或 `ExclusionCalendar` 禁止删除（`409 DEFINITION_IN_USE_BY_WORKFLOW` / `409 CALENDAR_IN_USE`）；内置小批量 Retention 自动清理同步纳管终态 `WorkflowRun`、`WorkflowNodeRun` 与超限 `WorkflowRevision`（默认每工作流保留最近 100 条版本）。

## Considered Options

- **将工作流作为特殊 `JobDefinition`（伪 `handler_name = ateng.workflow` 与占位 `worker_group`）塞入 `ateng_job_definition`**：已被否决。工作流天然跨多个 `WorkerGroup` 编排，强行塞入单工作组表会破坏领域概念纯洁性、扭曲 `allowedWorkerGroups` 数据域过滤并污染普通任务定义表单与统计口径。
- **在调度器进程执行 `DynamicSharding` 的 `map()` / `reduce()` 或引入 Worker 间直连 RPC**：已被否决。M2 已确立独立 `ateng-job-server` 零业务代码边界，调度器节点不持有业务 Handler 类；将 `MAP`/`SHARD`/`REDUCE` 全部统一为 Worker Pull 阶段，兼顾同库嵌入式与跨库微服务集群且零额外网络拓扑。
- **断点续跑与失败分片重跑在原历史实例上原地回拨状态**：已被否决。原地覆写终态会直接破坏 [ADR-0004](./0004-capability-boundaries-and-execution-lifecycle.md) 的不可变执行审计基线，导致多次故障恢复现场相互覆盖无法追溯。
- **`SHARD_REDUCE` 阶段通过单次 HTTP 报文全量下发所有分片输出**：已被否决。万片级作业极易引发内存溢出与反向代理 `413` 拒收，采用游标分页流式拉取可在恒定内存开销下无缝支持大规模批处理。
- **为工作流新增独立 RBAC 权限码或在 DAG 节点内联裸 `handlerName`**：已被否决。新增权限码会破坏对三方宿主承诺的 6 项稳定权限原子契约；绕过 `JobDefinition` 会丢失既有参数 Schema、工作组归属与 `ateng_job_execution` 非空约束。

## Consequences

- **全方言迁移与跨库混沌验证门禁升级**：Testcontainers 多库测试与 `scripts/verify-xinchuang.sh` 须覆盖 `V001 → V002 → V003` 平滑升级与直建一致性；分布式集成测试须实测跨库远程 Worker 模式下 1,000+ 分片动态切片（含 Worker 宕机 Failover、失败分片续跑与游标流式 Reduce）及多 `WorkerGroup` 菱形条件 DAG 断点续跑。
- **`ExecutionTransport` 与控制面 OpenAPI 同步演进**：跨库 `/internal/worker/*` 端点向后兼容追加分片批提交与游标分页结果查询接口，控制面 OpenAPI 增量覆盖工作流定义、修订回滚、运行态追踪、断点续跑与分片进度查询并纳入 CI 契约一致性检查。
- **领域术语表正式对齐**：[CONTEXT.md](../../CONTEXT.md) 已同步收录 `WorkflowDefinition`、`WorkflowRevision` 与 `WorkflowRun` 并精确化 `WorkflowDag` 语义，全仓代码、表列、API 与文档严格遵循标准术语。
