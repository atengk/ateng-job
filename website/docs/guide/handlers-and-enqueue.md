# 动态管控与同事务延迟（`JobClient` & `TransactionalEnqueue`）

> **场景痛点**：多商户结算、客户自定义定时报表无法在编译期写死 `@AtengJob` 的 Cron 表达式；订单超时关单、异步补偿又必须和业务落库共享同一个数据库事务，杜绝“订单回滚但延迟任务照跑”或重复点击导致重复入队。

AtengJob 将完整的编程式动态定义管控与同事务一次性/延迟入队能力统一下沉至纯 Java 内核门面 **`JobClient`**（Spring Boot 宿主直接注入 `JobClient` Bean；纯 Java 宿主经 `engine.client()` 获取），与控制面 HTTP REST API 共享完全一致的校验规则、乐观锁与 DB-Wins 语义。

## 1. `JobClient` 全量 23 个方法分类速查

| 能力域 | 方法签名 | 行为与语义说明 |
| :--- | :--- | :--- |
| **动态定义管理** | `createDefinition(CreateJobDefinitionRequest)` | 动态新建受管 `JobDefinition`（来源默认 `DefinitionSource.API`），重复键抛 `DEFINITION_ALREADY_EXISTS` |
| | `updateDefinition(UpdateJobDefinitionRequest)` | 基于乐观锁 `expectedVersion` 精准更新，版本过期抛 `JobConflictException`（`VERSION_CONFLICT`） |
| | `saveOrUpdateDefinition(CreateJobDefinitionRequest)` | 幂等 Upsert：不存在时新建，已存在时基于最新版本更新受管配置 |
| | `enableDefinition([tenantId,] key[, updatedBy])` | 启用定义并立即重算 `next_fire_at`（支持 1/2/3 参重载） |
| | `disableDefinition([tenantId,] key[, updatedBy])` | 停用定义并清空 `next_fire_at`（支持 1/2/3 参重载） |
| | `deleteDefinition([tenantId,] key)` | 原子删除无活跃 `PENDING`/`RUNNING` 实例的定义；存在活跃执行抛 `ACTIVE_EXECUTIONS_EXIST` |
| | `findDefinition([tenantId,] key)` / `listDefinitions(tenantId)` / `listAllDefinitions()` | 按租户或全库查询持久化定义快照 |
| | `previewCron(expr, zoneId, count[, fromMs])` | 预演 6 位 Cron 未来 `1..50` 次触发时刻（支持 `ZoneId` 或字符串时区重载） |
| **触发与重跑** | `triggerDefinition(TriggerJobRequest)` / `(key[, params])` | 立即或延迟手动触发一次，支持覆写参数与 `bizKey` |
| | `rerunExecution(RerunJobRequest)` / `(executionId)` | 不可变人工重跑：永不修改原记录，派生全新 `executionId`（`TriggerSource.RERUN`） |
| **同事务延迟与取消** | `enqueue(EnqueueRequest)` | 投递一次性/延迟 `JobExecution`（自动复用当前事务连接并在 `afterCommit` 触发唤醒） |
| | `cancelByBizKey([tenantId,] definitionKey, bizKey)` | 按活跃业务幂等键原子取消：`PENDING` 删热表置 `CANCELLED`，`RUNNING` 双表置位 `cancel_requested=1` |
| | `cancelById(executionId)` | 按执行实例 ID 原子取消活跃任务 |
| **执行、日志与节点观测** | `findExecution(executionId)` / `isExecutionActive(executionId)` | 查询冷表执行快照 / 判断是否仍驻留活跃热表 |
| | `findExecutionsByDefinition(tenantId, definitionKey, limit)` | 按定义查询执行历史（按 `created_at ASC, id ASC` 返回） |
| | `findChildExecutions(parentExecutionId)` | 按广播父执行 ID 查询全部子执行快照（按 `created_at ASC, id ASC` 返回） |
| | `queryLogs(executionId, attempt, afterSeq, limit)` | 按 `(attempt, seq)` 游标分页读取结构化执行日志 |
| | `tailLogs(executionId, lastAttempt, lastSeq, listener)` | 编程式实时尾随订阅执行日志，返回可取消订阅句柄 `AutoCloseable` |
| | `findWorkerNode(nodeId)` / `listWorkerNodes()` | 查询集群内已心跳登记的 `WorkerNode` 快照 |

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
- **非 Java 远程管控等价性**：外部系统可通过控制面 `POST/PUT/DELETE /definitions`、`batch-enable` / `batch-disable`、`cancel-by-biz-key`、`GET /executions/{id}/children` 等 25 个 OpenAPI 3.1.0 端点执行等价管控（详见 [OpenAPI 3.1.0 参考](../api/index.md)）。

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

## 4. 内置零代码 `HttpJob`（`ateng.http`）、防 SSRF 护栏与 JSONPath 断言

> **场景痛点**：团队存在大量跨语言微服务接口（Go / Python / Node.js）、第三方 Webhook 探活或定时运维回调，若为每个 HTTP 调用都手写 Java `JobHandler` 并引入额外 HTTP 客户端既繁琐又容易埋下 SSRF 打穿内网、明文 Token 落库泄露、以及 HTTP `200 OK` 但业务码失败却误判成功的安全与稳定性隐患。

### 最小安全启用配置（复制即用）

出于最小权限安全原则，内置 `ateng.http` 处理器默认关闭（`enabled: false`）；推荐在专用出口节点上开启并配置独立 `WorkerGroup` 隔离出网流量：

```yaml
ateng:
  job:
    http-job:
      enabled: true
      worker-group: http-egress          # 仅部署了该出口组的节点认领 HttpJob
      connect-timeout: 5s
      read-timeout: 30s
      max-redirects: 5
      max-response-body-bytes: 1048576   # 默认 1 MiB 上限防大响应体 OOM
      ssrf:
        allow-cidrs:
          - 10.20.0.0/16                 # 按需放行受信任内网微服务网段
        allow-hosts:
          - "*.svc.cluster.local"        # 支持精确主机名或子域前缀，禁止纯 "*"
        block-cloud-metadata: true       # 默认强拦截云厂商元数据地址，不受宽泛白名单豁免
```

### 动态创建并触发带 `${ENV_VAR}` 与确定性 JSONPath 断言的 HTTP 任务

```java
HttpJobParams params = HttpJobParams.builder("https://billing.svc.cluster.local/v1/reconcile")
        .method("POST")
        .queryParams(Map.of("env", "prod", "token", "${BILLING_QUERY_TOKEN}"))
        .headers(Map.of(
                "Authorization", "Bearer ${BILLING_API_TOKEN}",
                "X-Api-Key", "${BILLING_API_KEY}",
                "X-App", "ateng-job"
        ))
        .body("{\"mode\":\"daily\"}")
        .expectedStatusRange(200, 299)
        .assertions(List.of(
                JsonPathAssertion.of("$.code", "==", 0),
                JsonPathAssertion.of("$.status", "==", "OK"),
                JsonPathAssertion.of("$.items.length()", ">=", 1),
                JsonPathAssertion.of("$.items[*].state", "==", "DONE"),
                JsonPathAssertion.notNull("$.traceId")
        ))
        .build();

jobClient.createDefinition(
        CreateJobDefinitionRequest.builder("daily-billing-reconcile", HttpJobHandler.HANDLER_NAME)
                .workerGroup("http-egress")
                .triggerType(TriggerType.CRON)
                .triggerConfig("{\"cron\":\"0 0 2 * * ?\",\"timeZone\":\"Asia/Shanghai\"}")
                .defaultParams(jobJsonCodec.toJson(params))
                .maxRetries(2)
                .build()
);
```

### 预期输出、脱敏日志与落库形态

- **零脏定义建档**：`ateng.http` 作为通用内置模板处理器，启动期不会在 `ateng_job_definition` 中写入空白同名定义，但会在 `GET /ateng-job/api/v1/handlers` 自动暴露标准 Draft 2020-12 参数 Schema；
- **凭证零落盘与日志自动脱敏**：`ateng_job_definition.default_params` 与 `ateng_job_execution.params_snapshot` 永久保留原始 `${BILLING_API_TOKEN}` 占位符，仅在执行期内存替换；执行日志自动将 `Authorization`、`Cookie`、`X-Api-Key`、`*Secret*`/`*Token*` 请求头及敏感查询参数脱敏为 `***`，并擦除响应预览与异常消息中的已解析明文；
- **防 SSRF 纵深拦截**：每次建连与每一次 `301`/`302`/`303`/`307`/`308` 重定向前均执行实时全量 DNS 解析，阻断回环、私有内网、链路本地、云厂商元数据（`169.254.169.254` 等）、多播及保留地址段，跨域重定向自动剥离敏感头；命中拦截后抛出不可重试的 `SSRF_BLOCKED`（短路进入终态 `FAILED`，不消耗业务重试）；
- **确定性 JSONPath 断言闭环**：支持 `$`、`.a.b`、`['a.b']`、`[0]`、`[*]`、`.length()` 以及 `==`/`!=`/`>`/`>=`/`<`/`<=`/`contains`/`regex`/`exists`/`notNull` 共 10 类操作符；断言失败时在执行日志与 `error_message` 中明确输出失败路径、期望值与实际值（如 `path=$.status, op===, expected="OK", actual="PENDING"`），并按定义配置的 `maxRetries` 触发退避重试。

## 5. `BROADCAST` 全节点广播执行模式与父子轻聚合

> **场景痛点**：清理各实例 JVM 本地缓存、刷新节点配置快照或巡检本机磁盘等全节点作业，如果按默认 `CLUSTER` 模式只会被单个节点抢占执行；而如果简单平铺为 N 条互不关联的任务，控制台刷屏、看不到整体进度且多节点同故障会引爆告警风暴。

### 最小配置与代码示例（复制即用）

1. **通过 `@AtengJob` 声明首次建档即为广播模式**（或通过 `JobClient` / 控制面 `POST/PUT /definitions` 指定 `executionMode = BROADCAST`）：

```java
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.spring.annotation.AtengJob;

@AtengJob(
        name = "local-cache-refresh",
        workerGroup = "catalog",
        executionMode = ExecutionMode.BROADCAST,
        cron = "0 */15 * * * *",
        zoneId = "Asia/Shanghai",
        description = "每 15 分钟向全部在线节点广播刷新本地二级缓存"
)
public JobResult refreshLocalCache(JobContext ctx) {
    ctx.log().info("开始刷新当前节点本地缓存");
    return JobResult.ok("refreshed");
}
```

2. **通过 `JobClient` 触发广播、查看父子进度或重跑**：

```java
// 手动触发一次全节点广播，返回父汇总 JobExecution（executionKind = BROADCAST_PARENT）
JobExecution parent = jobClient.triggerDefinition("local-cache-refresh");

// 查询该轮广播下全部定向子执行（executionKind = BROADCAST_CHILD）
List<JobExecution> children = jobClient.findChildExecutions(parent.id());

// 重跑父实例：按当前最新在线节点快照重新扇出；单独重跑子实例：沿用原 targetNodeId（节点离线抛 TARGET_NODE_OFFLINE）
JobExecution rerunParent = jobClient.rerunExecution(parent.id());
```

3. **通过控制面 REST API 查询父子聚合进度**：

```bash
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/children"
```

预期返回 `ExecutionChildrenResponse` 聚合进度与各节点明细：

```json
{
  "parentExecutionId": "01940000-0000-7000-8000-000000000001",
  "parentStatus": "SUCCEEDED",
  "parentExecutionKind": "BROADCAST_PARENT",
  "total": 3,
  "pending": 0,
  "running": 0,
  "succeeded": 3,
  "failed": 0,
  "cancelled": 0,
  "discarded": 0,
  "items": [
    {
      "id": "01940000-0000-7000-8000-000000000002",
      "executionKind": "BROADCAST_CHILD",
      "targetNodeId": "catalog-node-1",
      "parentExecutionId": "01940000-0000-7000-8000-000000000001",
      "status": "SUCCEEDED",
      "resultSummary": "refreshed"
    }
  ]
}
```

### 预期响应、落库形态与四项硬边界

- **父子轻聚合落库与槽位记账**：
  - 触发瞬间创建 1 条父汇总 `JobExecution`（`execution_kind = BROADCAST_PARENT`），活跃期在 `ateng_job_execution_active` 保持 `status = 'RUNNING'`、`lease_owner = NULL`、`lease_until = NULL`，不被 `WorkerNode` 认领也不被租约巡检误回收；若为延迟触发（`delay` / 未来 `scheduledAt`）或定义级槽位已被前序占满（`QUEUE` / `CANCEL_PREVIOUS` 等待前序退出 / `CONCURRENT` 满额），则先以 `status = 'PENDING'` 驻留热表排队（支持 `RESCHEDULE_IF_PENDING` 改期），待到期且获槽后按最新在线节点快照原子扇出 N 条 `BROADCAST_CHILD` 子执行（填写 `target_node_id`、`parent_execution_id`、`root_execution_id`）；
  - `ateng_job_definition.running_count` **仅对父汇总实例增减（1 轮广播占 1 槽位）**，子执行直接跳过定义级配额按 `target_node_id` 并发认领；
  - 全部子执行进入终态后原子收口父实例（全成功 → `SUCCEEDED`，任一失败 → `FAILED`，全取消 → `CANCELLED`），写入聚合摘要（如 `total=3, succeeded=3, failed=0, cancelled=0`）并释放父级 `running_count`。
- **四项极端边界保障**：
  1. **0 在线节点**：触发瞬间无在线可执行节点时，父执行直接落盘终态 `FAILED`（`errorCode = NO_ONLINE_WORKERS`）并纳入定义级防风暴告警，`FIXED_DELAY` 自动回填下次触发时刻不停摆；
  2. **子执行严禁跨节点漂移**：若目标节点变为 `OFFLINE` 或不存在，滞留 `PENDING` 或租约过期的子执行绝不被其他节点认领，巡检自动收口为 `FAILED`（`errorCode = TARGET_NODE_OFFLINE`）并驱动父汇总正常收口；
  3. **按父汇总聚合告警**：子执行终态绝不单独触发 `ALERT_TRIGGERED`，仅在父实例收口时按定义级三阶防风暴规则评估一次；
  4. **级联取消与父/子重跑**：取消活跃父实例原子级联取消全部活跃子实例；重跑父实例按最新在线节点集重新扇出；单子重跑沿用原 `target_node_id`，若目标节点已离线返回 RFC 9457 `409 TARGET_NODE_OFFLINE`。

## 6. `ExclusionCalendar` 业务排除日历与 Cron 预演联动

> **场景痛点**：结算、对账、推送等周期任务需要在法定节假日、周末或深夜发布封窗期间暂停自动触发；手工改写复杂 Cron 表达式极易出错，临时手动停用又常忘记恢复。通过 `ExclusionCalendar`（业务排除日历），可将结构化排除规则与 `JobDefinition` 解耦复用，且支持平台级 `global` 公共节假日日历与租户专属覆盖。

### 最小配置与代码示例（复制即用）

1. **通过 `JobClient` 创建排除日历并绑定至周期定义**：

```java
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import java.time.ZoneId;
import java.util.List;

// 1. 创建平台级 global 公共日历（覆盖 4 类可组合规则：固定日期、精确区间、星期、跨午夜每日时段）
jobClient.createCalendar(
        CreateExclusionCalendarRequest.builder("cn-holidays-2026")
                .global()
                .displayName("2026 中国法定节假日与深夜封窗")
                .zoneId("Asia/Shanghai")
                .rules(new ExclusionCalendarRules(
                        List.of("2026-05-01", "2026-10-01", "2026-10-02"),
                        List.of(new ExclusionCalendarRules.DateTimeRange(
                                "2026-06-18T00:00:00", "2026-06-18T04:00:00")),
                        List.of("SATURDAY", "SUNDAY"),
                        List.of(new ExclusionCalendarRules.DailyTimeWindow("22:00:00", "06:00:00"))
                ))
                .build()
);

// 2. 创建周期定义并绑定 calendarKey（CRON / FIXED_RATE / FIXED_DELAY 均自动生效）
jobClient.createDefinition(
        CreateJobDefinitionRequest.builder("daily-settlement", "settlement-handler")
                .cron("0 0 9 * * *", ZoneId.of("Asia/Shanghai"))
                .calendarKey("cn-holidays-2026")
                .build()
);
```

2. **通过控制面 REST API 预览剔除排除窗口后的未来触发时刻与年度节假日导入导出**：

```bash
# 预览绑定排除日历后的未来 5 次合法触发时刻
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{"expression":"0 0 9 * * *","zoneId":"Asia/Shanghai","count":5,"calendarKey":"cn-holidays-2026"}' \
  "http://localhost:8080/ateng-job/api/v1/cron/preview"

# 导出与批量导入年度法定节假日 JSON
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/calendars/export?includeGlobal=true"
```

### 预期响应、落库形态与治理不变量

- **租户优先于 `global` 复用**：日历持久化在 `ateng_job_calendar`（唯一键 `(tenant_id, calendar_key)`）。调度计算与 `POST /cron/preview` 解析 `calendarKey` 时优先匹配当前 `tenantId`，未命中自动回落平台级 `global` 域；普通租户对 `global` 日历只读（`readOnly = true`），修改/删除/导入 `global` 域强制要求 `ateng-job:tenant:admin`（否则返回 `403 PERMISSION_DENIED`）。
- **周期跳过与人工不阻拦**：仅自动周期调度（`CRON` / `FIXED_RATE` / `FIXED_DELAY`，含 `FIXED_DELAY` 终态回填）命中排除窗口时自动跃迁前推至下一合法时刻（内置 **366 天 / 1000 次**探查上限防死循环，超限则将 `next_fire_at` 置空暂停推进并记录 `WARN` 日志）；人工手动触发、人工重跑与业务 `ONE_SHOT` 显式入队不受排除日历阻拦。
- **引用删除保护与规则变更联动重算**：任意 `JobDefinition.calendar_key` 有效引用该日历（含跨租户引用 `global`）时，尝试删除返回 RFC 9457 `409 CALENDAR_IN_USE`；更新日历规则后，所有受影响的启用中周期定义立即同步重算 `next_fire_at`。

## 7. `DefinitionRevision` 变更审计、字段 Diff 与一键回滚

> **场景痛点**：生产环境中多人协作调整任务 Cron、重试次数、广播模式或排除日历时，一旦出现误配，往往无从追溯“谁在何时改了哪个字段”，手工回填旧参数也极易二次出错。`DefinitionRevision` 以 Append-Only 方式同事务留痕每次受管配置变更，并支持基于乐观锁一键安全回滚。

### 最小配置与代码示例（复制即用）

1. **通过 `JobClient` 查询修订历史、查看字段 Diff 与一键追加式回滚**：

```java
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;

// 1. 分页倒序查询某定义的变更历史（含字段级 diffSummary）
PageResult<DefinitionRevision> revisions = jobClient.queryDefinitionRevisions("daily-settlement", 1, 20);

// 2. 基于乐观锁一键回滚至历史版本 1，并记录回滚原因
RollbackDefinitionResult rolled = jobClient.rollbackDefinition(
        RollbackJobDefinitionRequest.builder("daily-settlement", 1L)
                .expectedVersion(currentDefinition.version())
                .reason("回退误配参数，恢复至版本 1")
                .updatedBy("sre-lead")
                .build()
);
```

2. **通过控制面 REST API 查询修订历史、单版本详情与执行回滚**：

```bash
# 分页查询定义变更历史（按 revisionNo 倒序，可选 action 过滤）
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-settlement/revisions?page=1&size=20"

# 查询版本 1 的完整 22 项受管配置快照与字段级 Diff
curl -X GET \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-settlement/revisions/1"

# 一键回滚至版本 1（复用 ateng-job:definition:write，零新增权限码）
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{"version":2,"reason":"紧急恢复至稳态版本 1"}' \
  "http://localhost:8080/ateng-job/api/v1/definitions/daily-settlement/revisions/1/rollback"
```

### 预期响应、落库形态与治理不变量

- **同事务 Append-Only 留痕与运行态零污染**：仅在 `JobDefinition` 受管配置写路径（`CREATE` / `UPDATE` / `ENABLE` / `DISABLE` / `ROLLBACK`，涵盖代码首次自动建档、编程式 `JobClient` 与控制台）同事务向 `ateng_job_definition_revision` 追加 1 条不可变版本记录（定义内 1-based 单调递增 `revision_no`，完整覆盖含 `executionMode` 与 `calendarKey` 在内的 22 项受管字段）；高频调度扫描与执行运行刷新的 `next_fire_at`、`last_fire_at`、`running_count`、`consecutive_failures` 等运行态列绝不写入审计表。
- **追加式安全回滚与日历联动**：回滚至版本 `R` 基于乐观锁 `version` 写回目标版本受管配置（版本冲突返回 RFC 9457 `409 VERSION_CONFLICT` 拒绝覆盖），启用中定义自动叠加当前生效 `ExclusionCalendar` 重算 `next_fire_at`，并在版本链末尾追加一条 `action = ROLLBACK`、`rollbackFromRevision = R` 的新记录，绝不删改既有审计史。
- **零新增权限原子与低冲击 Retention**：查看历史复用 `ateng-job:read`，执行回滚复用 `ateng-job:definition:write`，并同时核验当前定义与目标快照的 `workerGroup` 均处于主体 `allowedWorkerGroups` 许可范围内（防止借回滚跨组越权）；Retention 自动清理按 `ateng.job.retention.definition-revision-max-count`（默认 `100`）对每定义小批量最旧优先裁剪。

## 下一步

- 深入了解 4 态并发防重叠、退避重试、宕机 Failover 与时钟校准 → [并发控制、重试超时与自愈](./resilience-and-concurrency.md)
- 在可视化控制台操作定义、重跑与消费 50,000 行实时 SSE 日志 → [可视化控制台使用指南](./console-guide.md)
- 查看 `@AtengJob` 全部 23 项属性与 DTO 动态表单 → [`@AtengJob` 注解与任务模型](./job-annotations.md)
