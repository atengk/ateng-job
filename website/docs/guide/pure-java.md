# 纯 Java 17 零 Spring 嵌入指南

> **场景痛点**：批处理 CLI、轻量工具服务、Vert.x/Micronaut/Javalin 应用或单元测试希望直接嵌入任务调度能力，但不想引入 Spring Boot 容器、ORM 或任何第三方工具包。

AtengJob 内核三模块（`ateng-job-core`、`ateng-job-storage-jdbc`、`ateng-job-engine`）仅依赖 **JDK 17 标准库 + `slf4j-api`**，可脱离 Spring 独立运行，并原生兼容 **JDK 21 / JDK 25 虚拟线程**。

## 最小 Maven 依赖

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-engine</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-storage-jdbc</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
<!-- 按需引入 JDBC 驱动（例如 H2 / PostgreSQL / MySQL / 达梦 DM8） -->
```

## 复制即用的纯 Java 最小闭环

```java
import io.github.atengk.job.core.client.JobClient;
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
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;

import java.time.Clock;

record GreetingParams(String target, int count) {}

Clock clock = Clock.systemUTC();
ConnectionProvider provider = new DataSourceConnectionProvider(dataSource);
// 按自动探测或显式方言名（postgresql / mysql / dm8 / oracle / ansi / 自定义 SPI 名）解析方言
SqlDialect dialect = DialectDetector.resolve("auto", provider);
new JdbcSchemaMigrator(provider, dialect, clock).migrate(); // 幂等建出 6 张 ateng_job_* 表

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
        .config(JobEngineConfig.builder().nodeId("node-1").maxConcurrency(4).build())
        .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
        .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
        .executionTransport(transport)
        .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
        .logStore(logStore)
        .jsonCodec(jsonCodec)
        .registerHandler(handler)
        .build()) {
    engine.start();
    JobClient client = engine.client();

    // 除一次性入队外，纯 Java JobClient 同样完整支持动态新建/更新/启停/删除/触发 JobDefinition
    // 详见《@AtengJob、动态管控与同事务入队》文档
    String executionId = client.enqueue(
        EnqueueRequest.immediate("greeting-job", new GreetingParams("ateng-job", 3))
    );

    JobExecution execution;
    do {
        Thread.sleep(50);
        execution = client.findExecution(executionId).orElseThrow();
    } while (!execution.status().isTerminal());
}
```

## 非 Spring 手动事务绑定（`ThreadBoundConnectionProvider`）

要在纯 JDBC 应用中获得与业务 SQL 同提交、同回滚的 `TransactionalEnqueue`，将 `DataSourceConnectionProvider` 替换为 `io.github.atengk.job.core.spi.ThreadBoundConnectionProvider`，并把同一个实例同时传给 `.transactionHookRegistry(provider)`：

```java
ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(dataSource);
String executionId = provider.executeInTransaction(() -> {
    // 1. 先执行业务 SQL（通过 provider.getConnection() 获取当前事务连接）
    // 2. 再调用 client.enqueue(...) —— 热冷双表与业务 SQL 同事务原子提交，唤醒通知在提交后触发
    return client.enqueue(EnqueueRequest.builder("order-timeout")
            .delay(Duration.ofMinutes(30))
            .bizKey("order-1001")
            .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
            .build());
});
```

## JDK 21 / JDK 25 虚拟线程模式

内核所有阻塞 I/O 临界区均使用 `ReentrantLock` 避免 Carrier Thread Pinning，并以 `Semaphore` 控制并发槽位背压，严禁在 `ThreadLocal` 中缓存大对象。在 JDK 21+ 环境下仅需传入以下参数即可启用虚拟线程执行器：

```bash
# 独立 JVM 启动参数
java -Dateng.job.virtual-threads=true -jar your-app.jar

# 或在 Spring Boot 中配置
# ateng.job.virtual-threads: true
```

## 预期输出与落库形态

- `ateng_job_schema_version` 写入 `V001` 迁移记录及 64 位 SHA-256 校验和，`success = 1`；
- `execution.status()` 收敛为 `SUCCEEDED`，`resultSummary` 为 `"greeted:ateng-jobx3"`，`attempt = 1`；
- `client.isExecutionActive(executionId)` 返回 `false`（热表记录已在终态提交同事务内删除）；
- `client.queryLogs(executionId, 1, 0, 100)` 可读到 `[INFO] 开始问候 ateng-job，次数=3`。
