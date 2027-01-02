# 5 分钟快速上手

> **场景痛点**：团队希望在不部署独立调度中心、Redis 或 ZooKeeper 的前提下，仅凭一个关系数据库和 Spring Boot 3.5 Starter，就在 5 分钟内跑通定时任务、同事务延迟任务与现代可视化控制台。

> **版本坐标说明**：当前推荐正式稳定线为 **`1.1.0`**（完整覆盖 M1 嵌入式核心闭环、M2 跨库分布/云原生插件/四大治理能力、M3 动态切片/轻量工作流 DAG/ES 与 ClickHouse 全文日志检索/`cel-java` 沙箱、生产安全加固与 `V004` 节点生命周期观测，同步发布至 Maven Central `io.github.atengk:*`、npm `@atengk/job-embed`、GitHub Release、GHCR 与阿里云 ACR）；如需从仓库主干源码构建体验可使用开发快照版本。完整分场景生产配置模板请直接查阅 [全量配置参考与场景模板](../reference/configuration.md)，兼容性与支持周期见 [版本兼容性与支持策略](../reference/compatibility-and-support.md)。

## 🌐 0 秒在线演示（免安装即刻体验） {#live-demo}

如果想先直观看一眼生产态控制台界面，无需本地搭建环境，直接访问官方云端演示站（运行 `ateng-job-server v1.1.0`，后端采用 PostgreSQL + S3 实时日志 + `ACCESS_TOKEN` 分级托管鉴权模式）：

- **演示站地址**：[`http://103.236.89.156:38180/ateng-job/`](http://103.236.89.156:38180/ateng-job/)
- **纯只读体验令牌**（点击代码块右上角一键复制，粘贴至登录页即可进入）：

```text
ajk_p5XJdJlA-1QzFuzJNPH-rpN3zSWmmSNgLuG11JGlDfk
```

| 项 | 权限与隔离说明 |
| :--- | :--- |
| **已开放权限** | 仅包含 `ateng-job:read` 与 `ateng-job:log:read`（顶栏展示「只读」徽标） |
| **限定工作组** | `allowedWorkerGroups = ["demo"]`（仅可见 `demo` 组预置定时巡检任务与 3 节点演示工作流） |
| **可重点观摩** | 运行大盘 24h 实时趋势图、任务定义（零代码 `HttpJob` 表单、6 位 Cron 预演、变更历史红/绿字段 Diff）、排除日历、`@xyflow/react` 工作流画布与 7 态运行追踪、执行历史与 S3 日志导出 |
| **严格禁止项** | 禁止一切写/删/启停/回滚、禁止手动触发/重跑/取消执行、禁止访问「访问令牌」管理页（`canManageTokens = false`），任何越权 API 调用均返回标准 RFC 9457 `403` |

::: info 说明
云端体验凭据仅面向公开只读观摩（后台定时任务与工作流会持续产生真实记录），管理员可随时一键吊销轮换。如需体验完整增删改、手动触发与独立服务端「访问令牌」签发/吊销功能，请按下方步骤本地 30 秒启动。
:::

## 1. 30 秒体验官方 H2 示例

克隆仓库后无需任何外部数据库或 Node.js，直接运行：

```bash
# 仅启动后端 API 体验（零 Node 依赖）
./mvnw -pl samples/sample-embedded-quickstart -am spring-boot:run

# 联编内置 React 19 控制台静态 SPA 后启动
./mvnw -B -Pbuild-ui -pl ateng-job-ui,samples/sample-embedded-quickstart -am package -DskipTests
java -jar samples/sample-embedded-quickstart/target/sample-embedded-quickstart-1.2.0-SNAPSHOT.jar

# 前后端热更新联调（修改控制台前端时推荐）
bash scripts/dev-stack.sh
```

启动后浏览器访问 `http://localhost:8080/ateng-job/`（默认开启 `H2` 内存库与幂等自动建表）：

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 运行大盘控制台预览"
  caption="图 1：运行大盘——聚合 KPI 卡片、侧栏三态导航与按需懒加载 Apache ECharts 6 双轴吞吐/成功率趋势图"
/>

## 2. 接入你自己的 Spring Boot 3.5 工程

### 引入 BOM 与 Starter 依赖（Maven / Gradle）

::: code-group

```xml [Maven (pom.xml)]
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>1.1.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    implementation(platform("io.github.atengk:ateng-job-bom:1.1.0"))
    implementation("io.github.atengk:ateng-job-spring-boot-starter")
}
```

```groovy [Gradle Groovy (build.gradle)]
dependencies {
    implementation platform('io.github.atengk:ateng-job-bom:1.1.0')
    implementation 'io.github.atengk:ateng-job-spring-boot-starter'
}
```

:::

> 查看全部 21 个 Maven Central 发布制品（含跨库零 DB Worker Starter 与 10 大云原生/表达式可选插件）、npm `@atengk/job-embed`、Fat Jar、Docker 镜像、Helm OCI 及预发通道说明 → [下载、安装与官方制品仓库](../reference/packages-and-releases.md)。如需跨库零 `DataSource` 接入独立调度中心，引入 `ateng-job-worker-spring-boot-starter`（见 [零 DB 跨库执行器与 `HttpJobClient`](./remote-worker.md)）；如需无 Spring 独立运行，仅引入 `ateng-job-engine` + `ateng-job-storage-jdbc`（见 [纯 Java 零 Spring 嵌入](./pure-java.md)）；如需在现代前端工程免登嵌入控制台，安装 `pnpm add @atengk/job-embed`（见 [免登 iframe 与 SDK](./embed-sdk.md)）。

### 最小配置（`application.yml`）

直接复用宿主既有 `DataSource` 与 Jackson 2 `ObjectMapper`（多数据源宿主可声明名为 `atengJobDataSource` 的专用 Bean）：

```yaml
ateng:
  job:
    worker-group: orders        # 按业务微服务分组，@AtengJob 留空时自动继承
    schema:
      auto-migrate: true        # 开发开箱自动建出 12 张表（V001..V004）；生产无 DDL 权限请置为 false
    scheduler:
      enabled: true             # 三正交角色开关，可任意独立组合
    worker:
      enabled: true
    console:
      enabled: true
      base-path: /ateng-job
    metrics:
      enabled: true             # 含 Micrometer 时自动暴露 9 项 ateng.job.* 指标，无依赖零报错
```

> 上述仅为开发起步最小片段。生产嵌入式集群、多数据源隔离、独立服务端五态轻鉴权（`ACCESS_TOKEN` / `STATIC_TOKEN` / `TRUSTED_HEADER` / `TRUSTED_HEADER_OR_ACCESS_TOKEN`）、高并发虚拟线程与跨库云原生分布式集群等 **7 套复制即用完整配置模板**，请查阅 [全量配置参考与场景模板](../reference/configuration.md)。

::: tip 集成避坑：限定宿主全局 `@RestControllerAdvice` 作用域
AtengJob 内置的 `AdminExceptionHandler` 已通过 `assignableTypes = AdminApiControllerMarker.class` 与高优先级 `@Order(Ordered.HIGHEST_PRECEDENCE + 100)` 保护控制面 RFC 9457 `ProblemDetail` 响应，但若业务工程编写了带最高优先级的无范围 `@RestControllerAdvice`，仍可能拦截并改写控制面错误响应。建议始终按业务包显式限定宿主异常切面作用域：

```java
@RestControllerAdvice(basePackages = "com.example.biz.web")
public class BusinessExceptionHandler {
    // 仅处理业务控制器异常，不介入 AtengJob 控制面响应
}
```
:::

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

1. **启动完成诊断摘要**：应用启动后控制台自动输出单行 `[AtengJob] 启动完成诊断摘要`（含 `nodeId`、`workerGroup`、`roles`、`dialect`、`claimStrategy`、`autoMigrate`、`registeredHandlers`、`authMode`、`basePath`）；若未配置控制台鉴权，会同步输出 `[AtengJob][SECURITY ADVISORY]` 安全提醒；
2. **数据库自动初始化**：`ateng_job_schema_version` 依次写入 `V001`、`V002`、`V003` 与 `V004` 的 64 位 SHA-256 校验和与 `success = 1`，自动创建全部 12 张 `ateng_job_*` 表（6 张核心调度表 + 2 张治理表 + 4 张工作流编排表，并附加 V004 节点观测列与 `lease_owner` 索引）；
3. **DB-Wins 自动建档与双通道日志**：`ateng_job_definition` 新增 `quickstart-heartbeat`（首次建档后重启不覆盖控制台在线改动），在控制台手动点击触发后不仅可实时追踪状态并一键直达 SSE 实时日志抽屉，宿主后台终端也会同步输出 `[AtengJob]` 生命周期与 `ctx.log()` 镜像日志；
4. **测试延迟订单与 Schema 接口**：

```bash
# 创建订单并投递 2 秒延迟关单任务（与业务表同事务提交）
curl -X POST "http://localhost:8080/demo/orders/ORD-1001?delaySeconds=2"
# 预期返回: {"orderId":"ORD-1001","executionId":"019...","delaySeconds":2}

# 2 秒后查询订单状态
curl "http://localhost:8080/demo/orders/ORD-1001"
# 预期返回: {"orderId":"ORD-1001","state":"CLOSED"}

# 查看自动推导的 DTO JSON Schema Draft 2020-12
curl "http://localhost:8080/demo/orders/job-schema"
```

5. **任务定义总览界面**：

<DocShot
  src="/images/screenshots/definitions-light.png"
  dark-src="/images/screenshots/definitions-dark.png"
  alt="任务定义列表控制台预览"
  caption="图 2：任务定义页——支持多选批量启停、CRON / ONE_SHOT / 已暂停筛选与 SHARDING / BROADCAST / HttpJob 模式徽标，并对代码已移除或无在线 Worker 的定义分级高亮告警"
/>

## 下一步按场景直达

| 你的下一个目标 | 推荐直达文档 |
| :--- | :--- |
| 按业务架构挑拓扑与组合方案 | [典型业务场景与选型矩阵](./scenarios.md) |
| 复制生产级 `application.yml` / `.env` 与查全量参数 | [全量配置参考与场景模板](../reference/configuration.md) |
| 掌握 `@AtengJob` 23 项属性、`BROADCAST` 模式、`JobContext` 与强类型表单 | [`@AtengJob` 注解与任务模型](./job-annotations.md) |
| 业务代码动态增删改定时任务 & 同事务订单超时延迟 | [动态管控与同事务延迟](./handlers-and-enqueue.md) |
| 启用广播执行、节假日排除日历、配置审计回滚与零代码 `HttpJob` | [广播、排除日历、审计回滚与 `HttpJob`](./m2-governance-features.md) |
| 实现大批量动态切片批处理与不可变失败分片续跑 | [动态切片批处理（`DynamicSharding`）](./dynamic-sharding.md) |
| 编排带条件路由、延迟节点与零重算断点续跑的工作流 | [轻量工作流 DAG 与断点续跑](./workflow-dag.md) |
| 零 DB 微服务跨库长轮询接入与 Redis / Loki / S3 / ES / ClickHouse / CEL / MQ 插件组合 | [零 DB 跨库执行器](./remote-worker.md) · [官方云原生插件](./cloud-native-plugins.md) |
| 全面了解控制台 7+1 视图（含工作流画布、条件日志检索与独立态「访问令牌」管理）、批量启停与侧栏三态 | [可视化控制台使用指南](./console-guide.md) |
| 对接 Spring Security / Sa-Token / 企业 SSO 与免登 `iframe` | [宿主权限与鉴权](./host-integration.md) · [免登 `iframe` 与 SDK](./embed-sdk.md) |
| 配置 Prometheus 指标、W3C 链路追踪、MDC 日志桥接与告警 | [可观测性、双通道日志与告警 SPI](./observability-and-alerts.md) |
| 生产独立服务端（Fat Jar / Docker / K8s）与多副本集群 | [生产部署分类手册](../deploy/index.md) |
