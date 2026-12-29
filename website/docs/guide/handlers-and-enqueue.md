# 动态管控与同事务延迟（`JobClient` & `TransactionalEnqueue`）

> **场景痛点**：多商户结算、客户自定义定时报表无法在编译期写死 `@AtengJob` 的 Cron 表达式；订单超时关单、异步补偿又必须和业务落库共享同一个数据库事务，杜绝“订单回滚但延迟任务照跑”或重复点击导致重复入队。

AtengJob 将完整的编程式动态定义管控与同事务一次性/延迟入队能力统一下沉至纯 Java 内核门面 **`JobClient`**（Spring Boot 宿主直接注入 `JobClient` Bean；纯 Java 宿主经 `engine.client()` 获取），与控制面 HTTP REST API 共享完全一致的校验规则、乐观锁与 DB-Wins 语义。

## 1. `JobClient` 全量 22 个方法分类速查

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
- **非 Java 远程管控等价性**：外部系统可通过控制面 `POST/PUT/DELETE /definitions`、`batch-enable` / `batch-disable`、`cancel-by-biz-key` 等 24 个 OpenAPI 3.1.0 端点执行等价管控（详见 [OpenAPI 3.1.0 参考](../api/index.md)）。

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

## 下一步

- 深入了解 4 态并发防重叠、退避重试、宕机 Failover 与时钟校准 → [并发控制、重试超时与自愈](./resilience-and-concurrency.md)
- 在可视化控制台操作定义、重跑与消费 50,000 行实时 SSE 日志 → [可视化控制台使用指南](./console-guide.md)
- 查看 `@AtengJob` 全部 22 项属性与 DTO 动态表单 → [`@AtengJob` 注解与任务模型](./job-annotations.md)
