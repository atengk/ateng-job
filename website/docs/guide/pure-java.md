# 纯 Java 17 零 Spring 嵌入指南

> **场景痛点**：批处理 CLI、轻量工具服务、Vert.x/Micronaut/Javalin 应用或单元测试希望直接嵌入任务调度能力，但不想引入 Spring Boot 容器、ORM 或任何第三方工具包。

AtengJob 内核三模块（`ateng-job-core`、`ateng-job-storage-jdbc`、`ateng-job-engine`）仅依赖 **JDK 17 标准库 + `slf4j-api`**，可脱离 Spring 独立运行，并原生兼容 **JDK 21 / JDK 25 虚拟线程**。

## 1. 最小内核依赖（Maven / Gradle）

::: code-group

```xml [Maven (pom.xml)]
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>0.3.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-engine</artifactId>
  </dependency>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-storage-jdbc</artifactId>
  </dependency>
  <!-- 按需引入 JDBC 驱动（例如 H2 / PostgreSQL / MySQL / 达梦 DM8） -->
</dependencies>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    implementation(platform("io.github.atengk:ateng-job-bom:0.3.0"))
    implementation("io.github.atengk:ateng-job-engine")
    implementation("io.github.atengk:ateng-job-storage-jdbc")
    // 按需引入目标数据库 JDBC 驱动
}
```

```groovy [Gradle Groovy (build.gradle)]
dependencies {
    implementation platform('io.github.atengk:ateng-job-bom:0.3.0')
    implementation 'io.github.atengk:ateng-job-engine'
    implementation 'io.github.atengk:ateng-job-storage-jdbc'
    // 按需引入目标数据库 JDBC 驱动
}
```

:::

> 全量 21 个 Maven Central 发布制品职责与全部官方分发渠道坐标见 [下载、安装与官方制品仓库](../reference/packages-and-releases.md)。如需纯 Java 零数据库远程 Worker，可仅引入 `ateng-job-engine` + `ateng-job-transport-http`（代码范例见 [配置参考第 9 节](../reference/configuration.md#_9-跨库-http-长轮询传输与机器鉴权-ateng-job-transport-http)）。

## 2. 复制即用的纯 Java 最小闭环

```java
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.clock.DatabaseSyncedClock;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.LoggingAlertExecutionEventSink;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.storage.jdbc.clock.JdbcDatabaseTimeSource;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;

record GreetingParams(String target, int count) {}

ConnectionProvider provider = new DataSourceConnectionProvider(dataSource);
// 1. 解析方言（auto / 8 套内置名 / ansi / 自定义 SqlDialectProvider SPI）
SqlDialect dialect = DialectDetector.resolve("auto", provider);

// 2. 推荐生产使用 DatabaseSyncedClock 校准多节点时钟偏移（单机或单测可用 Clock.systemUTC()）
try (DatabaseSyncedClock clock = DatabaseSyncedClock
        .builder(new JdbcDatabaseTimeSource(provider, dialect))
        .build()) {
    clock.start();

    // 3. 幂等建出 12 张 ateng_job_* 表（V001 + V002 + V003；生产可传 SchemaMigrationConfig.disabled() 关闭自动建表）
    new JdbcSchemaMigrator(provider, dialect, clock).migrate();

    JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
    DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

    JobHandler<GreetingParams> handler = new JobHandler<>() {
        @Override public String name() { return "greeting-job"; }
        @Override public Class<GreetingParams> parameterType() { return GreetingParams.class; }
        @Override public JobResult execute(JobContext ctx, GreetingParams params) {
            ctx.log().info("开始问候 {}，次数={}", params.target(), params.count());
            return JobResult.ok("greeted:" + params.target() + "x" + params.count());
        }
    };

    try (JobEngine engine = JobEngine.builder()
            .clock(clock)
            .config(JobEngineConfig.builder()
                    .nodeId("cli-node-1")
                    .workerGroup("batch")
                    .maxConcurrency(4)
                    .build())
            .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
            .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
            .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
            .retentionStore(new JdbcRetentionStore(provider, dialect))
            .executionTransport(transport)
            .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
            .logStore(logStore)
            .eventSink(new LoggingAlertExecutionEventSink())
            .jsonCodec(jsonCodec)
            .registerHandler(handler)
            .build()) {
        engine.start();
        JobClient client = engine.client();

        // 除一次性入队外，纯 Java JobClient 同样完整支持动态新建/更新/启停/删除/触发 JobDefinition
        String executionId = client.enqueue(
            EnqueueRequest.immediate("greeting-job", new GreetingParams("ateng-job", 3))
        );

        JobExecution execution;
        do {
            Thread.sleep(50);
            execution = client.findExecution(executionId).orElseThrow();
        } while (!execution.status().isTerminal());
    }
}
```

> - 无入参任务可直接实现更简洁的 `io.github.atengk.job.core.handler.SimpleJobHandler` 接口，只需覆写 `name()` 与 `execute(JobContext)`；
> - `JobHandler.workerGroup()` 默认返回空字符串，与 `@AtengJob(workerGroup = "")` 语义一致——未显式覆写时自动继承当前 `JobEngineConfig.workerGroup()`（如上例的 `"batch"`）；仅需为个别处理器指定独立工作组时再覆写 `workerGroup()`。

## 3. 非 Spring 手动事务绑定（`ThreadBoundConnectionProvider`）

要在纯 JDBC 应用中获得与业务 SQL 同提交、同回滚的 `TransactionalEnqueue`，将 `DataSourceConnectionProvider` 替换为 `ThreadBoundConnectionProvider`，并把同一实例传给 `.transactionHookRegistry(provider)`：

```java
ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(dataSource);
String executionId = provider.executeInTransaction(() -> {
    // 1. 先执行业务 SQL（经 provider.getConnection() 获取当前事务连接）
    // 2. 再调用 client.enqueue(...) —— 热冷双表与业务 SQL 同事务原子提交，唤醒通知在提交后触发
    return client.enqueue(EnqueueRequest.builder("order-timeout")
            .delay(Duration.ofMinutes(30))
            .bizKey("order-1001")
            .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
            .build());
});
```

## 4. `JobEngine.Builder` 全部 24 个组件与运行期观测方法

### 可装配组件一览

`JobEngine.builder()` 开放 24 个解耦装配项：
- **基础配置与时钟**：`clock`、`config`（`JobEngineConfig`，完整参数见 [全量配置参考](../reference/configuration.md#_7-纯-java-jobengineconfig-参数对照-33-项)）、`registerHandler`（可重复调用）；
- **存储仓库（9 项）**：`definitionStore`、`executionStore`、`workerNodeStore`、`retentionStore`、`calendarStore`（排除日历）、`definitionRevisionStore`（定义审计）、`workflowDefinitionStore` / `workflowRevisionStore` / `workflowRunStore`（M3 工作流存储）；
- **条件求值 SPI**：`workflowConditionEvaluator` / `workflowConditionEvaluators`（内置零反射 `RULE_TREE`，按需追加 `cel-java` 沙箱）；
- **四大插件接缝**：`executionTransport`、`wakeupNotifier`、`logStore`、`eventSink`；
- **事务、编解码、观测与远程客户端**：`transactionHookRegistry`、`jsonCodec`、`schemaGenerator`、`observationListener`、`traceContextProvider`、`jobClient` / `workflowClient`（供纯远程 Worker 注入 `HttpJobClient` / `HttpWorkflowClient`）。

### 确定性单步推进与运行时探针方法

在集成测试、批处理驱动或自研监控探针中，可直接调用 `JobEngine` 暴露的确定性方法：
- **运行时水位探针**：`isRunning()`、`activeExecutionCount()`、`availableConcurrencySlots()`、`maxConcurrency()`、`findUnregisteredDefinitions()`（检索孤儿定义）；
- **单步确定性推进**（便于无 `Thread.sleep` 编写确定性单元测试）：`scanDueDefinitionsOnce()`、`sweepExpiredLeasesOnce()`、`sendExecutionHeartbeatOnce()`、`checkTimeoutsOnce()`、`sendNodeHeartbeatOnce()`、`markOfflineNodesOnce()`、`runRetentionCleanupOnce()`。

## 5. JDK 21 / JDK 25 虚拟线程模式

内核所有阻塞 I/O 临界区均使用 `ReentrantLock` 避免 Carrier Thread Pinning，并以 `Semaphore` 控制并发槽位背压，严禁在 `ThreadLocal` 中缓存大对象。在 JDK 21+ 环境下仅需开启虚拟线程开关：

```bash
# 独立 JVM 启动参数
java -Dateng.job.virtual-threads=true -jar your-app.jar

# 或在代码中显式指定
# JobEngineConfig.builder().virtualThreads(true).build()
```

## 6. 预期输出与落库形态

- `ateng_job_schema_version` 依次写入 `V001`、`V002` 与 `V003` 迁移记录及 64 位 SHA-256 校验和，`success = 1`；
- `execution.status()` 收敛为 `SUCCEEDED`，`resultSummary` 为 `"greeted:ateng-jobx3"`，`attempt = 1`；
- `client.isExecutionActive(executionId)` 返回 `false`（热表记录已在终态提交同事务内删除）；
- `client.queryLogs(executionId, 1, 0, 100)` 可读到 `[INFO] 开始问候 ateng-job，次数=3`。
