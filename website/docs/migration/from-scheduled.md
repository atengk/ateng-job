# 从 Spring `@Scheduled`（含 ShedLock）迁移

> **场景痛点**：`@Scheduled` 上手极快，但在多副本部署下会重复触发；即便外挂 ShedLock 解决了互斥，依然没有可视化启停、在线改 Cron、执行历史、失败重试、告警防风暴与实时日志流。

## 注解与能力对照

| Spring `@Scheduled` + ShedLock | `ateng-job`（M1） | 说明 |
| :--- | :--- | :--- |
| `@Scheduled(cron = "0 0 9 * * *", zone = "Asia/Shanghai")` | `@AtengJob(cron = "0 0 9 * * *", zoneId = "Asia/Shanghai")` | 原生支持显式时区与未来 N 次触发预演 |
| `@Scheduled(fixedRate = 10_000)` | `fixedRateMs = 10_000L` | 支持控制台在线热调间隔 |
| `@Scheduled(fixedDelay = 10_000)` | `fixedDelayMs = 10_000L` | 终态完成同事务回填 `finishedAt + delayMs` |
| `@SchedulerLock(name = "...")` | **无需额外注解与锁表** | 内核默认多副本 Active-Active 唯一抢占 |
| 手动调用接口触发调试 | 控制台「手动触发」按钮 | 支持按 DTO JSON Schema 填写测试参数 |

## 代码迁移前后示例

### 迁移前（`@Scheduled` + ShedLock）

```java
@Component
public class CacheWarmupTask {

    @Scheduled(cron = "0 0 */2 * * *", zone = "Asia/Shanghai")
    @SchedulerLock(name = "cacheWarmup", lockAtLeastFor = "1m", lockAtMostFor = "10m")
    public void warmup() {
        log.info("开始预热热点缓存");
        cacheService.warmupAll();
    }
}
```

### 迁移后（`ateng-job`）

```java
@Component
public class CacheWarmupJob {

    @AtengJob(
        name = "cache-warmup",
        displayName = "热点缓存定时预热",
        cron = "0 0 */2 * * *",
        zoneId = "Asia/Shanghai",
        enabled = false,
        overlappingPolicy = OverlappingPolicy.SKIP,
        alertFailureThreshold = 3
    )
    public JobResult warmup(JobContext ctx) {
        ctx.log().info("开始预热热点缓存");
        int loaded = cacheService.warmupAll();
        return JobResult.ok("loaded:" + loaded);
    }
}
```

## 预期收益

- 移除 `shedlock-spring` / `shedlock-provider-jdbc-template` 依赖与 `shedlock` 表；
- 原先分散在各应用日志文件里的执行轨迹收口至控制台执行详情抽屉与实时 SSE 日志终端；
- 故障恢复后自动通过 `ALERT_RECOVERED` 事件通知，连续失败达到阈值才触发三阶防风暴告警。
