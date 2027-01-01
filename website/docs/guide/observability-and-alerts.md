# 可观测性、双通道日志与告警 SPI

> **场景痛点**：任务跑到生产后，仅靠“能跑起来”远远不够——业务 Service 里原本就写满 `log.info(...)`，能否不改一行业务代码就在控制台实时看到？高并发日志如何零主库压力外置至 Loki 3.0+、S3/MinIO、Elasticsearch/OpenSearch 或 ClickHouse 并按需开启跨执行全文检索？如何在 Prometheus + Grafana 中监控任务积压、失败率与耗时 P99？上游 HTTP 请求的 Trace ID 怎么穿过延迟队列传递到异机 Worker？连续失败如何避免半夜连发 500 条告警轰炸？本页完整覆盖 AtengJob 的五层可观测性与告警体系。

## 1. 双通道结构化日志、Logback MDC 桥接与云原生外置存储

AtengJob 执行日志严格脱离执行器本地磁盘，默认通过 `JobLogStore` 接缝攒批落库（默认 `100` 行或 `250ms` 刷盘，跨库远程 Worker 自动 gzip 压缩归口上报），按需可零业务改动四选一外置为 **Grafana Loki 3.0+**（主库零写入 + 纯 JDK WebSocket 尾看）、**S3 / MinIO 热缓冷归**（`.jsonl.gz` 24.8 倍压缩）、**Elasticsearch 8/9（OpenSearch 2/3）** 或 **ClickHouse `MergeTree`**（后两者同步实现 `SearchableJobLogStore`，自动解锁控制台跨 `JobExecution` 全文日志检索；详见 [官方云原生中间件插件指南](./cloud-native-plugins.md)），同时内置两条互补日志采集通道与防回环护栏：

### 通道一：`ctx.log()` 默认镜像到宿主 SLF4J（`mirror-to-slf4j: true`）

- 默认开启，所有 `ctx.log().info/warn/error(...)` 既写入持久化 `JobLogStore`（供控制台 SSE 实时查看），也自动镜像输出至宿主 SLF4J 控制台（Logger 名为 `io.github.atengk.job.engine.execution.<definitionKey>`，带 `[AtengJob]` 标识），本地开发和容器 `stdout` / ELK 采集均可即时看到；
- 若生产环境不需要把任务内日志重复打到应用 stdout，置为 `ateng.job.log.mirror-to-slf4j: false` 即可。

### 通道二：Logback MDC 自动桥接业务 SLF4J 日志（`mdc-bridge-enabled: false`）

业务 `JobHandler` 调用深层 Service 时，Service 内部通常直接使用普通 `org.slf4j.Logger`（而非层层透传 `JobContext`）。开启 Logback MDC 桥接后，**无需改动任何下游 Service 代码**，即可把该次执行线程打印的业务日志与异常堆栈自动汇聚至控制台实时终端：

```yaml
ateng:
  job:
    log:
      mirror-to-slf4j: true     # ctx.log() 同步打到应用终端
      mdc-bridge-enabled: true  # 自动捕获同线程业务 Service 的 SLF4J/Logback 日志
      batch-size: 100
      flush-interval: 250ms
      max-lines-per-execution: 50000
      tail-poll-interval: 500ms
```

**并发安全与防双打/防回环设计**：
1. **虚拟线程原生友好**：底层 `AtengJobMdcAppender` 继承零 `synchronized` 的 `UnsynchronizedAppenderBase`，MDC 仅存放 36 字节的 `atengJobExecutionId`（不缓存大对象，执行完毕立即清理）；
2. **三重护栏杜绝递归与双打**：自动忽略框架内部包前缀（`io.github.atengk.job.*`）、内置轻量 `ThreadLocal<Boolean> IN_APPEND` 重入锁，并经由 `JobContext.appendExternalLog(...)` 单向写入持久化日志通道——即便同时开启 `mirror-to-slf4j: true` 与 `mdc-bridge-enabled: true`，也**绝不会双打或陷入刷盘日志死循环**；
3. **50,000 行截断与 OOM 护栏**：`ExecutionLogBuffer` 采用 `flushLock -> bufferLock` 固定锁序（纯 `ReentrantLock`）；单次执行达到 `max-lines-per-execution`（默认 `50,000` 行）后自动写入唯一 `SYSTEM` 级别截断提示并 O(1) 丢弃后续行；数据库瞬断导致刷盘失败时，回填缓冲上限严格锁定在 `max(batchSize * 8, 2000)` 行，杜绝堆内存溢出。

## 2. Micrometer 9 项内置指标（Prometheus / Grafana）

当类路径存在 `micrometer-core` 且 `ateng.job.metrics.enabled=true`（默认）时，自动装配层无感注册以下 **9 项核心指标**（移除 `micrometer-core` 时零报错自动跳过）：

| 指标名（Micrometer / Prometheus） | 类型 | 标签（Tags） | 监控含义 |
| :--- | :---: | :--- | :--- |
| `ateng.job.worker.active` | `Gauge` | `node_id`, `worker_group` | 当前节点正在执行的在途任务数 |
| `ateng.job.worker.slots.available` | `Gauge` | `node_id`, `worker_group` | 当前节点剩余可用 `Semaphore` 并发槽位数 |
| `ateng.job.enqueued` | `Counter` | `tenant`, `definition`, `worker_group` | 任务入队总数（周期扫描 + 手动 + 同事务延迟） |
| `ateng.job.claimed` | `Counter` | `worker_group` | Worker 节点批量认领任务总数 |
| `ateng.job.execution.duration` | `Timer` | `tenant`, `definition`, `worker_group`, `status` | 任务单次执行耗时分布（P50/P95/P99） |
| `ateng.job.completed` | `Counter` | `tenant`, `definition`, `worker_group`, `status` | 到达终态的任务总数（按 `SUCCEEDED`/`FAILED`/`CANCELLED`/`DISCARDED` 分组） |
| `ateng.job.retried` | `Counter` | `tenant`, `definition`, `worker_group` | 业务异常回拨退避重试总数 |
| `ateng.job.schedule.dispatched` | `Counter` | 无 | 周期调度器推进到期的定义总数 |
| `ateng.job.lease.sweep` | `Counter` | `outcome`（`RECOVERED`/`FAILED`/`CANCELLED`） | 过期租约回收巡检处置计数（突增往往预示某节点频繁宕机或租约过短） |

> **旁路事件插件追加指标**：当按需启用 `ateng-job-plugin-event-webhook`、`ateng-job-plugin-event-kafka`、`ateng-job-plugin-event-rabbitmq`、`ateng-job-plugin-event-rocketmq` 等接缝四事件插件时，共享 `MicrometerEventDeliveryMetrics` 还会按通道（`channel="webhook"|"kafka"|"rabbitmq"|"rocketmq"`）自动注册 **6 项旁路背压观测指标**：`ateng.job.event.queue.size`（Gauge）、`ateng.job.event.enqueued` / `ateng.job.event.delivered` / `ateng.job.event.retried` / `ateng.job.event.dropped`（`reason=queue_full|filtered|closed`）/ `ateng.job.event.failed`（`reason=exhausted|non_retryable|interrupted`）（Counter）及 `ateng.job.event.delivery.duration`（Timer）；宿主也可注册自定义 `EventDeliveryMetrics` Bean 全局接管。

### 常用 PromQL 告警与看板查询范例

```text
# 1. 各工作组近 5 分钟任务失败率
sum by (worker_group) (rate(ateng_job_completed_total{status="FAILED"}[5m]))
/
clamp_min(sum by (worker_group) (rate(ateng_job_completed_total[5m])), 1e-9)

# 2. 各任务定义执行耗时 P95（秒）
histogram_quantile(0.95, sum by (le, definition) (rate(ateng_job_execution_duration_seconds_bucket[5m])))

# 3. 节点并发槽位饱和度（接近 1 表示执行器满载，需扩容或调大 max-concurrency）
ateng_job_worker_active / (ateng_job_worker_active + ateng_job_worker_slots_available)

# 4. 近 10 分钟宕机租约回收告警（大于 0 提示排查节点 OOM/GC/网络抖动）
increase(ateng_job_lease_sweep_total{outcome="RECOVERED"}[10m]) > 0
```

## 3. W3C `traceparent` 与 Micrometer Tracing 跨节点链路追踪

AtengJob 原生支持将上游 HTTP/RPC 请求的分布式追踪上下文穿过关系数据库延迟队列，完整还原到可能运行在另一台 Pod 上的异步 Worker 执行线程：

1. **入队期自动采集（`TraceContextProvider`）**：
   - 若类路径含 `micrometer-tracing` 且存在 `Tracer` Bean，优先由 `MicrometerTraceContextProvider` 从当前活跃 Span 提取标准 W3C `traceparent`（格式严格校验 `00-<32位小写hex>-<16位小写hex>-<2位小写hex>`，拒绝全零 ID）；
   - 无 `micrometer-tracing` 时自动回退从 SLF4J MDC 提取 `traceparent` 或由 `traceId` + `spanId` 组装；
   - 合法 `traceparent` 自动落库至 `ateng_job_execution.trace_parent`（控制台执行历史页支持按 `traceParent` 精准反查）；
2. **执行期独立恢复 MDC**：
   - `atengJobTraceMdcObservationListener`（完全独立于 `micrometer-core`，即便关闭指标或移除 Micrometer 依然生效）在 Worker 开始执行任务前自动将 `traceparent`、`traceId`、`spanId` 写入当前执行线程 MDC，并在执行结束 `finally` 中严格恢复旧值；
   - 业务日志、下游 Feign/RestClient 拦截器与控制台执行记录得以在同一 Trace ID 下端到端串联。

## 4. 启动完成诊断摘要与安全提醒

应用启动完成后，`AtengJobStartupDiagnosticReporter` 会自动输出一行结构化诊断摘要，第一时间核验真实生效的方言、角色与鉴权状态：

```text
INFO  AtengJobStartupDiagnosticReporter - [AtengJob] 启动完成诊断摘要: runMode=EMBEDDED(configured=auto), nodeId=order-pod-1, workerGroup=orders, roles=[SCHEDULER, WORKER, CONSOLE], dialect=postgresql, claimStrategy=POSTGRES_CTE_SKIP_LOCKED, autoMigrate=false, registeredHandlers=6, authMode=spring-security, basePath=/ateng-job, dedicatedDataSource=false
```

如果开启了嵌入式控制台（`ateng.job.console.enabled=true`）但既未启用 Spring Security 软桥接、也未注册 `AtengJobAuthProvider` Bean，系统会回落 `AllowAllAtengJobAuthProvider` 并醒目输出安全提示：

```text
WARN  AtengJobStartupDiagnosticReporter - [AtengJob][SECURITY ADVISORY] 嵌入式控制台当前回落至默认 allow-all 免鉴权模式（basePath=/ateng-job），控制面 REST/SSE 接口未启用内置身份校验；生产环境请通过外层网关/拦截器防护 /ateng-job/api/v1/**，或开启 Spring Security 软桥接（ateng.job.console.auth.spring-security.enabled=true）或注册自定义 AtengJobAuthProvider Bean。
```

## 5. 三阶防风暴告警与 `ExecutionEventSink` 实战

### 三阶防风暴状态机（集群持久化精确去重）

AtengJob 将连续失败计数与冷却截止时间持久化在 `ateng_job_definition` 行中，天然免疫多副本重复告警风暴：

1. **连续失败阈值过滤**：仅当连续失败次数达到 `alertFailureThreshold`（默认 `1`）时发出 `ALERT_TRIGGERED`；
2. **冷却窗口静默与抑制汇总**：在 `alertCooldownMs`（默认 `5m`）内持续失败不重复发告警，而是在数据库精准累加 `suppressed_alert_count`；待冷却窗过期后若仍失败，下一条 `ALERT_TRIGGERED` 会携带累计被抑制次数；
3. **自动恢复闭环**：任务首次重新进入 `SUCCEEDED` 时原子清零连续失败计数，若之前处于告警态则发出 `ALERT_RECOVERED`。

### 全部 7 类领域事件与 13 项载荷字段

`ExecutionEvent` 包含 13 个强类型字段：`type`、`executionId`、`tenantId`、`definitionKey`、`workerGroup`、`handlerName`、`attempt`、`occurredAt`、`summary`、`errorCode`、`errorMessage`、`consecutiveFailures`、`suppressedAlertCount`。

| `ExecutionEventType` | 触发时机 |
| :--- | :--- |
| `EXECUTION_STARTED` | Worker 认领成功并即将开始执行 |
| `EXECUTION_SUCCEEDED` | 执行成功进入终态 `SUCCEEDED` |
| `EXECUTION_FAILED` | 耗尽重试或命中致命异常/超时进入终态 `FAILED` |
| `EXECUTION_CANCELLED` | 人工或 `CANCEL_PREVIOUS` 取消进入终态 `CANCELLED` |
| `EXECUTION_DISCARDED` | `SKIP` 或队列/并发超限丢弃进入冷表 `DISCARDED` |
| `ALERT_TRIGGERED` | 连续失败达阈值且过冷却窗，触发告警通知 |
| `ALERT_RECOVERED` | 告警态任务首次恢复成功，发出恢复通知 |

### 默认 SLF4J 留痕 + 自定义飞书/钉钉/Webhook 告警监听

Spring Boot 默认开启 `ateng.job.alert.log-enabled: true`（自动装配 `LoggingAlertExecutionEventSink`，输出 `[AtengJob][ALERT_TRIGGERED]` / `[AtengJob][ALERT_RECOVERED]` 日志）。生产需要开箱即用的异步背压、防 SSRF Webhook 签名推送或消息队列单向广播时，可直接按需引入全套 4 类官方独立插件：[`ateng-job-plugin-event-webhook`](../reference/configuration.md#_13-webhook-纯-jdk-零-sdk-旁路事件插件-ateng-job-plugin-event-webhook)、[`ateng-job-plugin-event-kafka`](../reference/configuration.md#_14-apache-kafka-旁路事件插件-ateng-job-plugin-event-kafka)、[`ateng-job-plugin-event-rabbitmq`](../reference/configuration.md#_16-rabbitmq-旁路事件插件-ateng-job-plugin-event-rabbitmq) 与 [`ateng-job-plugin-event-rocketmq`](../reference/configuration.md#_17-apache-rocketmq-5-x-旁路事件插件-ateng-job-plugin-event-rocketmq)；宿主亦可任意注册一个或多个自定义 `ExecutionEventSink` Bean（或继承 `AsyncExecutionEventSink` 复用共享有界队列与背压降级基座），自动装配层会通过 **`CompositeExecutionEventSink`** 聚合广播并隔离每个监听器的异常（**旁路通道超时或积压绝不阻塞主调度状态机**）：

```java
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JobAlertConfig {

    @Bean
    ExecutionEventSink webhookAlertSink(AlertWebhookClient webhookClient) {
        return (ExecutionEvent event) -> {
            if (event.type() == ExecutionEventType.ALERT_TRIGGERED) {
                webhookClient.sendMarkdown(
                    "🚨 AtengJob 任务失败告警",
                    String.format(
                        "任务: %s (%s)\n执行ID: %s\n连续失败: %d 次（冷却窗抑制 %d 次）\n错误码: %s\n说明: %s",
                        event.definitionKey(), event.workerGroup(), event.executionId(),
                        event.consecutiveFailures(), event.suppressedAlertCount(),
                        event.errorCode(), event.errorMessage()
                    )
                );
            } else if (event.type() == ExecutionEventType.ALERT_RECOVERED) {
                webhookClient.sendMarkdown(
                    "✅ AtengJob 任务已恢复",
                    String.format("任务 %s 已恢复成功（执行ID: %s，此前连续失败 %d 次）",
                        event.definitionKey(), event.executionId(), event.consecutiveFailures())
                );
            }
        };
    }
}
```
