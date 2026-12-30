# `@AtengJob` 注解与任务模型

> **场景痛点**：用代码声明定时或异步任务时，开发者不仅要知道怎么跑起第一个 Hello World，更需要清楚注解全部 23 个属性的语义与默认值、支持哪些方法签名与占位符、4 种触发模式有何区别、如何拿到强类型入参表单以及如何规范写日志与返回执行结果。

## 1. `@AtengJob` 全部 23 项属性速查

`@AtengJob` 标注在任意 Spring Bean 的成员方法上，首次启动发现时会自动在 `ateng_job_definition` 中建档（来源标记为 `DefinitionSource.CODE`）；**入库后严格遵循 DB-Wins，后续重启不会用注解属性覆盖运维在控制台或经由 `JobClient` 修改过的运行态配置**。

| 属性 | 类型 | 默认值 | 占位符 | 说明 |
| :--- | :--- | :--- | :---: | :--- |
| `name` | `String` | **必填** | 是（必填解析） | `JobHandler` 全局唯一名，同时作为缺省 `definitionKey`（`≤ 128` 字符） |
| `displayName` | `String` | `""`（回落 `name`） | 是 | 控制台展示名称（`≤ 255` 字符） |
| `description` | `String` | `""` | 是 | 任务业务说明（`≤ 1024` 字符） |
| `tenantId` | `String` | `"default"` | 是 | 首次建档所属 `TenantScope`（`≤ 64` 字符） |
| `workerGroup` | `String` | `""`（继承全局配置） | 是 | 首次建档所属 `WorkerGroup`；留空时自动继承 `ateng.job.worker-group`（兜底 `default`） |
| `cron` | `String` | `""` | 是 | 6 位秒级 Cron 表达式，与 `fixedRateMs` / `fixedDelayMs` **三者互斥** |
| `zoneId` | `String` | `"UTC"` | 是 | Cron 计算显式 IANA 时区 ID（中国业务强烈建议显式写 `"Asia/Shanghai"`） |
| `fixedRateMs` | `long` | `-1L` | 否 | 固定频率间隔（毫秒），`> 0` 时启用 `FIXED_RATE` |
| `fixedDelayMs` | `long` | `-1L` | 否 | 固定延迟间隔（毫秒），`> 0` 时启用 `FIXED_DELAY` |
| `defaultParams` | `String` | `""` | 是 | 首次建档默认 JSON 入参快照（须为合法 JSON 且 `≤ 1 MiB`） |
| `overlappingPolicy` | `OverlappingPolicy` | `SKIP` | 否 | 并发重叠裁决策略：`SKIP` / `QUEUE` / `CONCURRENT` / `CANCEL_PREVIOUS` |
| `misfirePolicy` | `MisfirePolicy` | `IGNORE` | 否 | 漏跑补偿策略：`IGNORE` / `FIRE_ONCE` |
| `misfireThresholdMs` | `long` | `60000L`（60s） | 否 | 触发延迟超过该阈值才进入 `MisfirePolicy` 判定 |
| `maxConcurrency` | `int` | `0`（不限） | 否 | 定义级最大并发执行数（在 `CONCURRENT` 策略下生效） |
| `maxQueueSize` | `int` | `0`（不限） | 否 | `QUEUE` 策略下允许排队的最大 `PENDING` 数量 |
| `maxRetries` | `int` | `0` | 否 | 业务失败自动重试上限（默认 `0` 保护非幂等任务） |
| `retryBackoffMs` | `long` | `5000L`（5s） | 否 | 指数退避重试基准间隔（±20% 随机抖动，上限 1h） |
| `failoverMaxRetries` | `int` | `1` | 否 | 节点宕机租约过期后的自动回收重派上限（严格至多一次可置 `0`） |
| `timeoutMs` | `long` | `0L`（不限） | 否 | 单次尝试硬超时阈值（毫秒），超时触发中断与宽限收口 |
| `alertFailureThreshold` | `int` | `1` | 否 | 连续失败达到该次数才触发 `ALERT_TRIGGERED` |
| `alertCooldownMs` | `long` | `300000L`（5m） | 否 | 告警冷却静默窗口（毫秒），期间精准累加抑制次数 |
| `enabled` | `boolean` | `true` | 否 | 首次建档初始启停状态（灰度迁入建议先置 `false`） |
| `executionMode` | `ExecutionMode` | `CLUSTER` | 否 | 首次建档执行分发模式：方法注解支持 `CLUSTER`（单节点竞争认领）与 `BROADCAST`（全在线节点父子广播）；动态切片（`SHARDING`）请直接实现 `ShardingJobHandler<P, S>` / `SimpleShardingJobHandler<S>` Bean（在 `@AtengJob` 上填 `SHARDING` 将在启动期快速失败） |

::: warning 占位符解析与方法扫描护栏
1. **8 个字符串属性强制走必填占位符解析**（`resolveRequiredPlaceholders`）：`name`、`displayName`、`description`、`tenantId`、`workerGroup`、`cron`、`zoneId`、`defaultParams` 若写了 `${jobs.report.cron}` 却缺失配置，启动期会直接快速失败，绝不把字面量 `${...}` 污染写入数据库；
2. **方法可见性与 AOP 代理限制**：严禁在 `static` 或 `private` 方法上标注 `@AtengJob`；若方法所在的 Bean 被 CGLIB 代理且方法声明为 `final`，启动期会输出告警提示代理绕过风险；若项目关闭了 `spring.aop.proxy-target-class`，请确保注解标注在接口方法或改回 CGLIB 代理。
:::

## 2. 四种合法方法签名与非注解 Bean 注册

`@AtengJob` 严格支持以下 **4 种方法签名**（参数泛型在运行期通过 `parameterGenericType()` 完整保留，如 `List<String>` 或嵌套 `record`）：

```java
// 签名 1：无入参 + 返回 JobResult（推荐，可携带业务摘要或显式失败码）
@AtengJob(name = "clean-temp", cron = "0 0 3 * * *", zoneId = "Asia/Shanghai")
public JobResult cleanTemp(JobContext ctx) {
    return JobResult.ok("deleted=42");
}

// 签名 2：无入参 + void（正常返回即视为 JobResult.ok()）
@AtengJob(name = "ping-health", fixedRateMs = 30_000L)
public void pingHealth(JobContext ctx) {
    ctx.log().info("ping ok");
}

// 签名 3：强类型 DTO 入参 + 返回 JobResult（自动推导控制台动态表单 JSON Schema）
@AtengJob(name = "order-timeout-close", maxRetries = 1)
public JobResult closeOrder(JobContext ctx, OrderTimeoutParam param) {
    return JobResult.ok("closed:" + param.orderId());
}

// 签名 4：强类型 DTO 入参 + void
@AtengJob(name = "notify-batch", fixedDelayMs = 60_000L)
public void notifyBatch(JobContext ctx, NotifyBatchParam param) {
    ctx.log().info("batchSize={}", param.userIds().size());
}
```

### 不使用注解：直接注册 `JobHandler<P>` / `SimpleJobHandler` Bean

在 Spring 容器中，任何直接实现 `JobHandler<P>` 或无参简化接口 `SimpleJobHandler` 的 Bean 都会被 `AtengJobHandlerRegistrar` 自动扫描注册，与 `@AtengJob` 同等享受 DB-Wins 建档与控制台可视化管理：

```java
@Component
public class LegacyAdapterHandler implements SimpleJobHandler {

    @Override
    public String name() {
        return "legacy-adapter-sync";
    }

    @Override
    public JobResult execute(JobContext ctx) {
        ctx.log().info("执行无注解接口式处理器");
        return JobResult.ok("done");
    }
}
```

## 3. 四种触发模式与 6 位秒级 Cron 预演

`cron`、`fixedRateMs` 与 `fixedDelayMs` 三者互斥；全部留空时自动归类为 `MANUAL`（适用于控制台手动执行或 `TransactionalEnqueue` 一次性延迟任务）：

| 触发类型（`TriggerType`） | 注解声明方式 | 下次触发时刻计算规则 | 典型适用场景 |
| :--- | :--- | :--- | :--- |
| **`CRON`** | `cron = "0 0 9 * * MON-FRI", zoneId = "Asia/Shanghai"` | 纯 Java 6 位秒级 Cron 解析器按显式 IANA 时区精确计算（支持 `@yearly`/`@monthly`/`@weekly`/`@daily`/`@hourly` 宏与周日 `0`/`7` 等价） | 固定日历时刻报表、对账、工作日推送 |
| **`FIXED_RATE`** | `fixedRateMs = 60_000L` | 调度扫描按计划周期 `scheduledAt + intervalMs` 推进 | 固定节拍心跳采集、指标汇总 |
| **`FIXED_DELAY`** | `fixedDelayMs = 60_000L` | 任务到达终态的同一事务内回填 `finishedAt + delayMs`，天然保证前后两次执行间隔 | 慢速外部同步、需要给下游喘息窗口的拉取任务 |
| **`MANUAL`** | 三者均不配置 | 不自动周期触发，仅由人工手动触发或业务代码 `JobClient.enqueue(...)` / `triggerDefinition(...)` 创建执行实例 | 订单超时关单、异步导出、运维按需修复脚本 |

### 纯 Java 6 位 Cron 表达式预演

```java
CronExpression cron = CronExpression.parse("0 0 9 * * MON-FRI");
List<Instant> nextFive = cron.preview(
    Instant.parse("2026-12-25T00:00:00Z"),
    ZoneId.of("Asia/Shanghai"),
    5
);
```

在控制台新建或编辑任务定义时，也可实时预演未来 5 次精确触发时刻：

<DocShot
  src="/images/screenshots/definition-cron-preview.png"
  alt="6 位 Cron 时区预演面板"
  caption="图 1：任务定义编辑抽屉——输入 6 位 Cron 与 IANA 时区实时预演未来 5 次触发时刻"
/>

## 4. 强类型 DTO 与自动 JSON Schema 动态表单

在 `@AtengJob` 方法签名中声明 Java `record`（或 POJO）并配合 Jackson / Jakarta Bean Validation 注解，Spring 适配层的 `VictoolsJobSchemaGenerator` 会自动推导并落库 **JSON Schema Draft 2020-12**，控制台手动触发弹窗与默认参数编辑器将自动渲染强类型表单（支持基础类型、枚举下拉、布尔开关、数值范围、嵌套对象、数组增删及表单/原始 JSON 双向切换）：

```java
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public record OrderTimeoutParam(
    @JsonPropertyDescription("业务订单号") @NotBlank String orderId,
    @JsonPropertyDescription("超时关单原因") String reason,
    @JsonPropertyDescription("是否通知客户") boolean notifyCustomer,
    @JsonPropertyDescription("最大补偿批大小") @Min(1) @Max(500) Integer batchSize
) {}
```

<DocShot
  src="/images/screenshots/definition-schema-trigger.png"
  alt="DTO JSON Schema 动态表单触发弹窗"
  caption="图 2：手动触发弹窗——根据 OrderTimeoutParam 自动生成的 JSON Schema 动态表单，支持表单 / 原始 JSON 双向切换"
/>

> 当自定义 Schema 遇到 `$ref` 嵌套深度超过 5 层、循环引用或 `anyOf`/`oneOf`/`allOf` 组合关键字时，前端表单引擎会自动降级锁定为带语法校验的原始 JSON 编辑器并给出明确提示，保障复杂参数同样可安全提交。

## 5. `JobContext`、`JobLogger`、`JobResult` 与不可重试异常

### `JobContext` 全量方法

`JobContext` 是每次尝试传入任务体的轻量不可变上下文（不缓存大对象，天然兼容虚拟线程）：

| 方法 | 返回类型 | 说明 |
| :--- | :--- | :--- |
| `executionId()` | `String` | 当前执行实例的 UUIDv7 唯一 ID |
| `tenantId()` | `String` | 当前执行所属 `TenantScope` |
| `definitionKey()` | `String` | 关联的任务定义键 |
| `workerGroup()` | `String` | 关联的工作组名称 |
| `attempt()` | `int` | 1-based 当前尝试序号（首次为 `1`，重试或 Failover 后递增） |
| `scheduledAt()` | `long` | 本次计划触发的 UTC 毫秒时间戳 |
| `traceParent()` | `String` | 透传的 W3C `traceparent`（无追踪上下文时为 `null`） |
| `isCancelled()` | `boolean` | 检查是否收到协作式取消信号（人工取消、`CANCEL_PREVIOUS`、硬超时或线程中断） |
| `log()` | `JobLogger` | 结构化日志门面（支持 SLF4J 风格 `{}` 占位符、`\{}` 转义与末尾 `Throwable` 自动附完整堆栈） |
| `logInfo(msg)` / `logWarn(msg)` / `logError(msg)` / `log(level, msg)` | `void` | 快捷单行日志方法；业务层传入保留级别 `LogLevel.SYSTEM` 时自动降级为 `INFO` |
| `appendExternalLog(level, msg)` | `void` | 供外部日志桥接器（如 Logback MDC 桥接）单向写入持久化日志，避免回写 SLF4J 产生回环 |

### `JobResult` 四种工厂方法与 `NonRetryableJobException`

```java
// 1. 成功（无摘要 / 带业务摘要，展示于执行历史与详情抽屉）
return JobResult.ok();
return JobResult.ok("settled=128, amount=9820.50");

// 2. 显式业务失败（触发重试策略判定；可选附带堆栈文本）
return JobResult.failed("DOWNSTREAM_BUSY", "对账中心限流，等待退避重试");
return JobResult.failed("PARSE_ERR", "文件格式非法", stackTraceString);

// 3. 确定不可重试的业务致命异常：直接短路进入终态 FAILED，跳过剩余 maxRetries
if (!orderExists) {
    throw new NonRetryableJobException("ORDER_NOT_FOUND", "订单不存在，无需重试: " + param.orderId());
}
```

> 除抛出 `NonRetryableJobException` 外，也可在全局配置 `ateng.job.worker.fatal-exceptions` 中声明业务侧通用的不可重试异常类（如 `IllegalArgumentException`），详见 [并发控制、重试超时与自愈](./resilience-and-concurrency.md)。
