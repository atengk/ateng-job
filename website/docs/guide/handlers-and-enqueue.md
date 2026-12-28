# `@AtengJob`、同事务延迟入队与实时日志

> **场景痛点**：业务落库与延迟任务创建容易发生双写不一致、弱类型 JSON 参数难校验易写错、高耗时任务易重入打爆下游，且容器销毁时本地磁盘执行日志会永久丢失。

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

## 3. `TransactionalEnqueue` 同事务延迟入队与活跃态 `bizKey`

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
- **原子取消**：`client.cancelByBizKey(defKey, bizKey)` 对 `PENDING` 立即删热表置 `CANCELLED`，对 `RUNNING` 双表置位 `cancel_requested = 1`；
- **终态可重入**：任务进入终态后热表记录已删除，同一 `bizKey` 可立即重新入队；`biz_key` 为 `NULL` 或全空白时允许多行并发写入。

## 4. 并发防重叠、韧性自愈与三阶防风暴告警

- **`OverlappingPolicy`**：`SKIP`（仅在冷表记 `DISCARDED`、不告警）、`QUEUE`（受 `maxQueueSize` 背压与 `running_count` 原子配额约束）、`CONCURRENT`、`CANCEL_PREVIOUS`（先协作取消前序并等槽位归零）；
- **重试与 Failover 解耦**：业务异常重试 `maxRetries` 默认 `0`（保护非幂等业务，指数退避 ±20% 抖动上限 `1h`）；节点宕机租约过期 `failoverMaxRetries` 默认 `1`（可显式置 `0` 严格至多一次）；
- **硬超时与协作式取消**：任务体通过 `ctx.isCancelled()` 配合协作中止；硬超时触发中断并在默认 `5s` 宽限期耗尽后强制落盘 `FAILED (error_code = 'TIMEOUT')` 并释放并发槽位；
- **三阶防风暴告警**：连续失败达到 `alertFailureThreshold` 才发出 `ALERT_TRIGGERED`，冷却窗口内累加 `suppressed_alert_count`（集群持久化精确去重），首次 `SUCCEEDED` 清零并发出 `ALERT_RECOVERED`。

## 5. 执行历史检索与原生鉴权 SSE 实时日志

任务日志经 `ctx.log().info/warn/error(...)` 自动按 100 行 / 250ms 攒批写入 `ateng_job_execution_log`（复合主键 `(execution_id, attempt, seq)`，默认单次执行 **50,000 行**软上限截断护栏并写入唯一 `SYSTEM` 截断提示）。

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
