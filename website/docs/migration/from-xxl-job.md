# 从 XXL-JOB 2.4 / 3.x 迁移

> **场景痛点**：团队希望摆脱 XXL-JOB 的 GPL-3.0 传染风险、单行悲观锁 `xxl_job_lock` 瓶颈、仅官方 MySQL 支持、独立 FreeMarker/`xxl-sso` 后台以及易随 Pod 销毁丢失的本地磁盘日志。

## 核心 API 前后对照

| XXL-JOB 2.4 / 3.x | `ateng-job`（M1） | 说明 |
| :--- | :--- | :--- |
| `@XxlJob("orderSync")` | `@AtengJob(name = "order-sync", ...)` | 方法签名直接支持 `(JobContext)` 或 `(JobContext, 强类型 DTO)` |
| `XxlJobHelper.getJobParam()`（手写 JSON 反序列化） | 强类型 `record` DTO 入参 | 框架自动反序列化并由 `victools` 推导控制台动态表单 |
| `XxlJobHelper.log("...")` | `ctx.log().info("...")` | 脱离本地磁盘，经 `JobLogStore` 攒批落盘并实时 SSE 推流 |
| `XxlJobHelper.handleFail("...")` / `ReturnT.FAIL` | `return JobResult.failed("CODE", "原因")` 或抛异常 | 致命异常可配置直接短路跳过重试 |
| `XxlJobHelper.getShardIndex()` / `getShardTotal()` | **诚实说明**：静态广播与动态分片按路线分阶段演进 | M2 提供 `BROADCAST` 广播执行，M3 交付父子 `JobExecution` 树 `DynamicSharding` |
| `childJobId` 串行串联 | M3 `WorkflowDag` 编排（M1 可在终态调用 `client.enqueue(...)`） | M3 支持并行汇聚、条件分支与断点续跑 |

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

### 迁移后（`ateng-job`）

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
2. **新增** `ateng-job-spring-boot-starter`（零额外 Admin 进程，零本地日志目录挂载）；
3. **保留业务幂等性与分片过渡策略**：如果存量任务重度依赖静态分片广播（`getShardIndex`），建议在 M1 阶段将该任务拆分为多条带业务分区参数的 `JobDefinition`（或等待 M2 `BROADCAST` / M3 `DynamicSharding` 插件平滑承接）。

## 预期收益与落库变化

- 下线独立 `xxl-job-admin` 进程与 `xxl_job_user` 独立账号表，控制台随业务 JAR 内置或通过免登 `iframe` 融入现有管理后台；
- 数据库锁竞争从全局单行 `xxl_job_lock FOR UPDATE` 升级为 PostgreSQL / MySQL 8 / MariaDB 原生 `FOR UPDATE SKIP LOCKED`；
- Pod 缩容重启不再丢失未归档的执行日志。
