# 动态切片批处理（`DynamicSharding`）

> **场景痛点**：大批量日终对账、历史数据清洗或全量报表计算如果压在单个任务实例上，不仅单机耗时过长、无法利用集群多副本弹性扩容，而且中途某几万条记录偶发异常时只能全量重跑；同时，传统分布式分片框架往往强迫执行器内嵌 H2 或开放节点间直连 RPC 端口。AtengJob 在 M3 基于关系数据库集中式状态机交付**固定两级深度三阶段 Pull 动态切片（`DynamicSharding`）**，所有分片按现有 `ExecutionTransport` 统一拉取，天然支持同库嵌入式与零 DB 跨库微服务，并支持一键不可变「续跑失败分片」。

---

## 1. 三阶段 Pull 状态机与架构红线

`DynamicSharding` 将一次大批量批处理作业拆解为数据库驱动的固定两级深度状态机（`SHARD_PARENT` 顶层汇总与 `SHARD_MAP` / `SHARD_TASK` / `SHARD_REDUCE` 阶段子执行）：

<DocDiagram
  src="/images/diagrams/dynamic-sharding-lifecycle.svg"
  alt="AtengJob M3 DynamicSharding 三阶段 Pull 数据库集中状态机与不可变续跑架构图"
  caption="图 1：DynamicSharding 三阶段 Pull 数据库集中状态机（SHARD_MAP → N × SHARD_TASK → 流式 SHARD_REDUCE）与不可变「续跑失败分片」复用快照机制"
/>

核心架构不变量（详见 [ADR-0012](https://github.com/atengk/ateng-job/blob/main/docs/adr/0012-m3-dynamic-sharding-workflow-dag-and-v003-storage-contracts.md)）：

1. **零 Worker 内嵌数据库、零 Worker 间 RPC**：所有 `SHARD_MAP`、`SHARD_TASK`、`SHARD_REDUCE` 均作为标准 `JobExecution` 落库，经由同一 `ExecutionTransport`（同库 `DirectJdbcTransport` 或跨库 `HttpPullTransport`）由集群在线节点单向拉取执行；
2. **严格两级深度防膨胀**：禁止子分片再嵌套派生子分片；`SHARD_MAP` 先全量校验总分片数（默认上限 `10000`）与单分片入参 UTF-8 字节数（默认上限 `16 KiB`），超限立即以 `SHARD_LIMIT_EXCEEDED` 不可重试失败，绝不写入半成品分片；
3. **跨库幂等分批落盘**：`SHARD_MAP` 依托单列可空唯一索引 `uk_ateng_job_exec_shard_dedup`（对 `(parentExecutionId, shardIndex)` 计算定界 SHA-256）分批落盘（默认每批 `500` 条），即使 `SHARD_MAP` 所在节点中途宕机发生租约 Failover，重跑也不会产生重复分片；
4. **单父作业公平配额与防饥饿两趟认领**：可通过 `shardMaxConcurrency` 限制单个父作业在全集群最多同时运行的 `SHARD_TASK` 数量；调度认领引擎采用「常规任务优先 + 受配额保护分片跟进」两趟策略，避免万片大作业饿死同 `WorkerGroup` 内的普通高优短任务；
5. **父级防风暴告警与单槽位占坑**：`SHARD_PARENT` 仅占用 1 个 `JobDefinition.running_count` 槽位；子分片失败绝不逐片触发告警，仅在父汇总最终收口失败时按 `alertFailureThreshold` / `alertCooldownMs` 最多触发 1 次父级告警。

---

## 2. 复制即用最小代码（`ShardingJobHandler`）

> `ShardingJobHandler<P, S>` 继承自 `JobHandler<P>`，在 Spring Boot 嵌入式与零 DB 跨库 Worker 中都会被自动扫描建档（默认 `executionMode = ExecutionMode.SHARDING`），并自动从顶层入参 `P` 推导控制台 Draft 2020-12 JSON Schema 表单。请勿在 `@AtengJob` 方法注解上填写 `ExecutionMode.SHARDING`（启动期会快速失败并提示改为实现 `ShardingJobHandler`）。

```java
package com.example.billing.job;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.ShardingJobHandler;
import io.github.atengk.job.core.model.JobResult;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class DailyReconcileShardingJob
        implements ShardingJobHandler<DailyReconcileShardingJob.BatchParam, DailyReconcileShardingJob.ShardSlice> {

    public record BatchParam(String bizDate, int partitionCount) {}
    public record ShardSlice(String bizDate, int partitionNo, long startId, long endId) {}
    public record ShardOutput(int partitionNo, long processedCount, BigDecimal amountTotal) {}

    @Override
    public String name() {
        return "daily-reconcile-sharding";
    }

    @Override
    public String displayName() {
        return "日终海量账单动态切片对账";
    }

    @Override
    public Class<BatchParam> parameterType() {
        return BatchParam.class;
    }

    @Override
    public Class<ShardSlice> shardType() {
        return ShardSlice.class;
    }

    @Override
    public int shardMaxConcurrency() {
        // 限制该父作业在全集群最多同时并发执行 4 个分片，防止打满下游账务库
        return 4;
    }

    @Override
    public boolean shardFailFast() {
        // 设为 false 允许其余分片跑完以便后续仅针对失败分片定向续跑
        return false;
    }

    @Override
    public boolean reduceEnabled() {
        return true;
    }

    /** 阶段一（SHARD_MAP）：按实时数据范围动态生成有序分片列表。 */
    @Override
    public List<ShardSlice> map(JobContext ctx, BatchParam params) {
        String bizDate = params != null && params.bizDate() != null ? params.bizDate() : "2026-12-31";
        int total = params != null && params.partitionCount() > 0 ? params.partitionCount() : 8;
        List<ShardSlice> shards = new ArrayList<>(total);
        long step = 100_000L;
        for (int i = 0; i < total; i++) {
            shards.add(new ShardSlice(bizDate, i, i * step + 1, (i + 1) * step));
        }
        ctx.log().info("拆片完成: bizDate={}, totalShards={}", bizDate, shards.size());
        return shards;
    }

    /** 阶段二（SHARD_TASK）：集群任意 Worker 节点并发消费单片并产出受控 JSON 摘要（上限 64 KiB）。 */
    @Override
    public JobResult process(ShardTaskContext<ShardSlice> ctx) {
        ShardSlice slice = ctx.shard();
        ctx.log().info("处理分片 {}/{}: range=[{}, {}]",
                ctx.shardIndex() + 1, ctx.shardTotal(), slice.startId(), slice.endId());

        // 若被协作取消或触发 shardFailFast 止损，及时退出
        if (ctx.isCancelled()) {
            return JobResult.failed("CANCELLED", "分片响应协作取消");
        }

        long processed = 1250L;
        BigDecimal amount = BigDecimal.valueOf(1000L * (slice.partitionNo() + 1));
        String outputJson = String.format(
                "{\"partitionNo\":%d,\"processedCount\":%d,\"amountTotal\":%s}",
                slice.partitionNo(), processed, amount.toPlainString());
        return JobResult.ok("partition=" + slice.partitionNo(), outputJson);
    }

    /** 阶段三（SHARD_REDUCE）：游标分页流式消费全部分片输出，恒定 O(1) 内存汇总。 */
    @Override
    public JobResult reduce(ShardReduceContext ctx) {
        AtomicLong totalRows = new AtomicLong();
        AtomicReference<BigDecimal> grandTotal = new AtomicReference<>(BigDecimal.ZERO);

        // 游标分页（默认每页 200 条）逐片反序列化，万片大作业同样恒定内存
        ctx.forEachOutput(ShardOutput.class, (item, out) -> {
            if (out != null) {
                totalRows.addAndGet(out.processedCount());
                grandTotal.updateAndGet(cur -> cur.add(out.amountTotal()));
            }
        });

        String finalOutput = String.format(
                "{\"succeededShards\":%d,\"totalRows\":%d,\"grandTotal\":%s}",
                ctx.summary().succeeded(), totalRows.get(), grandTotal.get().toPlainString());
        ctx.log().info("流式汇总完成: {}", finalOutput);
        return JobResult.ok("reduced:" + ctx.summary().succeeded() + " shards", finalOutput);
    }
}
```

> **无顶层入参简化基类**：不需要顶层入参 DTO 时，可直接继承 `SimpleShardingJobHandler<S>`（自动将 `parameterType()` 绑定为 `Void.class`）。

---

## 3. 全局配置护栏与定义级策略

### 定义级策略（可在控制台编辑抽屉在线修改，遵循 DB-Wins 与 `DefinitionRevision` 审计）

| 定义字段 | 默认值 | 业务语义 |
| :--- | :---: | :--- |
| `shardMaxConcurrency` | `0`（不限） | 单个 `SHARD_PARENT` 在全集群同时处于 `RUNNING` 态的 `SHARD_TASK` 最大数量（`> 0` 时启用公平配额） |
| `shardFailFast` | `false` | 任一 `SHARD_TASK` 耗尽重试进入终态 `FAILED` 时，是否立即级联取消其余 `PENDING`/`RUNNING` 分片并记录 `SHARD_FAIL_FAST` |
| `shardReduceOnPartialFailure` | `false` | 当部分分片失败但全部子分片均已到达终态时，是否仍触发一次 `SHARD_REDUCE` 容错汇总（需同时开启 `reduceEnabled() == true`） |

<DocShot
  src="/images/screenshots/definition-sharding-form.png"
  alt="任务定义编辑抽屉中的 DynamicSharding 治理参数区"
  caption="图 2：在任务定义编辑抽屉中在线调优 shardMaxConcurrency、shardFailFast 与 shardReduceOnPartialFailure（遵循 DB-Wins 与 DefinitionRevision 审计）"
/>

### 引擎全局护栏配置（`application.yml`）

```yaml
ateng:
  job:
    worker:
      max-output-bytes: 65536              # 单次执行 output_json 最大 UTF-8 字节数（默认 64 KiB）
    sharding:
      max-shards: 10000                    # 单次 SHARD_MAP 允许拆出的最大分片数
      max-shard-payload-bytes: 16384       # 单片入参 JSON 最大 UTF-8 字节数（默认 16 KiB）
      dispatch-batch-size: 500             # SHARD_MAP 分批幂等落盘单批条数
      reduce-page-size: 200                # SHARD_REDUCE 游标分页每页条数（上限 1000）
```

> **受控结构化输出 `output_json` 契约**：`JobResult.okWithOutput(json)` / `JobResult.ok(summary, json)` 仅用于传递指标、批次号或对象存储指针等小体量 JSON 摘要（严禁塞入原始大报文）。超出 `max-output-bytes` 或非法 JSON 时，结算阶段自动截断失败并记录不可重试错误码 `OUTPUT_LIMIT_EXCEEDED`。

---

## 4. 不可变「续跑失败分片」与预期落库/响应形态

当一个大批量动态切片作业仅有少数分片（例如 8 片中的第 2、5 片）因下游抖动进入 `FAILED` 或 `CANCELLED` 终态时，**严禁覆写原失败记录**——可通过 Java `JobClient`、控制面 REST API 或控制台详情抽屉一键发起不可变「续跑失败分片」：

::: code-group

```bash [REST API 续跑失败分片]
curl -X POST \
  -H "Authorization: Bearer YOUR_API_TOKEN" \
  -H "X-Tenant-Id: default" \
  -H "Content-Type: application/json" \
  -d '{"bizKey":"reconcile-2026-12-31-retry-1"}' \
  "http://localhost:8080/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/resume-failed-shards"
```

```java [Java JobClient 续跑失败分片]
JobExecution resumedParent = jobClient.resumeShardingExecution(
        ResumeShardingRequest.builder(failedParentExecutionId)
                .bizKey("reconcile-2026-12-31-retry-1")
                .triggeredBy("ops-alice")
                .build()
);
```

:::

### 预期响应与落库形态

1. **查询分片进度响应**（`GET /ateng-job/api/v1/executions/{parentId}/shards?page=1&size=10`）：

```json
{
  "parentExecutionId": "01940000-0000-7000-8000-000000000001",
  "parentStatus": "FAILED",
  "parentExecutionKind": "SHARD_PARENT",
  "resumedFromExecutionId": null,
  "totalShards": 8,
  "pending": 0,
  "running": 0,
  "succeeded": 6,
  "failed": 2,
  "cancelled": 0,
  "discarded": 0,
  "completed": 8,
  "progressPercent": 100.0,
  "page": 1,
  "size": 10,
  "total": 8,
  "items": [
    {
      "id": "01940000-0000-7000-8000-000000000010",
      "executionKind": "SHARD_TASK",
      "shardIndex": 0,
      "shardTotal": 8,
      "status": "SUCCEEDED",
      "outputJson": "{\"partitionNo\":0,\"processedCount\":1250,\"amountTotal\":1000}"
    }
  ]
}
```

2. **续跑失败分片响应与落库形态**（`POST /ateng-job/api/v1/executions/{parentId}/resume-failed-shards` 返回 HTTP `201 Created`）：

```json
{
  "sourceExecutionId": "01940000-0000-7000-8000-000000000001",
  "execution": {
    "id": "01940000-0000-7000-8000-000000000099",
    "executionKind": "SHARD_PARENT",
    "status": "RUNNING",
    "resumedFromExecutionId": "01940000-0000-7000-8000-000000000001"
  }
}
```

   - 原 `failedParentExecutionId` 及其 8 条子分片记录**永久保持不可变终态**供审计溯源；
   - 新派生的 `SHARD_PARENT` 记录 `resumed_from_execution_id = failedParentExecutionId` 并继承 `root_execution_id`；
   - 原已 `SUCCEEDED` 的 6 个分片直接以不可变终态复用记录写入新父实例下（原样保留 `output_json` 与 `resumed_from_execution_id`，**不写入 `ateng_job_execution_active` 热表，零重算**）；
   - 仅将原 `FAILED` / `CANCELLED` 的 2 个分片写入热表供集群节点拉取补跑；2 片补跑成功后，若启用了 `reduceEnabled()`，引擎自动派发 `SHARD_REDUCE` 一次性流式汇总全部 8 片输出（6 片复用 + 2 片补跑）并回填新父实例 `output_json`，收口为 `SUCCEEDED`。

### 控制台实时分片追踪与「复用快照」可视化体验

<DocShot
  src="/images/screenshots/execution-sharding-failed.png"
  alt="失败 SHARD_PARENT 详情抽屉与分段堆叠进度条"
  caption="图 3：首轮部分失败的 SHARD_PARENT 抽屉——75% 绿 + 25% 红分段堆叠进度条、0-based 分片索引口径与一键「续跑失败分片」入口"
/>

<DocShot
  src="/images/screenshots/execution-sharding-resumed.png"
  alt="续跑成功 SHARD_PARENT 详情抽屉与行内 output_json 预览"
  caption="图 4：不可变续跑派生父实例抽屉——紫色「复用快照」零重算分片、琥珀色「补跑」分片与行内格式化 output_json 折叠预览清晰呈现"
/>

### 前置校验与错误码

| HTTP 状态 | 错误码 | 触发条件 |
| :---: | :--- | :--- |
| `409` | `SHARDING_NOT_RESUMABLE` | 目标非 `SHARD_PARENT`、尚未进入终态、已为 `SUCCEEDED`、`SHARD_MAP` 阶段未成功，或所属定义已切换为非 `SHARDING` 模式 |
| `400` / 运行态 | `SHARD_LIMIT_EXCEEDED` | 拆片数量超过 `max-shards` 或单片入参字节超过 `max-shard-payload-bytes` |
| 运行态 | `OUTPUT_LIMIT_EXCEEDED` | 分片或汇总返回的 `output_json` 非法 JSON 或超出 `max-output-bytes` |

---

## 下一步

- 将 `DynamicSharding` 作业作为单节点嵌入多任务 DAG 编排 → [轻量工作流 DAG 与断点续跑](./workflow-dag.md)
- 一键拉起含 2 个零 DB 分片节点的完整 M3 编排集群 → [M3 编排与全局检索集群实战](../deploy/m3-orchestration.md)
- 在控制台查看分片进度条、逐片 `output_json` 与一键续跑按钮 → [可视化控制台使用指南](./console-guide.md)
