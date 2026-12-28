# 并发控制、重试超时与自愈机制

> **场景痛点**：在真实生产环境中，定时任务往往面临四大稳定性杀手——慢任务未跑完新一轮又到来打爆下游、服务停机恢复后瞬间补发上百次引发雪崩、某台执行节点突然 `OOMKill` 导致任务永远卡死在 `RUNNING`、以及多节点时钟偏移引发误判租约过期。本页系统说明 AtengJob 内核如何逐一化解这些风险。

## 1. `OverlappingPolicy` 四态并发裁决与原子配额

当同一 `JobDefinition` 的前一次 `JobExecution` 尚未到达终态而新一轮触发时刻到来时，调度器严格按以下 4 种策略裁决，并由定义行上的原子计数器 `running_count` 守住并发上限：

| 策略 | 行为机制 | 冷表留痕 / 告警 | 典型适用场景 |
| :--- | :--- | :--- | :--- |
| **`SKIP`（默认）** | 跳过本次触发，保护下游不被慢任务重入打爆 | 在冷表写入一条 `DISCARDED` 记录，**不计入失败，不触发告警** | 绝大多数状态巡检、数据同步、缓存预热任务 |
| **`QUEUE`** | 将新触发放入 `PENDING` 排队等待；受 `maxQueueSize` 背压约束（超队列上限则丢弃为 `DISCARDED`） | 排队进入正常执行；超队列记 `DISCARDED` | 不允许并发但必须按序补跑的账务处理 |
| **`CONCURRENT`** | 允许多个实例并行执行；可通过 `maxConcurrency`（`0` 为不限）限制单定义并发上限 | 超出定义级 `maxConcurrency` 时记 `DISCARDED` | 相互独立的分片/批次计算任务 |
| **`CANCEL_PREVIOUS`** | 向仍在运行的旧实例双表置位协作取消信号（`cancel_requested=1`），并在旧槽位释放后接续运行新实例 | 前序按协作取消收口 `CANCELLED` | 只需保留最新一次计算结果的全量索引刷新 |

> **原子配额与自愈**：`ateng_job_definition.running_count` 在任务进入活跃/终态同事务内原子增减，避免多副本高并发下超发；若极端异常导致计数偏差，调度器的租约巡检循环（`lease-sweep-interval`）会自动按活跃表真实行数校正 `running_count`。

## 2. `MisfirePolicy` 漏跑补偿策略

当调度器因发版停机、数据库短暂抖动或人工暂停后恢复，导致 `now - next_fire_at > misfireThresholdMs`（默认 `60,000ms`）时，引擎按 `misfirePolicy` 推进触发游标：

| 策略 | 推进规则 | 适用场景 |
| :--- | :--- | :--- |
| **`IGNORE`（默认）** | 丢弃过期窗口，直接将 `next_fire_at` 快进至当前时刻之后的下一个合法触发点 | 监控心跳、高频轮询、重启瞬间无需补跑的任务 |
| **`FIRE_ONCE`** | **合并补发一次**（无论错过 2 次还是 200 次都仅补发 1 次），并将 `next_fire_at` 推进到下一未来时刻 | 日终对账、周期报表等具备业务幂等性且不可漏跑的任务 |

## 3. 业务重试退避与致命异常双短路

AtengJob 将**业务异常重试**与**节点宕机 Failover** 严格解耦：

- **默认保守护栏**：`maxRetries` 默认为 **`0`**（保护非幂等任务不会在未知状态下被重复执行）；
- **指数退避与抖动**：开启重试（`maxRetries > 0`）后，第 $k$ 次重试延迟按 `retryBackoffMs * 2^(k-1)` 计算（默认基准 `5,000ms`），叠加 **±20% 随机抖动**防止集群惊群，单次退避封顶 **1 小时**；
- **分段留痕**：重试不新建 `execution_id`，而是将原实例退回 `PENDING` 并递增 `attempt`（`1 → 2 → ...`），保留每一次尝试各自独立的结构化执行日志；
- **致命异常双短路机制（立即终态 `FAILED`，跳过剩余重试）**：
  1. **任务内显式抛出 `NonRetryableJobException`**：可携带自定义 `errorCode`（如 `"ORDER_NOT_FOUND"`）；
  2. **全局配置 `ateng.job.worker.fatal-exceptions`**：命中类或其子类的异常一律直接短路进入终态。

```yaml
ateng:
  job:
    worker:
      fatal-exceptions:
        - java.lang.IllegalArgumentException
        - com.example.billing.InvalidAccountException
```

## 4. `ExecutionLease` 心跳租约与宕机 Failover

Worker 节点认领某条 `JobExecution` 后，会在活跃热表写入独占租约凭证 `lease_owner = nodeId` 与 `lease_until = now + leaseDuration`（默认 `60s`）：

1. **周期批量续期与取消信号拉取**：Worker 每隔 `heartbeat-interval`（默认 `15s`，建议 `≤ lease-duration / 3`）批量向数据库续期本节点全部在途执行，并同步拉回最新的 `cancel_requested` 标志；
2. **过期租约回收巡检**：任意 `scheduler.enabled=true` 的存活节点每 `lease-sweep-interval`（默认 `15s`）扫描 `lease_until < now` 的超时记录；
3. **自动重派或受控失败**：
   - 若 `failover_attempts < failover_max_retries`（默认 `1`），原子清空 `lease_owner`、将状态回拨为 `PENDING`、递增 `failover_attempts` 与 `attempt` 并触发唤醒，由集群任意健康节点接管执行；
   - 若对某任务要求**严格至多一次**，在 `@AtengJob(failoverMaxRetries = 0)` 或控制台将其置 `0`，租约过期后直接归档终态 `FAILED (error_code = 'LEASE_EXPIRED')`。

## 5. 硬超时宽限与协作式取消

- **硬超时（`timeoutMs`）**：当任务运行超过定义配置的 `timeoutMs`（`> 0`）时，引擎立即将上下文取消标志置位并中断工作线程，同时进入 **`timeout-grace-period`（默认 `5s`）** 宽限期等待任务体清理资源；宽限期耗尽仍未返回，强制落盘终态 `FAILED (error_code = 'TIMEOUT')` 并立即释放 `Semaphore` 并发槽位与 `running_count`；
- **协作式取消最佳实践**：长循环或批处理任务应在每个批次边界检查 `ctx.isCancelled()`，优雅保存检查点并快速退出：

```java
@AtengJob(name = "batch-archive", timeoutMs = 300_000L)
public JobResult archive(JobContext ctx) {
    int processed = 0;
    while (hasNextBatch()) {
        if (ctx.isCancelled()) {
            ctx.log().warn("收到协作取消信号，已在第 {} 条安全中断", processed);
            return JobResult.failed("CANCELLED", "协作取消安全退出");
        }
        processed += processOneBatch();
    }
    return JobResult.ok("archived=" + processed);
}
```

## 6. `DatabaseSyncedClock` 分布式时钟校准

多副本集群若依赖各宿主机本地 `System.currentTimeMillis()`，NTP 偏移数秒即可引发提前误杀租约或触发时刻紊乱。AtengJob 默认开启 **`DatabaseSyncedClock`**（`ateng.job.clock.db-synced: true`）：

- **单调无锁读取**：读路径零锁直读 `volatile CalibrationState` 并结合 `System.nanoTime()` 单调推进，不受宿主机系统时间回拨影响；
- **半 RTT 折中补偿**：每 `refresh-interval`（默认 `1m`）通过目标方言 `currentTimestampSql()` 查询一次数据库时间，以查询耗时一半补偿网络延迟；
- **异常跳变 3 次确认保护**：若单次采样相对预期值偏差超过 `max-jump-threshold`（默认 `5m`），不会立刻接受跳变（防数据库瞬时异常或读错从库造成大规模误判租约过期），仅在**连续 3 次采样落入同一新时间窗口**后才接受新基线，并提供 `currentOffsetMillis()`、`rejectedJumpCount()` 与 `isCalibrated()` 诊断方法。

## 7. 预期落库与自愈审计形态

任务在经历退避重试、宕机租约接管或硬超时取消后，`ateng_job_execution` 与 `ateng_job_execution_active` 的关键列呈现如下可追溯形态：

```sql
-- 查询某次任务经历 1 次业务失败重试 + 1 次节点宕机接管后最终成功的审计留痕
SELECT id, status, attempt, max_retries, failover_attempts,
       node_id, error_code, result_summary
FROM ateng_job_execution
WHERE definition_key = 'order-timeout-close'
ORDER BY created_at DESC LIMIT 3;
```

```text
id                                   | status    | attempt | max_retries | failover_attempts | node_id    | error_code      | result_summary
-------------------------------------+-----------+---------+-------------+-------------------+------------+-----------------+------------------------
019b7a2c-...-9f1a                    | SUCCEEDED | 2       | 3           | 1                 | node-02    | NULL            | closed=128
019b7a29-...-4e02                    | TIMED_OUT | 1       | 0           | 0                 | node-01    | TIMEOUT         | execution exceeded 60s
019b7a24-...-1c88                    | CANCELLED | 1       | 0           | 0                 | node-03    | CANCELLED       | operator cancelled
```

终态记录写入 `ateng_job_execution` 的同时，`ateng_job_execution_active` 对应热行同步删除（并释放 `running_count` 与活跃 `biz_key` 占用），确保热表体积始终与在途任务数成正比。

## 下一步

- 查看所有调度/执行/时钟参数的默认值与场景模板 → [全量配置参考与场景模板](../reference/configuration.md)
- 实操 3 副本强杀 `SIGKILL` 宕机自愈演练 → [嵌入式多副本集群与 Failover](../deploy/embedded-cluster.md)
