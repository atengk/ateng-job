# 动态管控与同事务延迟（`JobClient` & `TransactionalEnqueue`）

> **场景痛点**：多商户结算、客户自定义定时报表无法在编译期写死 `@AtengJob` 的 Cron 表达式；订单超时关单、异步补偿又必须和业务落库共享同一个数据库事务，杜绝“订单回滚但延迟任务照跑”或重复点击导致重复入队。

AtengJob 将完整的编程式动态定义管控与同事务一次性/延迟入队能力统一下沉至纯 Java 内核门面 **`JobClient`**（Spring Boot 宿主直接注入 `JobClient` Bean；纯 Java 宿主经 `engine.client()` 获取），与控制面 HTTP REST API 共享完全一致的校验规则、乐观锁与 DB-Wins 语义。

## 1. `JobClient` 全量方法分类速查

`JobClient` 覆盖动态定义生命周期、触发重跑、同事务延迟入队、业务排除日历、配置审计回滚、广播子执行与节点/日志观测全部核心能力（所有涉及租户的方法均提供缺省 `default` 租户便捷重载）：

| 能力域 | 方法签名 | 行为与语义说明 |
| :--- | :--- | :--- |
| **动态定义管理** | `createDefinition(CreateJobDefinitionRequest)` | 动态新建受管 `JobDefinition`（来源默认 `DefinitionSource.API`），同事务写入 `CREATE` 修订，重复键抛 `DEFINITION_ALREADY_EXISTS` |
| | `updateDefinition(UpdateJobDefinitionRequest)` | 基于乐观锁 `expectedVersion` 精准更新并写入 `UPDATE` 修订，版本过期抛 `JobConflictException`（`VERSION_CONFLICT`） |
| | `saveOrUpdateDefinition(CreateJobDefinitionRequest)` | 幂等 Upsert：不存在时新建，已存在时基于最新版本更新受管配置 |
| | `enableDefinition([tenantId,] key[, updatedBy[, reason]])` | 启用定义并立即重算 `next_fire_at`（支持按绑定 `ExclusionCalendar` 跳过排除窗与记录变更原因） |
| | `disableDefinition([tenantId,] key[, updatedBy[, reason]])` | 停用定义并清空 `next_fire_at`（同事务写入 `DISABLE` 修订，可选记录原因） |
| | `deleteDefinition([tenantId,] key)` | 原子删除无活跃 `PENDING`/`RUNNING` 实例的定义；存在活跃执行抛 `ACTIVE_EXECUTIONS_EXIST` |
| | `findDefinition([tenantId,] key)` / `listDefinitions(tenantId)` / `listAllDefinitions()` | 按租户或全库查询持久化定义快照 |
| | `previewCron([tenantId,] expr, zoneId, count[, fromMs[, calendarKey]])` | 预演 6 位 Cron 未来 `1..50` 次触发时刻（支持叠加 `ExclusionCalendar` 自动跳过排除窗口） |
| **业务排除日历** | `createCalendar(CreateExclusionCalendarRequest)` | 新建租户或 `global` 排除日历；若已有定义预先绑定该键则联动重算 `next_fire_at` |
| | `updateCalendar(UpdateExclusionCalendarRequest)` | 基于乐观锁更新日历规则并联动重算所有受影响启用中定义的 `next_fire_at` |
| | `saveOrUpdateCalendar(CreateExclusionCalendarRequest)` | 幂等创建或更新排除日历并联动重算 `next_fire_at` |
| | `deleteCalendar([tenantId,] calendarKey)` | 原子删除未被任意定义引用的日历；在用时抛 `CALENDAR_IN_USE` |
| | `findCalendar([tenantId,] calendarKey)` / `resolveCalendar(tenantId, calendarKey)` / `listCalendars(tenantId, includeGlobal)` | 精确查询单域日历 / 按租户优先于 `global` 解析生效日历 / 列出可用日历 |
| **配置审计与回滚** | `queryDefinitionRevisions([tenantId,] key[, action], page, size)` | 分页倒序查询 `DefinitionRevision` 变更历史（可选按动作过滤） |
| | `findDefinitionRevision([tenantId,] key, revisionNo)` / `listDefinitionRevisions([tenantId,] key)` | 精确查询单条修订详情或按 `revisionNo ASC` 列出全量修订链 |
| | `rollbackDefinition(RollbackJobDefinitionRequest)` | 基于乐观锁追加式回滚至历史版本 `R`（生成新 `ROLLBACK` 修订并联动重算 `next_fire_at`） |
| **触发与重跑** | `triggerDefinition(TriggerJobRequest)` / `(key[, params])` | 立即或延迟手动触发一次，支持覆写参数与 `bizKey`（广播模式返回 `BROADCAST_PARENT`，动态切片模式返回 `SHARD_PARENT`） |
| | `rerunExecution(RerunJobRequest)` / `(executionId)` | 不可变人工重跑：永不修改原记录，派生全新 `executionId`（广播父实例重新扇出、子实例沿用 `targetNodeId`） |
| | `resumeShardingExecution(ResumeShardingRequest)` / `(parentExecutionId)` | 动态切片不可变「续跑失败分片」：面向终态 `FAILED`/`CANCELLED` 父实例派生全新 `SHARD_PARENT`（记录 `resumedFromExecutionId`），跳过 `SHARD_MAP`、继承已成功分片 `output_json` 快照，仅重派原失败/取消分片并自动触发 `SHARD_REDUCE` |
| **同事务延迟与取消** | `enqueue(EnqueueRequest)` | 投递一次性/延迟 `JobExecution`（同库嵌入式自动复用当前事务连接并在 `afterCommit` 触发唤醒；远程 `HttpJobClient` 为显式非同事务 HTTP 调用） |
| | `cancelByBizKey([tenantId,] definitionKey, bizKey)` | 按活跃业务幂等键原子取消：`PENDING` 删热表置 `CANCELLED`，`RUNNING` 双表置位 `cancel_requested=1` |
| | `cancelById(executionId)` | 按执行实例 ID 原子取消活跃任务（取消广播父实例自动级联取消全部活跃子实例） |
| **执行、日志与节点观测** | `findExecution(executionId)` / `isExecutionActive(executionId)` | 查询冷表执行快照 / 判断是否仍驻留活跃热表 |
| | `findExecutionsByDefinition(tenantId, definitionKey, limit)` | 按定义查询执行历史（按 `created_at ASC, id ASC` 返回） |
| | `findChildExecutions(parentExecutionId)` | 按广播/切片父执行 ID 查询全部子执行快照 |
| | `findShardExecutions(ShardExecutionQuery)` / `(parentId, page, size)` | 按可选状态筛选分页查询动态切片 `SHARD_TASK` 分片清单，并返回实时完成百分比与全量聚合统计（嵌入式与远程 `HttpJobClient` 对称支持） |
| | `queryLogs(executionId, attempt, afterSeq, limit)` | 按 `(attempt, seq)` 游标分页读取结构化执行日志 |
| | `tailLogs(executionId, lastAttempt, lastSeq, listener)` | 编程式实时尾随订阅执行日志，返回可取消订阅句柄 `AutoCloseable` |
| | `findWorkerNode(nodeId)` / `listWorkerNodes()` | 查询集群内已心跳登记的 `WorkerNode` 快照（含 `transportMode`） |

## 2. 实战：多商户动态管理定时任务

先用 `@AtengJob(enabled = false)` 注册可复用的处理器逻辑，再在业务 Service 中按商户配置动态增删改启停受管 `JobDefinition`：

```java
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;

import java.time.ZoneId;

@Service
public class MerchantScheduleService {

    private final JobClient jobClient;

    public MerchantScheduleService(JobClient jobClient) {
        this.jobClient = jobClient;
    }

    public JobDefinition upsertMerchantSettlement(String merchantId, String cronExpr) {
        // 1. 预演未来 5 次触发时间，前置拦截非法 6 位 Cron 与时区
        CronPreviewResult preview = jobClient.previewCron(cronExpr, ZoneId.of("Asia/Shanghai"), 5);
        if (preview.nextTimes().isEmpty()) {
            throw new IllegalArgumentException("Cron 表达式在未来无有效触发时刻");
        }

        // 2. 幂等新建或更新受管 JobDefinition（首次新建可改用 createDefinition）
        CreateJobDefinitionRequest req = CreateJobDefinitionRequest
                .builder("merchant-settle-" + merchantId, "merchant-settlement-handler")
                .tenantId("tenant-retail")
                .workerGroup("billing")
                .displayName("商户日终结算 - " + merchantId)
                .cron(cronExpr, ZoneId.of("Asia/Shanghai"))
                .defaultParams("{\"merchantId\":\"" + merchantId + "\"}")
                .overlappingPolicy(OverlappingPolicy.SKIP)
                .retryBackoffMs(5_000L)
                .updatedBy("merchant-service")
                .build();
        return jobClient.saveOrUpdateDefinition(req);
    }

    public JobDefinition rescheduleWithOptimisticLock(String merchantId, String newCron) {
        String key = "merchant-settle-" + merchantId;
        JobDefinition current = jobClient.findDefinition("tenant-retail", key).orElseThrow();

        // 3. 乐观锁精准更新：并发修改冲突抛出 JobConflictException (VERSION_CONFLICT)
        return jobClient.updateDefinition(
                UpdateJobDefinitionRequest.builder(key, current.version())
                        .tenantId("tenant-retail")
                        .cron(newCron, ZoneId.of("Asia/Shanghai"))
                        .updatedBy("merchant-service")
                        .build()
        );
    }

    public JobExecution triggerAndRerun(String key) {
        // 4. 动态停用 / 启用（启用立即重算 next_fire_at，停用清空 next_fire_at）
        jobClient.disableDefinition("tenant-retail", key, "merchant-service");
        jobClient.enableDefinition("tenant-retail", key, "merchant-service");

        // 5. 手动触发一次（支持覆写参数、delay / scheduledAt、bizKey）
        JobExecution manualExec = jobClient.triggerDefinition(
                TriggerJobRequest.builder(key)
                        .tenantId("tenant-retail")
                        .bizKey("manual-20261228")
                        .triggeredBy("merchant-service")
                        .build()
        );

        // 6. 不可变人工重跑：原实例永不篡改，派生全新 executionId（TriggerSource.RERUN）
        return jobClient.rerunExecution(
                RerunJobRequest.builder(manualExec.id())
                        .triggeredBy("merchant-service")
                        .build()
        );
    }

    public void removeWhenIdle(String key) {
        // 7. 原子删除：若存在活跃 PENDING / RUNNING 实例将显式抛出 ACTIVE_EXECUTIONS_EXIST
        jobClient.deleteDefinition("tenant-retail", key);
    }
}
```

### 落库形态与前置列宽护栏

- **来源与版本追踪**：通过 `JobClient` 创建的定义落库 `ateng_job_definition.source = 'API'`（区别于注解扫描的 `CODE` 与控制台建档的 `CONSOLE`），`version` 初始为 `1` 且每次更新/启停自增；应用重启后严格遵循 **DB-Wins**；
- **写库前统一校验**：所有字符串与 JSON 载荷在写库前均经过 `JobInputValidator` 校验（如 `definitionKey ≤ 128`、`tenantId ≤ 64`、`workerGroup ≤ 64`、`bizKey ≤ 255`、JSON 载荷 `≤ 1 MiB`），超限直接抛出 `JobValidationException`（HTTP 控制面映射为 `400 INVALID_ARGUMENT`）；
- **非 Java 远程管控等价性**：外部系统可通过控制面 `POST/PUT/DELETE /definitions`、`batch-enable` / `batch-disable`、`/calendars`、`/definitions/{key}/revisions`、`cancel-by-biz-key`、`GET /executions/{id}/children`、`GET /executions/{id}/shards`、`POST /executions/{id}/resume-failed-shards` 以及 `/workflows` / `/workflow-runs`、`/logs/search` 等 55 个 OpenAPI 3.1.0 端点执行等价管控（详见 [OpenAPI 3.1.0 参考](../api/index.md)）。

## 3. `TransactionalEnqueue` 同事务延迟入队与活跃态 `bizKey`

在 Spring `@Transactional` 业务方法中注入 `JobClient` 并调用 `enqueue(...)`，底层通过 `SpringDataSourceConnectionProvider` 自动复用当前业务事务的 JDBC 连接与事务同步器（纯 Java 应用请改用 `ThreadBoundConnectionProvider`，详见 [纯 Java 零 Spring 嵌入](./pure-java.md)）：

```java
@Transactional
public String createOrderWithTimeout(String orderId, int delaySeconds) {
    // 1. 业务落库
    orderRepository.insertPendingOrder(orderId);

    // 2. 同事务投递延迟关单任务（订单回滚时任务也一并回滚，绝无幽灵任务）
    return jobClient.enqueue(
        EnqueueRequest.builder("quickstart-order-timeout")
            .tenantId("default")                           // 可选，默认 default
            .delay(Duration.ofSeconds(delaySeconds))       // 也支持 immediate() 或 scheduledAt(Instant/epochMs)
            .bizKey("order-" + orderId)                    // 活跃态业务幂等键
            .params(new OrderTimeoutParam(orderId, "timeout-close", true))
            .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING) // 或 RESCHEDULE_IF_PENDING
            .triggeredBy("order-service")
            .build()
    );
}

@Transactional
public CancelResult onOrderPaid(String orderId) {
    orderRepository.markPaid(orderId);
    // 3. 支付成功后同事务原子撤销待执行的超时关单任务
    return jobClient.cancelByBizKey("quickstart-order-timeout", "order-" + orderId);
}
```

> `EnqueueRequest` 除 `delay(...)` 外，还提供 `EnqueueRequest.immediate(defKey, params)`、`EnqueueRequest.oneShot(...)`、`scheduledAt(Instant | long)`、`triggerSource(...)`、`triggeredBy(...)` 及显式 `traceParent(...)` 构建选项。

### 同事务提交、`Savepoint` 冲突恢复与提交后唤醒时序

```mermaid
sequenceDiagram
    participant Biz as 业务 Service (@Transactional)
    participant Client as JobClient / Engine
    participant DB as 关系数据库 (热冷双表)
    participant Wake as ScheduleWakeupNotifier

    Biz->>DB: 1. INSERT INTO demo_orders (同事务)
    Biz->>Client: 2. enqueue(delay, bizKey, IGNORE_EXISTING)
    Client->>DB: 3. 设置 Savepoint / ON CONFLICT 尝试 INSERT 热表
    alt 首次入队（热表影响 1 行）
        Client->>DB: 4. INSERT 冷表 ateng_job_execution (PENDING)
        Client-->>Biz: 返回新 executionId（注册 afterCommit 钩子）
        Biz->>DB: 5. 业务事务 COMMIT（业务行与热冷双表原子落库）
        DB-->>Wake: 6. afterCommit 触发 1 次 notifyDue 唤醒
    else 命中活跃 bizKey 冲突
        DB-->>Client: 唯一键冲突（Savepoint 局部回滚，不中止外层事务）
        Client-->>Biz: 返回既有活跃 executionId（冷表零孤儿、零唤醒）
    end
```

### 活跃态 `bizKey` 四条铁律

1. **`IGNORE_EXISTING`（幂等去重）**：命中同一 `(tenant_id, definition_key, biz_key)` 下的活跃 `PENDING` / `RUNNING` 实例时，安全返回既有 `executionId`，绝不中止外层业务事务，也不在冷表留下孤儿记录；
2. **`RESCHEDULE_IF_PENDING`（安全改期）**：目标仍为 `PENDING` 时，同事务同步更新热冷两表的 `scheduled_at` 与 `params_snapshot`；若任务已进入 `RUNNING`，立即抛出 `ExecutionAlreadyRunningException`（HTTP 返回 `409 EXECUTION_ALREADY_RUNNING`）；
3. **原子取消（`cancelByBizKey` / `cancelById`）**：对 `PENDING` 立即删除热表并置冷表 `CANCELLED`；对 `RUNNING` 双表原子置位 `cancel_requested = 1`，随下次租约心跳透传给执行节点触发 `ctx.isCancelled() == true`；
4. **终态可重入与空键并发**：任务进入终态后热表行已删除，相同 `bizKey` 可立即重新入队；`biz_key` 为 `NULL` 或全空白时，热表单列 `active_biz_key_hash` 置 `NULL`，跨 8 种数据库均允许多行并发写入。

## 4. M2 高阶治理能力延伸（广播、日历、审计回滚与零代码 `HttpJob`）

`JobClient` 同样内置了对 M2 四大生产治理能力的完整编程式与 REST 支撑。为保持单一事实真源，以下四项专题的完整代码示例、安全边界与控制台实景均统一收录在 **[广播执行、排除日历、审计回滚与零代码 `HttpJob`](./m2-governance-features.md)**：

| 治理专题 | 编程式入口 | 详细文档直达 |
| :--- | :--- | :--- |
| **`BROADCAST` 全节点广播** | `@AtengJob(executionMode = ExecutionMode.BROADCAST)` + `findChildExecutions` + 单子定向 `rerunExecution` | [1. `BROADCAST` 广播执行模式](./m2-governance-features.md#_1-broadcast-广播执行模式-父子轻聚合) |
| **`ExclusionCalendar` 排除日历** | `createCalendar` / `updateCalendar` / `resolveCalendar` + 带日历 `previewCron` | [2. `ExclusionCalendar` 业务排除日历](./m2-governance-features.md#_2-exclusioncalendar-业务排除日历) |
| **`DefinitionRevision` 审计回滚** | `queryDefinitionRevisions` / `findDefinitionRevision` / `rollbackDefinition` | [3. `DefinitionRevision` 配置变更审计与回滚](./m2-governance-features.md#_3-definitionrevision-配置变更审计与一键追加式回滚) |
| **零代码 `HttpJob`（`ateng.http`）** | `HttpJobParams` + `JsonPathAssertion`（10 类操作符）+ 4 层防 SSRF 护栏 | [4. 零代码 `HttpJob` 与防 SSRF 纵深护栏](./m2-governance-features.md#_4-零代码-httpjob-ateng-http-与防-ssrf-纵深护栏) |

## 5. `DynamicSharding` 分片进度观测与不可变「续跑失败分片」

> **场景痛点**：批处理对账或大表数据清洗被动态拆成上千片并行执行后，若其中 2 个分片因下游抖动失败导致父作业收口为 `FAILED`，整批重跑会白白重复计算已成功的 998 个分片，而在原记录上直接修改终态又会破坏审计追溯。

AtengJob 在嵌入式 `JobClient`、远程零 DB `HttpJobClient` 与控制面 REST API 三端对称提供 **分片进度分页筛选** 与 **不可变派生式「续跑失败分片」**：

### 编程式最小调用（嵌入式与跨库 `HttpJobClient` 一致）

```java
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;

// 1. 查询动态切片父作业实时进度、全量状态统计并仅筛出 FAILED 分片
ShardExecutionPage failedPage = jobClient.findShardExecutions(
        ShardExecutionQuery.of(failedParentId, JobExecutionStatus.FAILED, 1, 20));
double progress = failedPage.progressPercent();      // 全量已完成百分比（0.0..100.0）
int succeeded = failedPage.summary().succeeded();    // 全量已成功分片数（不因 status 筛选失真）

// 2. 不可变「续跑失败分片」：派生全新 SHARD_PARENT，跳过 SHARD_MAP，仅重派失败/取消分片
JobExecution resumedParent = jobClient.resumeShardingExecution(
        ResumeShardingRequest.builder(failedParentId)
                .triggeredBy("ops-reconcile")
                .build());
```

### 控制面等价 REST 请求与预期落库形态

```bash
# 1. 查询分片实时进度与 FAILED 分片分页（需 ateng-job:read + allowedWorkerGroups）
curl -s "http://127.0.0.1:8080/ateng-job/api/v1/executions/${PARENT_ID}/shards?status=FAILED&page=1&size=20" \
  -H "Authorization: Bearer ${YOUR_API_TOKEN}"

# 2. 不可变续跑失败分片（需 ateng-job:execution:trigger + allowedWorkerGroups，返回 HTTP 201）
curl -s -X POST "http://127.0.0.1:8080/ateng-job/api/v1/executions/${PARENT_ID}/resume-failed-shards" \
  -H "Authorization: Bearer ${YOUR_API_TOKEN}" \
  -H "Content-Type: application/json" \
  -d '{}'
```

- **预期响应与不可变落库形态**：
  - `GET /executions/{id}/shards` 返回 `totalShards`、`succeeded`、`failed`、`completed`、`progressPercent` 与按 `shardIndex ASC` 排序的当前页 `items`；
  - `POST /executions/{id}/resume-failed-shards` 返回 `201 Created` 及新派生的 `SHARD_PARENT`（`resumedFromExecutionId = sourceExecutionId`、`triggerSource = RERUN`）；
  - 调度引擎自动写入冷表合成 `SUCCEEDED SHARD_MAP` 跳过 `map()`，全部原已成功分片仅写冷表继承 `output_json`（零热表入队、零重复执行），仅对原非成功分片派发新 `SHARD_TASK`，补跑全部收敛后自动触发 `SHARD_REDUCE` 汇总全量输出；原父实例终态保持 100% 不可变（若对非终态、已 `SUCCEEDED` 或拆片未成功的父实例发起续跑，返回 `409 SHARDING_NOT_RESUMABLE`）。

## 6. `WorkflowDefinition` 工作流定义、防环校验与 `WorkflowRevision` 审计回滚

> **场景痛点**：跨多个 `WorkerGroup` 的 ETL/对账多阶段编排需要独立于单工作组 `JobDefinition` 的一等工作流建模；若不先在保存期强校验无环拓扑、节点上限与同租户引用存在性，或不阻止误删仍在被工作流引用的任务定义与排除日历，就会在凌晨触发瞬间出现运行期雪崩，且拓扑误改后难以追溯一键还原。

AtengJob 提供与 `JobClient` 平级的编程式门面 **`WorkflowClient`**（Spring Boot 宿主直接注入 `WorkflowClient` Bean；纯 Java 宿主通过 `engine.workflowClient()` 获取）：

```java
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;

import java.time.ZoneId;

// 1. 声明含 TASK / CONDITION / DELAY 与菱形汇合的无环拓扑（节点上限默认 200，保存期强制 Kahn 防环与同租户定义存在性校验）
WorkflowDag dag = WorkflowDag.builder()
        .addNode(WorkflowDagNode.task("extract", "orders-extract"))
        .addNode(WorkflowDagNode.conditionBuilder("route")
                .addBranch(WorkflowConditionBranch.ruleTree(
                        "high-value",
                        "{\"path\":\"$.nodes.extract.output.amount\",\"op\":\">=\",\"value\":10000}",
                        "audit"))
                .defaultTargetNodeId("fast-settle")
                .build())
        .addNode(WorkflowDagNode.task("audit", "risk-audit"))
        .addNode(WorkflowDagNode.delay("fast-settle", 5_000L))
        .addNode(WorkflowDagNode.taskBuilder("notify", "merchant-notify")
                .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                .build())
        .addEdge("extract", "route")
        .addEdge("route", "audit")
        .addEdge("route", "fast-settle")
        .addEdge("audit", "notify")
        .addEdge("fast-settle", "notify")
        .build();

// 2. 创建工作流（支持 Cron/Manual、ExclusionCalendar 联动计算 next_fire_at 与 FAIL_FAST/WAIT_ACTIVE 失败策略）
WorkflowDefinition created = workflowClient.createWorkflow(
        CreateWorkflowDefinitionRequest.builder("daily-settlement-dag")
                .tenantId("tenant-retail")
                .displayName("日终跨组结算工作流")
                .dag(dag)
                .cron("0 0 2 * * *", ZoneId.of("Asia/Shanghai"))
                .calendarKey("cn-holidays")
                .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                .updatedBy("ops-alice")
                .reason("初始化日终结算拓扑")
                .build());

// 3. 乐观锁更新配置/拓扑并自动追加单调递增 WorkflowRevision（含字段与节点/边拓扑 Diff）
WorkflowDefinition updated = workflowClient.updateWorkflow(
        UpdateWorkflowDefinitionRequest.builder("daily-settlement-dag", created.version())
                .tenantId("tenant-retail")
                .failurePolicy(WorkflowFailurePolicy.WAIT_ACTIVE)
                .updatedBy("ops-bob")
                .reason("切换等待在途分支收口")
                .build());

// 4. 一键追加式回滚至历史版本 1：配置与拓扑准确还原，历史修订零删改，新追加 ROLLBACK 修订并标注 rollbackFromRevision=1
RollbackWorkflowResult rolledBack = workflowClient.rollbackWorkflow(
        RollbackWorkflowDefinitionRequest.builder("daily-settlement-dag", 1L)
                .tenantId("tenant-retail")
                .expectedVersion(updated.version())
                .updatedBy("ops-alice")
                .reason("回退至初版配置")
                .build());
```

- **预期落库与跨聚合保护形态**：
  - `ateng_job_workflow` 持久化工作流配置、`dag_json` 与叠加 `ExclusionCalendar` 后的 `next_fire_at`；当关联 `ExclusionCalendar` 发生新增或规则变更时，系统自动 CAS 重算全部受影响启用中工作流的 `next_fire_at`；
  - `ateng_job_workflow_revision` 以 Append-Only 方式记录 `1..N` 单调递增快照与 `WorkflowRevisionDiff`（同时包含标量字段变更与 `addedNodes`/`removedNodes`/`modifiedNodes`/`addedEdges`/`removedEdges` 拓扑差异）；
  - 尝试删除仍被同租户工作流引用的 `JobDefinition` 返回 `409 DEFINITION_IN_USE_BY_WORKFLOW`，尝试删除仍被工作流引用的 `ExclusionCalendar` 返回 `409 CALENDAR_IN_USE`，解除引用后即可正常删除。

### 6.2 触发 `WorkflowRun`、声明式 `${...}` 传参、条件菱形汇聚与 `DELAY` 挂起

> **场景痛点**：跨多 `WorkerGroup` 微服务编排需要自动传递上游结构化输出、按条件路由且在菱形汇合处防死锁、在等待人工回执或冷却窗口时不占用 Worker 线程，同时保证在线修改工作流定义不会撕裂在途实例。

```java
// 1. 下游 TASK 节点声明式入参模板（整体单一占位符保留原生数组/对象/数字/布尔类型，内嵌字符串按文本插值）
WorkflowDagNode mergeNode = WorkflowDagNode.taskBuilder("merge", "order-merge")
        .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS) // 条件菱形汇合专用：忽略被跳过分支，防死锁
        .paramsTemplate("""
                {
                  "ids": "${$.nodes.extract.output.ids}",
                  "label": "order-${$.workflow.input.orderId}-${nodes.extract.output.region}"
                }
                """)
        .maxRetries(2)          // 可选节点级重试覆写
        .timeoutMs(30_000L)     // 可选节点级硬超时覆写
        .build();

// 2. 触发 WorkflowRun（支持活跃 bizKey 幂等去重、全局入参覆写与相对延迟触发，创建瞬间固化 dag_snapshot_json）
String runId = workflowClient.triggerWorkflow(
        TriggerWorkflowRequest.builder("daily-settlement-dag")
                .tenantId("tenant-retail")
                .input(Map.of("orderId", "ORD-2026-001", "amount", 25000))
                .bizKey("settlement:2026-12-30")
                .triggeredBy("ops-alice")
                .build());

// 3. 查询工作流运行实例与全量节点状态快照（含 CONDITION 路由决策、SKIPPED 传播与 DELAY resume_at）
WorkflowRunDetail detail = workflowClient.findWorkflowRunDetail(runId).orElseThrow();
```

- **预期运行态与落库形态**：
  - `ateng_job_workflow_run` 在创建瞬间固化 `dag_snapshot_json` 并写入唯一约束 `active_biz_key_hash`（进入终态后自动清空以便同 `bizKey` 再次触发）；在途期间修改 `WorkflowDefinition` 拓扑不影响运行中实例；
  - `ateng_job_workflow_node_run` 记录每个节点的状态流转：`TASK` 节点自动生成标准 `JobExecution`（`execution_kind = WORKFLOW_NODE`，`root_execution_id = runId`，天然兼容 `CLUSTER` / `HttpJob` / `BROADCAST` / `DynamicSharding`）；`CONDITION` 节点实时求值 `RULE_TREE` 并自动将未命中分支的独占下游置为 `SKIPPED`；`DELAY` 节点置为 `WAITING_DELAY` 并仅落盘 `resume_at`，挂起期间零 Worker 线程与零并发槽位占用，到期后由调度器自动唤醒推进下游。

### 6.3 失败收敛、人工中止、不可变断点续跑与工作流级聚合告警

> **场景痛点**：复杂编排链路在中途失败时，研发运维既希望第一时间止损（取消其余在途并行分支与定时挂起节点）或允许独立分支跑完，又希望修复下游故障后跳过已成功的耗时上游节点直接续跑且保留原失败审计现场，同时避免单个工作流失败触发多条底层任务告警炸群。

```java
// 1. 人工中止活跃 WorkflowRun（排队态立即 CANCELLED；运行态级联取消 WAITING_DELAY 与全部活跃子 JobExecution）
CancelResult cancelResult = workflowClient.cancelWorkflowRun(runId);
// 也支持按活跃态 bizKey 取消：
// CancelResult byBiz = workflowClient.cancelWorkflowRunByBizKey("tenant-retail", "daily-settlement-dag", "settlement:2026-12-30");

// 2. 不可变「断点续跑（Resume）」：面向终态 FAILED / CANCELLED 的历史 Run 派生全新 WorkflowRun（resumedFromRunId = runId）
// 2a. 默认失败点续跑：自动复用原 Run 中全部已 SUCCEEDED 节点的 output_json 与 reusedFromExecutionId，跳过重算
WorkflowRun resumedDefault = workflowClient.resumeWorkflowRun(runId);

// 2b. 显式指定上游起始节点子图重跑 + 覆写本次全局 input（子图外已成功节点仍自动复用）
WorkflowRun resumedFromSubgraph = workflowClient.resumeWorkflowRun(
        ResumeWorkflowRequest.builder(runId)
                .fromNodeId("audit")
                .input(Map.of("orderId", "ORD-2026-001", "amount", 25000, "retryMode", "strict"))
                .triggeredBy("ops-alice")
                .build());
```

- **预期行为、告警聚合与 Retention 清理形态**：
  - **失败收敛策略**：`WorkflowFailurePolicy.FAIL_FAST`（默认）在任一未标记 `continueOnFailure` 的节点终态失败后立即停止派发新下游、将所有 `WAITING_DELAY` 置为 `CANCELLED` 并按固定锁序级联取消其他在途子 `JobExecution`（含 `BROADCAST_PARENT` / `SHARD_PARENT`）；`WAIT_ACTIVE` 允许无依赖并行分支自然跑完后再统一收口 `FAILED`；节点级 `continueOnFailure = true` 容错继续推进下游；
  - **不可变断点续跑**：原历史 `WorkflowRun` 与原 `WorkflowNodeRun` 保持 100% 不可变；新派生实例记录 `trigger_source = RERUN` 与 `resumed_from_run_id`，复用节点直接置 `SUCCEEDED`、携带 `reused_from_execution_id`（支持多级连续续跑追溯最初执行）与克隆的 `output_json` 供下游 `${...}` 模板消费；对非 `FAILED`/`CANCELLED` 实例调用续跑返回 `409 WORKFLOW_NOT_RESUMABLE`；
  - **告警去重与旁路事件**：作为工作流节点派发的子 `JobExecution` 失败时不累加底层 `JobDefinition` 连续失败计数，改由 `WorkflowDefinition` 统一维护三阶防风暴告警（阈值滤波 + 冷却抑制 + 恢复通知），并经 `ExecutionEventSink` 发出全部 6 项工作流事件（`WORKFLOW_STARTED` / `WORKFLOW_SUCCEEDED` / `WORKFLOW_FAILED` / `WORKFLOW_CANCELLED` / `WORKFLOW_ALERT_TRIGGERED` / `WORKFLOW_ALERT_RECOVERED`）；
  - **防膨胀自动清理**：内置小批量 Retention 同步按 `ateng.job.retention.workflow-run-retention`（默认 `30d`）回收超期终态 `ateng_job_workflow_run` 及关联 `ateng_job_workflow_node_run`（绝不触碰 `PENDING`/`RUNNING` 运行实例），并按 `ateng.job.retention.workflow-revision-max-count`（默认 `100`）裁剪最旧超限 `ateng_job_workflow_revision`。

## 下一步

- 深入了解广播父子轻聚合、排除日历、审计回滚与零代码 `HttpJob` → [广播、日历、审计回滚与 `HttpJob`](./m2-governance-features.md)
- 在跨库零 DB 微服务中通过 `HttpJobClient` 远程复用上述 `JobClient` 能力 → [零 DB 跨库执行器与 `HttpJobClient`](./remote-worker.md)
- 深入了解 4 态并发防重叠、退避重试、宕机 Failover 与时钟校准 → [并发控制、重试超时与自愈](./resilience-and-concurrency.md)
- 在可视化控制台操作定义、重跑与消费 50,000 行实时 SSE 日志 → [可视化控制台使用指南](./console-guide.md)
- 查看 `@AtengJob` 全部 23 项属性与 DTO 动态表单 → [`@AtengJob` 注解与任务模型](./job-annotations.md)
