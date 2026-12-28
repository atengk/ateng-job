# 5 分钟快速上手

> **场景痛点**：团队希望在不部署独立调度中心、Redis 或 ZooKeeper 的前提下，仅凭一个关系数据库和 Spring Boot 3.5 Starter，就在 5 分钟内跑通定时任务、同事务延迟任务与现代可视化控制台。

> **当前版本说明**：仓库当前处于 `0.1.0-SNAPSHOT` 开发预览期，文档内 Maven 坐标统一使用 `0.1.0-SNAPSHOT`；正式版 `v0.1.0` 发布至 Maven Central 后直接替换为对应版本号即可。

## 1. 30 秒体验官方 H2 示例

克隆仓库后无需任何外部数据库或 Node.js，直接运行：

```bash
# 纯后端 API 体验（零 Node 依赖）
./mvnw -pl samples/sample-embedded-quickstart -am spring-boot:run

# 如需同时访问内置 React 19 可视化控制台，先用 -Pbuild-ui 联编打包再启动
./mvnw -B -Pbuild-ui -pl ateng-job-ui,samples/sample-embedded-quickstart -am package -DskipTests
java -jar samples/sample-embedded-quickstart/target/sample-embedded-quickstart-0.1.0-SNAPSHOT.jar
```

启动后浏览器访问 `http://localhost:8080/ateng-job/`（默认开启 `H2` 内存库与幂等自动建表）：

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 运行大盘控制台预览"
  caption="图 1：运行大盘——聚合 KPI 卡片与按需懒加载 Apache ECharts 6 双轴吞吐/成功率趋势图"
/>

## 2. 接入你自己的 Spring Boot 3.5 工程

### 引入 Starter 依赖

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-spring-boot-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

### 最小配置（`application.yml`）

直接复用宿主既有 `DataSource` 与 Jackson 2 `ObjectMapper`：

```yaml
ateng:
  job:
    schema:
      auto-migrate: true        # 开发开箱自动建出 6 张表；生产无 DDL 权限请置为 false
    scheduler:
      enabled: true             # 三正交角色开关，可任意独立组合
    worker:
      enabled: true
    console:
      enabled: true
      base-path: /ateng-job
    metrics:
      enabled: true             # 含 Micrometer 时自动暴露 ateng.job.* 指标，无依赖零报错
```

### 声明第一个 `@AtengJob` 任务

```java
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.springframework.stereotype.Component;

@Component
public class HeartbeatReportJob {

    @AtengJob(
        name = "quickstart-heartbeat",
        displayName = "心跳健康报表",
        cron = "0/30 * * * * *",
        zoneId = "Asia/Shanghai"
    )
    public JobResult report(JobContext ctx) {
        ctx.log().info("执行实例={}，本次尝试={}", ctx.executionId(), ctx.attempt());
        return JobResult.ok("heartbeat-ok");
    }
}
```

## 3. 验证结果与预期落库形态

1. **数据库自动初始化**：`ateng_job_schema_version` 写入 `V001` 的 64 位 SHA-256 校验和与 `success = 1`，自动创建 6 张 `ateng_job_*` 表；
2. **DB-Wins 自动建档与双通道日志**：`ateng_job_definition` 新增 `quickstart-heartbeat`（默认每 30 秒触发，避免终端刷屏），在控制台手动点击触发后不仅可实时追踪状态并一键直达 SSE 实时日志抽屉，宿主后台终端也会同步输出 `[AtengJob]` 生命周期与 `ctx.log()` 镜像日志；
3. **测试延迟订单接口**：

```bash
# 创建订单并投递 2 秒延迟关单任务
curl -X POST "http://localhost:8080/demo/orders/ORD-1001?delaySeconds=2"
# 预期返回: {"orderId":"ORD-1001","executionId":"019...","delaySeconds":2}

# 2 秒后查询订单状态
curl "http://localhost:8080/demo/orders/ORD-1001"
# 预期返回: {"orderId":"ORD-1001","state":"CLOSED"}
```

4. **任务定义总览界面**：

<DocShot
  src="/images/screenshots/definitions-light.png"
  dark-src="/images/screenshots/definitions-dark.png"
  alt="任务定义列表控制台预览"
  caption="图 2：任务定义页——支持 CRON / ONE_SHOT / 已暂停筛选，并对代码已移除的孤儿定义高亮「处理器未注册」告警徽标"
/>

## 下一步

- 深入编写强类型参数表单、Java `JobClient` 动态管控、6 位 Cron 预演、`TransactionalEnqueue` 同事务入队与 SSE 实时日志 → [@AtengJob、动态管控与同事务入队](./handlers-and-enqueue.md)
- 无 Spring 独立运行 → [纯 Java 零 Spring 嵌入指南](./pure-java.md)
- 对接企业鉴权与免登 `iframe` → [宿主权限、独立鉴权与免登 iframe](./host-integration.md)
