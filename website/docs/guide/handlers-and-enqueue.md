# `@AtengJob`、动态管控与同事务入队

> **场景痛点**：业务系统既需要用强类型注解零样板声明静态任务，又经常需要在运行期通过 Java 代码动态创建/修改/启停按商家或规则定制的定时任务；同时还要避免业务写库与延迟任务双写不一致、慢任务重入打爆下游以及容器重建导致日志丢失。

## 1. 强类型 DTO 与自动 JSON Schema 动态表单

只需在 `@AtengJob` 方法签名中声明 Java `record` DTO 并标注 Jakarta Validation / Jackson 描述注解，适配层就会通过 `victools` 4.x 自动推导并持久化 **JSON Schema Draft 2020-12**，控制台自动渲染强类型动态表单：

```java
public record OrderTimeoutParam(
    @JsonPropertyDescription("业务订单号") @NotBlank String orderId,
    @JsonPropertyDescription("超时关单原因") String reason,
    @JsonPropertyDescription("是否通知用户") boolean notifyCustomer
) {}

@Component
public class OrderTimeoutJob {

    @AtengJob(
        name = "quickstart-order-timeout",
        displayName = "订单超时自动关单",
        description = "接收同事务延迟入队的关单任务",
        // workerGroup 留空时自动继承 ateng.job.worker-group（默认 default）
        // overlappingPolicy 默认 SKIP，retryBackoffMs 默认 5000ms
        maxRetries = 1
    )
    public JobResult closeOrder(JobContext ctx, OrderTimeoutParam param) {
        ctx.log().info("开始处理超时订单: orderId={}, notify={}", param.orderId(), param.notifyCustomer());
        return JobResult.ok("closed:" + param.orderId());
    }
}
```

<DocShot
  src="/images/screenshots/definition-schema-trigger.png"
  alt="DTO JSON Schema 动态表单触发弹窗"
  caption="图 1：手动触发弹窗——根据 OrderTimeoutParam 自动生成的 JSON Schema 动态表单，支持表单 / 原始 JSON 双向切换"
/>

## 2. 纯 Java 6 位 Cron 解析与显式时区预演

内核内置零依赖 6 位 Cron 解析器（`秒 分 时 日 月 周`，支持 `@daily` / `@hourly` 等宏及周日 `0`/`7` 等价），始终显式传入时区（如 `Asia/Shanghai`），避免跨容器夏令时或默认 UTC 偏移陷阱：

```java
CronExpression cron = CronExpression.parse("0 0 9 * * MON-FRI");
List<Instant> nextFive = cron.preview(
    Instant.parse("2026-12-25T00:00:00Z"),
    ZoneId.of("Asia/Shanghai"),
    5
);
```

在控制台新建/编辑任务定义时，也可实时预演未来 5 次触发时刻：

<DocShot
  src="/images/screenshots/definition-cron-preview.png"
  alt="6 位 Cron 时区预演面板"
  caption="图 2：定义抽屉——输入 6 位 Cron 与 IANA 时区即可实时预览未来 5 次精确触发时间"
/>

## 3. Java `JobClient` 编程动态管理定时任务

> **场景痛点**：多商户结算、动态报表定时导出、租户自定义巡检等业务场景无法在编译期写死 `@AtengJob` 的 Cron 表达式，开发者需要在业务代码中以强类型 API 动态新建、乐观锁更新、启停、删除、手动触发与重跑 `JobDefinition`，而不想绕过内核直接拼装 HTTP 请求或手写 SQL。

AtengJob 将全套动态定义管理能力下沉至纯 Java 内核门面 `JobClient`（Spring Boot 宿主直接注入 `JobClient` Bean；纯 Java 宿主通过 `engine.client()` 获取），与 HTTP 控制面共享完全一致的校验规则、乐观锁与 DB-Wins 语义。通过代码动态创建的定义默认标记 `source = DefinitionSource.API`（区别于注解扫描的 `CODE` 与控制台建档的 `CONSOLE`）。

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

    public JobDefinition registerMerchantSettlement(String merchantId, String cronExpr) {
        // 1. 预演未来 5 次触发时间并前置校验 6 位 Cron 与 IANA 时区
        CronPreviewResult preview = jobClient.previewCron(cronExpr, ZoneId.of("Asia/Shanghai"), 5);

        // 2. 动态新建受管 JobDefinition（幂等场景可直接调用 saveOrUpdateDefinition）
        CreateJobDefinitionRequest createReq = CreateJobDefinitionRequest
                .builder("merchant-settle-" + merchantId, "merchant-settlement-handler")
                .tenantId("tenant-retail")
                .workerGroup("billing")
                .displayName("商户日终结算 - " + merchantId)
                .cron(cronExpr, ZoneId.of("Asia/Shanghai"))
                .defaultParams("{\"merchantId\":\"" + merchantId + "\"}")
                .overlappingPolicy(OverlappingPolicy.SKIP) // 缺省即为 SKIP
                .retryBackoffMs(5_000L)                    // 缺省即为 5000ms
                .updatedBy("merchant-service")
                .build();
        return jobClient.createDefinition(createReq);
    }

    public JobDefinition rescheduleWithOptimisticLock(String merchantId, String newCron) {
        String key = "merchant-settle-" + merchantId;
        JobDefinition current = jobClient.findDefinition("tenant-retail", key).orElseThrow();

        // 3. 基于乐观锁 expectedVersion 精准更新（并发冲突抛出 JobConflictException: VERSION_CONFLICT）
        return jobClient.updateDefinition(
                UpdateJobDefinitionRequest.builder(key, current.version())
                        .tenantId("tenant-retail")
                        .cron(newCron, ZoneId.of("Asia/Shanghai"))
                        .updatedBy("merchant-service")
                        .build()
        );
    }

    public JobExecution triggerAndRerunDemo(String key) {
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

### 预期落库形态与前置护栏

- **落库来源追踪**：`ateng_job_definition.source` 记录为 `API`，`version` 初始为 `1` 且每次 `updateDefinition` / 启停递增；重启应用后严格遵循 **DB-Wins**，不会被代码注解覆盖；
- **列宽与 JSON 前置校验**：所有输入字段在写库前经过 `JobInputValidator` 校验（如 `definitionKey ≤ 128`、`tenantId ≤ 64`、`workerGroup ≤ 64`、`bizKey ≤ 255`、JSON 载荷 `≤ 1 MiB`），违规直接抛出 `JobValidationException`（HTTP 控制面映射为 RFC 9457 `400`），避免依赖不同数据库方言抛出不一致的截断错误；
- **REST 远程管控等价性**：若外部非 Java 系统需要通过 HTTP 管理定时任务，控制面完整提供 `POST/PUT/DELETE /definitions`、`batch-enable` / `batch-disable`、`cancel-by-biz-key` 等 24 个 OpenAPI 3.1.0 端点（详见 [OpenAPI 3.1.0 参考](../api/index.md)）。

## 4. `TransactionalEnqueue` 同事务延迟入队与活跃态 `bizKey`

> **场景痛点**：订单创建事务如果与异步投递延迟消息分离，网络闪断会导致“有订单无超时关单”或“订单回滚但任务仍触发”；并发重复点击还会导致重复入队。

在 Spring `@Transactional` Service 内直接注入 `JobClient` 并调用 `enqueue(...)` 即可共享当前数据库连接与事务上下文：

```java
@Transactional
public String createOrderWithTimeout(String orderId, int delaySeconds) {
    orderRepository.insertPendingOrder(orderId);
    return jobClient.enqueue(
        EnqueueRequest.builder("quickstart-order-timeout")
            .delay(Duration.ofSeconds(delaySeconds))
            .bizKey("order-" + orderId)
            .params(new OrderTimeoutParam(orderId, "timeout-close", true))
            .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING) // 或 RESCHEDULE_IF_PENDING
            .build()
    );
}
```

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

### 活跃态 `bizKey` 行为契约

- **`IGNORE_EXISTING`**：命中活跃 `PENDING` / `RUNNING` 记录时安全返回原 `executionId`，绝不污染外层事务；
- **`RESCHEDULE_IF_PENDING`**：目标为 `PENDING` 时同步更新热冷两表计划时刻与入参快照；若已 `RUNNING` 则抛出 `ExecutionAlreadyRunningException`（控制面返回 `409 EXECUTION_ALREADY_RUNNING`）；
- **原子取消**：`client.cancelByBizKey(defKey, bizKey)`（或控制面 `POST /executions/cancel-by-biz-key`）对 `PENDING` 立即删热表置 `CANCELLED`，对 `RUNNING` 双表置位 `cancel_requested = 1`；
- **终态可重入**：任务进入终态后热表记录已删除，同一 `bizKey` 可立即重新入队；`biz_key` 为 `NULL` 或全空白时允许多行并发写入。

## 5. 并发防重叠、韧性自愈与三阶防风暴告警

- **`OverlappingPolicy`（默认 `SKIP`）**：`SKIP`（仅在冷表记 `DISCARDED`、不告警，默认防止慢任务重入打爆下游）、`QUEUE`（受 `maxQueueSize` 背压与 `running_count` 原子配额约束）、`CONCURRENT`、`CANCEL_PREVIOUS`（先协作取消前序并等槽位归零）；
- **重试与 Failover 解耦**：业务异常重试 `maxRetries` 默认 `0`（保护非幂等业务，退避基准 `retryBackoffMs` 默认 `5000ms`，指数退避 ±20% 抖动上限 `1h`）；节点宕机租约过期 `failoverMaxRetries` 默认 `1`（可显式置 `0` 严格至多一次）；
- **硬超时与协作式取消**：任务体通过 `ctx.isCancelled()` 配合协作中止；硬超时触发中断并在默认 `5s` 宽限期耗尽后强制落盘 `FAILED (error_code = 'TIMEOUT')` 并释放并发槽位；
- **三阶防风暴告警**：连续失败达到 `alertFailureThreshold` 才发出 `ALERT_TRIGGERED`，冷却窗口内累加 `suppressed_alert_count`（集群持久化精确去重），首次 `SUCCEEDED` 清零并发出 `ALERT_RECOVERED`；Spring Boot 默认开启 `ateng.job.alert.log-enabled=true` 将告警/恢复事件留痕至 SLF4J 日志，并可叠加自定义 `ExecutionEventSink` 推送至飞书/钉钉/企微/Webhook。

## 6. 执行历史检索与原生鉴权 SSE 实时日志

任务日志经 `ctx.log().info/warn/error(...)` 自动按 100 行 / 250ms 攒批写入 `ateng_job_execution_log`（复合主键 `(execution_id, attempt, seq)`，默认单次执行 **50,000 行**软上限截断护栏并写入唯一 `SYSTEM` 截断提示）。同时控制面通过 `ateng.job.console.sse-max-active-streams`（默认 `100`）保护单节点 SSE 并发容量，超限时返回 RFC 9457 `503 SSE_CAPACITY_EXCEEDED`。

```bash
# 按 Last-Event-ID (<attempt>:<seq>) 断线续传实时追尾 SSE 日志流
curl -N \
  -H "Accept: text/event-stream" \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Last-Event-ID: 1:2" \
  "http://localhost:8080/ateng-job/api/v1/executions/EXECUTION_ID/logs/stream"
```

预期事件流仅含 `log`（携 `id: <attempt>:<seq>`）、`heartbeat`（保活防代理断开，不覆盖断点）与 `end`（终态排空自动收口）三类事件。控制台使用原生 `fetch() + ReadableStream` + `@tanstack/react-virtual` 虚拟滚动渲染：

<DocShot
  src="/images/screenshots/executions-history.png"
  alt="执行历史与精确到秒时间窗选择器"
  caption="图 3：执行历史页——支持精确到秒 DateTimeRangePicker（近 15m/1h/24h/7d 预设）、多态筛选与来源追踪"
/>

<DocShot
  src="/images/screenshots/execution-sse-logs.png"
  alt="执行详情抽屉与原生 SSE 实时日志终端"
  caption="图 4：执行详情抽屉——切换至「实时日志」页签即可通过原生 fetch() + ReadableStream 消费分级着色、可断点续传的 SSE 结构化日志"
/>
