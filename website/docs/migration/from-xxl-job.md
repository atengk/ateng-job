# 从 XXL-JOB 2.4 / 3.x 迁移

> **场景痛点**：团队希望摆脱 XXL-JOB 的 GPL-3.0 传染风险、单行悲观锁 `xxl_job_lock` 瓶颈、仅官方 MySQL 支持、独立 FreeMarker/`xxl-sso` 后台以及易随 Pod 销毁丢失的本地磁盘日志。

## 核心 API 前后对照

| XXL-JOB 2.4 / 3.x | AtengJob | 说明 |
| :--- | :--- | :--- |
| `@XxlJob("orderSync")` | `@AtengJob(name = "order-sync", ...)` | 方法签名直接支持 `(JobContext)` 或 `(JobContext, 强类型 DTO)` |
| `XxlJobHelper.getJobParam()`（手写 JSON 反序列化） | 强类型 `record` DTO 入参 | 框架自动反序列化并由 `victools` 推导控制台动态表单 |
| `XxlJobHelper.log("...")` | `ctx.log().info("...")` | 脱离本地磁盘，经 `JobLogStore`（JDBC / Loki / S3）攒批落盘并实时 SSE 推流 |
| `XxlJobHelper.handleFail("...")` / `ReturnT.FAIL` | `return JobResult.failed("CODE", "原因")` 或抛异常 | 致命异常可配置直接短路跳过重试 |
| `BROADCAST` 广播路由 | `@AtengJob(executionMode = ExecutionMode.BROADCAST)` | 已交付父子轻聚合全节点广播、防跨节点漂移与单节点定向重跑 |
| `XxlJobHelper.getShardIndex()` / `getShardTotal()` | **诚实说明**：动态分片按路线图演进 | M3 交付父子 `JobExecution` 树 `DynamicSharding`（当前可拆分为带分区参数的 `JobDefinition`） |
| `childJobId` 串行串联 | M3 `WorkflowDag` 编排（当前可在终态调用 `client.enqueue(...)`） | M3 支持并行汇聚、条件分支与断点续跑 |

## 代码迁移前后示例

### 迁移前（XXL-JOB）

```java
@Component
public class OrderSyncXxlJob {

    @XxlJob("orderSyncHandler")
    public void syncOrder() throws Exception {
        String rawParam = XxlJobHelper.getJobParam();
        OrderSyncParam param = objectMapper.readValue(rawParam, OrderSyncParam.class);
        XxlJobHelper.log("开始同步订单批次: {}", param.batchNo());
        try {
            orderService.sync(param.batchNo());
            XxlJobHelper.handleSuccess("synced:" + param.batchNo());
        } catch (Exception ex) {
            XxlJobHelper.log(ex);
            XxlJobHelper.handleFail(ex.getMessage());
        }
    }
}
```

### 迁移后（AtengJob）

```java
public record OrderSyncParam(
    @JsonPropertyDescription("业务批次号") @NotBlank String batchNo
) {}

@Component
public class OrderSyncJob {

    @AtengJob(
        name = "order-sync",
        displayName = "订单批次同步",
        cron = "0 */10 * * * *",
        zoneId = "Asia/Shanghai",
        enabled = false, // 灰度期间先设为暂停，核验后在线开启
        overlappingPolicy = OverlappingPolicy.SKIP,
        maxRetries = 1
    )
    public JobResult syncOrder(JobContext ctx, OrderSyncParam param) {
        ctx.log().info("开始同步订单批次: {}", param.batchNo());
        orderService.sync(param.batchNo());
        return JobResult.ok("synced:" + param.batchNo());
    }
}
```

## 依赖与配置清理对照

1. **移除** `xxl-job-core` 依赖及 `xxl.job.admin.addresses`、`xxl.job.executor.*` 配置；
2. **新增** `ateng-job-spring-boot-starter`（同库嵌入式，零额外 Admin 进程）或 `ateng-job-worker-spring-boot-starter`（跨库零 DB 微服务单向长轮询接入独立 `ateng-job-server`），均无需本地日志目录挂载；
3. **保留业务幂等性与分片过渡策略**：原 XXL-JOB 广播任务可直接切换为 `@AtengJob(executionMode = ExecutionMode.BROADCAST)`；若存量任务重度依赖静态分片下标（`getShardIndex`），当前可拆分为多条带业务分区参数的 `JobDefinition`（或平滑衔接 M3 `DynamicSharding`）。

## 预期收益与落库变化

- 下线独立 `xxl-job-admin` 进程与 `xxl_job_user` 独立账号表，控制台随业务 JAR 内置或通过免登 `iframe` 融入现有管理后台；
- 数据库锁竞争从全局单行 `xxl_job_lock FOR UPDATE` 升级为 PostgreSQL / MySQL 8 / MariaDB 原生 `FOR UPDATE SKIP LOCKED`；
- Pod 缩容重启不再丢失未归档的执行日志。
