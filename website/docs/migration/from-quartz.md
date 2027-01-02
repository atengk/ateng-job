# 从 Quartz 迁移

> **场景痛点**：Quartz 虽然支持嵌入式运行，但 11 张强关联 `QRTZ_*` 表、`QRTZ_LOCKS` 全局悲观行锁、脆弱的 Java 类全限定名序列化 `JobDataMap` 以及零控制台/零历史日志体验，常迫使团队在 Quartz 之上反复自建管理表与后台页面。

## 核心概念与表结构对照

| Quartz `v2.5.2` | AtengJob | 迁移收益 |
| :--- | :--- | :--- |
| 11 张 `QRTZ_*` 表（含 `QRTZ_LOCKS`） | 12 张 `ateng_job_*` 热冷、治理与编排表（`V001..V004`） | 彻底消除全局悲观锁争用与 BLOB 序列化隐患，原生内置排除日历、审计回滚、动态切片与工作流 DAG |
| `Job` + `JobDetail` + `CronTrigger` | `@AtengJob` + `JobDefinition` | 代码声明即建档，DB-Wins 在线调参不覆写 |
| `@DisallowConcurrentExecution` | `overlappingPolicy = OverlappingPolicy.SKIP` / `QUEUE` | 支持 4 态裁决与队列上限背压 |
| `JobDataMap`（弱类型 / 类名强绑定） | 强类型 `record` DTO + JSON 快照 | 自动推导控制台动态参数表单 |
| `withMisfireHandlingInstructionDoNothing()` | `misfirePolicy = MisfirePolicy.IGNORE` | 另支持 `FIRE_ONCE` 合并补发 |
| `withMisfireHandlingInstructionFireAndProceed()` | `misfirePolicy = MisfirePolicy.FIRE_ONCE` | 避免重启瞬间暴风雨式补发 N 次 |
| 手写 `JobListener` 落日志表 | 内置 `JobLogStore` + SSE 实时流 | 50,000 行自动裁剪护栏 + Retention 清理 |

## 代码迁移前后示例

### 迁移前（Quartz）

```java
@DisallowConcurrentExecution
public class SettlementQuartzJob implements Job {
    @Override
    public void execute(JobExecutionContext context) {
        String tenant = context.getMergedJobDataMap().getString("tenantCode");
        log.info("执行日终结算: {}", tenant);
        settlementService.run(tenant);
    }
}
// 另需维护 JobDetail、CronTrigger、TriggerListener、DriverDelegate 与自建管理页面……
```

### 迁移后（AtengJob）

```java
public record SettlementParam(
    @JsonPropertyDescription("结算商户编码") @NotBlank String tenantCode
) {}

@Component
public class SettlementJob {

    @AtengJob(
        name = "daily-settlement",
        displayName = "日终结算任务",
        cron = "0 0 2 * * *",
        zoneId = "Asia/Shanghai",
        enabled = false,
        overlappingPolicy = OverlappingPolicy.QUEUE,
        maxQueueSize = 5,
        misfirePolicy = MisfirePolicy.FIRE_ONCE
    )
    public JobResult runSettlement(JobContext ctx, SettlementParam param) {
        ctx.log().info("执行日终结算: {}", param.tenantCode());
        settlementService.run(param.tenantCode());
        return JobResult.ok("settled:" + param.tenantCode());
    }
}
```

## 关键注意点

- **Cron 字段校验**：Quartz 默认 6~7 位（带可选年份），AtengJob 采用纯 Java **6 位秒级 Cron**（`秒 分 时 日 月 周`），迁入时若原表达式含末尾年份字段需去除，并显式指定 `zoneId`（如 `Asia/Shanghai`）；
- **业务一次性延迟任务**：原使用 `SimpleTrigger` 动态建临时 Trigger 的场景，直接改用 `JobClient.enqueue(EnqueueRequest.builder(...).delay(...).bizKey(...).build())` 实现与业务同事务的 `TransactionalEnqueue`。

## 预期落库与运维变化

- 数据库告别 11 张 `QRTZ_*` 强耦合表与 `DriverDelegate` 手工配置；
- 开箱获得运行大盘、执行历史时间窗检索、协作式取消、人工重跑派生新实例与实时 SSE 日志终端。
