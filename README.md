# ateng-job

<p align="center">
  <strong>嵌入式极简起步、插件化云原生升维的 Apache-2.0 全开源现代任务调度平台</strong>
</p>

<p align="center">
  <a href="https://github.com/atengk/ateng-job/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/atengk/ateng-job/ci.yml?branch=main&label=CI&style=flat-square" alt="CI Status" />
  </a>
  <a href="https://github.com/atengk/ateng-job/releases">
    <img src="https://img.shields.io/github/v/release/atengk/ateng-job?style=flat-square" alt="Release" />
  </a>
  <a href="https://github.com/atengk/ateng-job/milestones">
    <img src="https://img.shields.io/badge/Roadmap-M1%20%7C%20M2%20%7C%20M3-blueviolet?style=flat-square" alt="Roadmap" />
  </a>
  <a href="./LICENSE">
    <img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg?style=flat-square" alt="License" />
  </a>
  <a href="./CONTRIBUTING.md">
    <img src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg?style=flat-square" alt="PRs Welcome" />
  </a>
</p>

---

## 📖 项目简介

`ateng-job` 致力于填补 Java 生态中“无 UI 轻量嵌入库”与“重型独立调度中心或商业阉割平台”之间的断层——**小可零额外进程细胞级嵌入三方业务系统，大可通过一等开源插件无缝升维为云原生分布式调度中心**：

- **零重中间件极简起步（M1）**：仅需单个关系数据库（PostgreSQL / MySQL 8+ / MariaDB 走原生 `FOR UPDATE SKIP LOCKED` 快路径，达梦 DM8 / 人大金仓 / Oracle 走 ANSI SQL + 乐观锁降级）即可在宿主进程内组成去中心化多活集群，支持同事务一次性延迟入队、DTO 自动推导参数表单、实时 SSE 日志与原生轻量多租户；
- **纯 Java/JDBC 零污染内核**：核心层仅依赖 JDK 17 标准库 + `slf4j-api`，全链路采用 `ReentrantLock` 与 `Semaphore` 背压原生兼容 JDK 21 / JDK 25 虚拟线程；框架适配层首发 Spring Boot 3.5 WebMVC 薄 Starter 并预留 Spring Boot 4 适配位；
- **现代控制台无感嵌入**：基于 React 19 + TypeScript + Tailwind CSS v4 + `shadcn/ui` 构建，一套产物同时交付**单 Jar 内置静态 SPA** 与**免登通信 `iframe` 桥接 SDK**，跨框架零依赖冲突融入任意三方管理后台；
- **四大接缝渐进升维（M2 / M3）**：围绕执行传输、无状态触发唤醒、云原生日志存储与只读旁路事件四大一等接缝，按需插拔跨库 HTTP Pull 独立中心（`ateng-job-server` Jar / Docker / Helm）、`Lettuce` Redis 无状态唤醒、零 SDK `Loki 3.0+` / `S3` 日志插件，以及集中式状态机驱动的动态切片与轻量 JSON DAG（`@xyflow/react`）编排——**全能力 Apache-2.0 开源，零商业 Pro 墙**。

> 📌 **当前阶段**：已交付 **M1 多模块 Maven 骨架与依赖/许可证门禁**、**纯 Java 6 位 Cron 与 Active-Active 周期调度**、**`ONE_SHOT` 延迟与 `TransactionalEnqueue` 同事务入队/活跃 `bizKey` 管控**、**执行韧性闭环（`DatabaseSyncedClock`、租约自愈、退避重试、硬超时与 `WorkerNode` 心跳）**、**`OverlappingPolicy` 并发配额、三阶防风暴告警与低冲击 Retention 自动清理**、**`JobLogStore` 结构化日志攒批与 50,000 行裁剪护栏/唤醒接缝**、**双阶梯 8 库方言、全方言 DDL 导出与 Testcontainers 多库混沌验证**、**Spring Boot 3.5 Starter、`@AtengJob` DB-Wins 自发现、`victools` 4.x Schema 与 30 秒 H2 快启示例**，以及 **控制面 REST API（19 端点）、零表 6 项权限委派、`TenantScope` 数据域隔离与 OpenAPI 3.1.0 契约**，持续按 Milestone `#1` 切片推进中。
>
> 🗺️ **查看完整演进规划（M1 / M2 / M3）**：请直接查阅 [**项目架构演进路线图 (docs/ROADMAP.md)**](./docs/ROADMAP.md) 或前往 [**GitHub Milestones**](https://github.com/atengk/ateng-job/milestones)。

---

## 📚 架构文档导航

| 文档入口 | 说明 |
| :--- | :--- |
| [**docs/ROADMAP.md**](./docs/ROADMAP.md) | **M1 / M2 / M3 演进路线总览**、四大插件接缝、零返工演进不变量与交付标准 |
| [**CONTEXT.md**](./CONTEXT.md) | 项目统一领域术语表（13 项核心领域概念及规避词规范） |
| [**docs/adr/**](./docs/adr/) | 架构决策记录（`ADR-0001` ~ `ADR-0008`），记录所有不可逆架构拍板与取舍依据 |
| [**docs/research/**](./docs/research/) | 4 份一手技术调研报告（主流调度框架横评、前端嵌入方案、后端框架与中间件评估、Vue 3 vs React 19 对决） |
| [**docs/agents/**](./docs/agents/) | AI Agent 工单追踪、分诊标签与领域文档消费规范 |

---

## 🚀 本地构建与纯 Java 最小闭环

> **场景痛点**：在无需 Spring、无需 Node.js、无需额外中间件的前提下，直接基于单个关系数据库完成类型安全任务注册、入队、异步拉取执行、结构化日志留痕与热冷双表终态归档。

### 1. 构建与红线门禁（默认零 Node 依赖）

```bash
# Linux / macOS（Windows 使用 .\mvnw.cmd）
./mvnw -B -V verify

# JDK 21 / JDK 25 开启虚拟线程模式执行全量验证
./mvnw -B -V verify -Dateng.job.virtual-threads=true

# 预留前端联编开关（控制台切片接入后启用）
./mvnw -B -V verify -Pbuild-ui
```

默认 `verify` 自动执行：JDK 17 最低基线编译（`<release>17</release>`）、Maven Enforcer 全局黑名单与内核三模块白名单拦截、第三方许可证白名单/黑名单扫描以及全部测试（含内核零 `synchronized` 守卫测试）。

### 2. 复制即用的纯 Java 内核最小用例

```java
record GreetingParams(String target, int count) {}

Clock clock = Clock.systemUTC();
ConnectionProvider provider = new DataSourceConnectionProvider(dataSource); // 任意 JDBC DataSource（如 H2）
new JdbcSchemaMigrator(provider, clock).migrate(); // 幂等建出 6 张 ateng_job_* 热冷核心表

SqlDialect dialect = DialectDetector.detect(provider);
JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

JobHandler<GreetingParams> handler = new JobHandler<>() {
    @Override public String name() { return "greeting-job"; }
    @Override public Class<GreetingParams> parameterType() { return GreetingParams.class; }
    @Override public JobResult execute(JobContext ctx, GreetingParams params) {
        ctx.logInfo("开始问候 " + params.target());
        return JobResult.ok("greeted:" + params.target() + "x" + params.count());
    }
};

try (JobEngine engine = JobEngine.builder()
        .clock(clock)
        .config(JobEngineConfig.builder().nodeId("node-1").maxConcurrency(2).build())
        .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
        .executionStore(new JdbcJobExecutionStore(provider))
        .executionTransport(transport)
        .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
        .logStore(logStore)
        .jsonCodec(jsonCodec)
        .registerHandler(handler)
        .build()) {
    engine.start();
    JobClient client = engine.client();
    String executionId = client.enqueue(EnqueueRequest.immediate("greeting-job", new GreetingParams("ateng-job", 3)));
    // 等待异步拉取执行进入终态（生产可订阅 ExecutionEventSink 事件）
    JobExecution execution;
    do {
        Thread.sleep(50);
        execution = client.findExecution(executionId).orElseThrow();
    } while (!execution.status().isTerminal());
    // execution -> status=SUCCEEDED, resultSummary="greeted:ateng-jobx3", attempt=1
    // client.isExecutionActive(executionId) -> false（已从 ateng_job_execution_active 热表删除）
    // client.queryLogs(executionId, 1, 0, 100) -> [INFO] 开始问候 ateng-job
}
```

预期落库形态：`ateng_job_schema_version` 记录 `V001` 的 64 位 SHA-256 校验和与 `success=1`；`ateng_job_definition` 首次自动建档（重启严格保留 DB-Wins 配置）；`ateng_job_execution` 保留完整不可变终态记录与参数快照，`ateng_job_execution_active` 在终态提交同事务内删除对应行。

### 3. 纯 Java 6 位 Cron 预演与周期调度（`CRON` / `FIXED_RATE` / `FIXED_DELAY`）

> **场景痛点**：无需引入 Spring 或第三方 Cron 工具包即可在显式时区（含夏令时边界）下解析 6 位 Cron 并预演未来触发时刻，并通过数据库乐观锁 CAS 支持多节点 Active-Active 无选主周期调度与漏跑补偿。

```java
// 1. 零依赖 6 位 Cron 解析与显式时区预演（支持 @daily / @hourly 等宏与周日 0/7 等价）
CronExpression cron = CronExpression.parse("0 0 9 * * MON-FRI");
List<Instant> nextThree = cron.preview(
        Instant.parse("2026-12-25T00:00:00Z"),
        ZoneId.of("Asia/Shanghai"),
        3
);

// 2. 声明周期 JobHandler（也支持 TriggerConfig.fixedRate / fixedDelay，或关闭 workerEnabled 做纯调度节点）
JobJsonCodec codec = new DefaultJobJsonCodec();
SimpleJobHandler dailyReport = new SimpleJobHandler() {
    @Override public String name() { return "daily-report"; }
    @Override public TriggerType triggerType() { return TriggerType.CRON; }
    @Override public String triggerConfig() {
        return codec.toJson(TriggerConfig.cron("0 10 * * * *", ZoneId.of("Asia/Shanghai")));
    }
    @Override public MisfirePolicy misfirePolicy() { return MisfirePolicy.FIRE_ONCE; }
    @Override public JobResult execute(JobContext ctx) { return JobResult.ok("report-sent"); }
};
```

预期输出与落库形态：`nextThree` 依次返回 `2026-12-25T01:00:00Z`、`2026-12-28T01:00:00Z`、`2026-12-29T01:00:00Z`（上海时间 `09:00` 工作日）；多个 `schedulerEnabled=true` 节点并发扫描时仅唯一节点通过 `version` CAS 推进 `ateng_job_definition.next_fire_at` 并同事务派发 `trigger_source='SCHEDULED'` 的 `JobExecution`；`FIXED_DELAY` 在派发时将 `next_fire_at` 置空，待终态完成同事务按 `finishedAt + delayMs` 回填。

### 4. `ONE_SHOT` 延迟任务、`TransactionalEnqueue` 同事务入队与活跃态 `bizKey` 管控

> **场景痛点**：消除订单超时关单等业务写库与延迟任务创建之间的双写不一致，并在不中止调用方外层业务事务的前提下完成活跃态 `bizKey` 幂等去重、重排与原子取消。

```java
record OrderParams(long orderId, String reason) {}

ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(dataSource);
SqlDialect dialect = DialectDetector.detect(provider);
JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

try (JobEngine engine = JobEngine.builder()
        .clock(Clock.systemUTC())
        .config(JobEngineConfig.builder().nodeId("node-1").build())
        .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
        .executionStore(new JdbcJobExecutionStore(provider, dialect))
        .executionTransport(transport)
        .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
        .transactionHookRegistry(provider) // Spring 宿主可桥接 TransactionSynchronization
        .logStore(logStore)
        .jsonCodec(jsonCodec)
        .registerHandler(orderTimeoutHandler)
        .build()) {
    engine.start();
    JobClient client = engine.client();

    // 业务 SQL 与延迟 30 分钟的 ONE_SHOT 任务同事务提交；回滚时热冷两表零残留且不触发唤醒
    String executionId = provider.executeInTransaction(() -> {
        Connection conn = provider.getConnection();
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO demo_orders (id, status) VALUES (?, ?)")) {
            ps.setLong(1, 1001L);
            ps.setString(2, "PENDING");
            ps.executeUpdate();
        } finally {
            provider.releaseConnection(conn);
        }
        return client.enqueue(EnqueueRequest.builder("order-timeout")
                .delay(Duration.ofMinutes(30))
                .bizKey("order-1001")
                .params(new OrderParams(1001L, "timeout-close"))
                .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING) // 或 RESCHEDULE_IF_PENDING
                .build());
    });

    // 按活跃 bizKey 原子取消：PENDING 立即删热表置 CANCELLED；RUNNING 双表置 cancel_requested=1
    CancelResult cancelResult = client.cancelByBizKey("order-timeout", "order-1001");
}
```

预期输出与落库形态：事务提交时业务记录与 `ateng_job_execution_active` / `ateng_job_execution`（`trigger_source='ONE_SHOT'`）原子落库，且 `ScheduleWakeupNotifier` 仅在事务提交后触发 1 次（回滚为 0 次、双表零残留）；`IGNORE_EXISTING` 命中活跃 `bizKey` 时通过 JDBC `Savepoint` 局部回滚并返回原 `executionId`（冷表零孤儿、不污染外层事务、不触发唤醒）；`RESCHEDULE_IF_PENDING` 在 `PENDING` 态同步更新热冷两表计划时刻与参数快照，在 `RUNNING` 态抛出 `ExecutionAlreadyRunningException` 且不改动运行中入参；终态移除热表行后同 `bizKey` 可立即重入，`biz_key IS NULL`（或全空白）允许并发多行写入。

### 5. 执行韧性闭环（`DatabaseSyncedClock`、租约自愈、退避重试、硬超时与 `WorkerNode` 心跳）

> **场景痛点**：消除多节点 NTP 时钟漂移导致的误判过期、防止僵尸节点覆写已接管任务、隔离业务异常重试与宕机自愈额度，并避免长阻塞任务拖死并发槽位。

```java
ConnectionProvider provider = new DataSourceConnectionProvider(dataSource);
SqlDialect dialect = DialectDetector.detect(provider);
JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

try (DatabaseSyncedClock dbClock = DatabaseSyncedClock.builder(
        new JdbcDatabaseTimeSource(provider, dialect))
        .syncInterval(Duration.ofSeconds(60))
        .build()) {
    dbClock.start(); // 默认 60s 校准一次数据库时间，带异常跳变保护（连续 3 次确认）

    JobEngineConfig config = JobEngineConfig.builder()
            .nodeId("worker-1")
            .maxConcurrency(8)
            .leaseDuration(Duration.ofSeconds(60))
            .heartbeatInterval(Duration.ofSeconds(15))
            .leaseSweepInterval(Duration.ofSeconds(15))
            .leaseSweepBatchSize(100)
            .timeoutGracePeriod(Duration.ofSeconds(5))
            .workerOfflineThreshold(Duration.ofSeconds(45))
            .fatalException(IllegalStateException.class) // 致命异常直接短路终态 FAILED
            .build();

    try (JobEngine engine = JobEngine.builder()
            .clock(dbClock)
            .config(config)
            .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
            .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
            .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
            .executionTransport(transport)
            .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
            .logStore(logStore)
            .jsonCodec(jsonCodec)
            .registerHandler(handler)
            .build()) {
        engine.start();
        List<WorkerNodeInfo> nodes = engine.client().listWorkerNodes();
    }
}
```

预期输出与落库形态：启动后 `ateng_job_worker_node` 立即登记 `ONLINE` 心跳（含角色掩码、已注册 `JobHandler` 清单与实时 `active_count`），超过 `45s` 无心跳自动置为 `OFFLINE`；执行期每 `15s` 批量续期 `ExecutionLease` 并回传 `cancelledIds`/`lostLeaseIds`，失权节点携带旧 `(lease_owner, attempt)` 上报心跳、重试或终态均被严格拒写；过期租约按 `failoverMaxRetries`（默认 `1`，可配 `0` 严守至多一次）递增 `attempt` 与 `failover_attempts` 回拨 `PENDING`，与业务 `maxRetries`（默认 `0`，指数退避 ±20% 抖动、上限 `1h`）额度完全解耦；硬超时触发中断并在 `5s` 宽限期耗尽后停续租、强制落盘 `FAILED (error_code='TIMEOUT')` 并释放 `Semaphore` 并发槽位。

### 6. `OverlappingPolicy` 并发槽位配额、三阶防风暴告警与低冲击 Retention 自动清理

> **场景痛点**：防止长耗时周期任务重入打爆下游、避免多节点告警风暴刷屏，并在不加锁阻塞业务表的前提下自动淘汰超期历史执行、日志与离线节点。

```java
// 1. 声明并发防重叠策略、排队上限与集群防风暴告警阈值
SimpleJobHandler syncOrderJob = new SimpleJobHandler() {
    @Override public String name() { return "sync-order"; }
    @Override public OverlappingPolicy overlappingPolicy() { return OverlappingPolicy.QUEUE; } // 或 SKIP/CONCURRENT/CANCEL_PREVIOUS
    @Override public int maxQueueSize() { return 10; }          // 0 表示不限；超限以 DISCARDED 落冷表
    @Override public int alertFailureThreshold() { return 3; }  // 连续失败 3 次触发 ALERT_TRIGGERED
    @Override public long alertCooldownMs() { return 300_000L; }// 默认 5 分钟冷却窗口
    @Override public JobResult execute(JobContext ctx) { return JobResult.ok(); }
};

// 2. 在仅 schedulerEnabled=true 节点自动按默认每小时/单批 500 条/批间 100ms 清理超期数据
ConnectionProvider provider = new DataSourceConnectionProvider(dataSource);
SqlDialect dialect = DialectDetector.detect(provider);
JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
JobEngineConfig config = JobEngineConfig.builder()
        .nodeId("sched-1")
        .retentionEnabled(true)
        .retentionInterval(Duration.ofHours(1))
        .executionRetention(Duration.ofDays(30))
        .logRetention(Duration.ofDays(7))
        .offlineNodeRetention(Duration.ofHours(24))
        .retentionBatchSize(500)
        .retentionBatchPause(Duration.ofMillis(100))
        .build();

try (JobEngine engine = JobEngine.builder()
        .clock(Clock.systemUTC())
        .config(config)
        .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
        .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
        .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
        .retentionStore(new JdbcRetentionStore(provider))
        .executionTransport(new DirectJdbcTransport(provider, dialect, logStore, jsonCodec))
        .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
        .logStore(logStore)
        .jsonCodec(jsonCodec)
        .registerHandler(syncOrderJob)
        .build()) {
    engine.start();
}
```

预期输出与落库形态：`SKIP` 与超限 `QUEUE` 仅在冷表 `ateng_job_execution` 落盘 `DISCARDED`（不写热表、不告警）；`CANCEL_PREVIOUS` 立即取消活跃 `PENDING`、向 `RUNNING` 双表置位 `cancel_requested=1` 并严格依托 `ateng_job_definition.running_count` 等待前序释放槽位后才认领新实例（租约巡检自动校准漂移计数）；`CANCELLED`/`DISCARDED`/中间重试永不告警，冷却窗口内重复失败累加 `suppressed_alert_count`，窗口结束后随 `ALERT_TRIGGERED` 带出，首次 `SUCCEEDED` 清零并发送 `ALERT_RECOVERED`；Retention 严格跳过 `PENDING`/`RUNNING` 记录、活跃任务旧日志与 `ONLINE` 节点。

### 7. 结构化日志攒批、50,000 行裁剪护栏、实时尾随与唤醒接缝

> **场景痛点**：消除容器销毁导致的本地磁盘日志丢失、防止死循环任务刷爆数据库，并在降低空闲数据库轮询压力的同时兼顾任务秒级唤醒与 PgBouncer 事务池自动降级容错。

```java
ConnectionProvider provider = new DataSourceConnectionProvider(dataSource);
SqlDialect dialect = DialectDetector.detect(provider);
JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

// 1. 构造带 50,000 行裁剪护栏与 500ms 轻量尾随能力的 JdbcJobLogStore
JdbcJobLogStore logStore = JdbcJobLogStore.builder(provider)
        .maxLinesPerExecution(JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION) // 默认 50,000 行
        .tailPollInterval(Duration.ofMillis(500))                          // 默认 500ms 尾随轮询
        .build();

// 2. 可选装配 PostgreSQL LISTEN/NOTIFY 唤醒适配器（启用原生唤醒需直连数据库会话或 Session Pooling；
//    遇连接中断或 PgBouncer 事务池受限时自动无感降级回自适应轮询）
try (PostgresListenWakeupNotifier wakeupNotifier = new PostgresListenWakeupNotifier(dataSource)) {
    SimpleJobHandler streamJob = new SimpleJobHandler() {
        @Override public String name() { return "order-reconcile"; }
        @Override public JobResult execute(JobContext ctx) {
            ctx.log().info("开始对账，批次={}", "20261227");
            ctx.log().warn("发现差异单据 {} 笔", 2);
            return JobResult.ok("reconciled");
        }
    };

    JobEngineConfig config = JobEngineConfig.builder()
            .nodeId("node-log-1")
            .pollMinBackoff(Duration.ofMillis(200)) // 默认自适应退避 200ms -> 2s
            .pollMaxBackoff(Duration.ofSeconds(2))
            .logBatchSize(100)                      // 达到 100 行或每 250ms 自动攒批经 ExecutionTransport.appendLogs 刷盘
            .logFlushInterval(Duration.ofMillis(250))
            .build();

    try (JobEngine engine = JobEngine.builder()
            .clock(Clock.systemUTC())
            .config(config)
            .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
            .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
            .executionTransport(new DirectJdbcTransport(provider, dialect, logStore, jsonCodec))
            .wakeupNotifier(wakeupNotifier)
            .logStore(logStore)
            .jsonCodec(jsonCodec)
            .registerHandler(streamJob)
            .build()) {
        engine.start();
        String executionId = engine.client().enqueue(EnqueueRequest.immediate("order-reconcile", null));

        // 3. 实时尾随日志流（支持按 (lastAttempt, lastSeq) 断点续传，执行进入终态且日志排空后触发 onComplete）
        try (AutoCloseable sub = engine.client().tailLogs(executionId, 1, 0L, new LogTailListener() {
            @Override public void onLogs(List<ExecutionLogEntry> entries) { /* 推送至 SSE 或观测终端 */ }
            @Override public void onComplete() { /* 执行已终态且日志排空，优雅收口 */ }
        })) {
            // 等待消费完成
        }
    }
}
```

预期输出与落库形态：业务经 `ctx.log().info/warn/error(...)` 写入的日志自动攒批并严格通过 `ExecutionTransport.appendLogs` 落盘至 `ateng_job_execution_log`（复合主键 `(execution_id, attempt, seq)`，重试/Failover 自动按不同 `attempt` 独立分段留痕）；单次执行超过 `50,000` 行软上限时立即短路截断并追加唯一 1 条 `LogLevel.SYSTEM` 级 `[ateng-job] LOG-TRUNCATED:` 提示日志；空闲时 Pull 循环按 `200ms → 2s` 指数退避降频、收到 `notifyDue` 立即唤醒。**部署提示**：启用 PostgreSQL 原生 `LISTEN/NOTIFY` 跨节点实时唤醒需直连数据库会话或使用连接池的 Session Pooling 模式；若位于 PgBouncer 事务池（Transaction Pooling）或非 PostgreSQL 数据源下，`PostgresListenWakeupNotifier` 会自动无感降级回自适应退避轮询且零丢任务（连接瞬断时自动退避重连并在恢复后补发补偿唤醒）。

### 8. 双阶梯 8 库方言、关闭 `auto-migrate` 与全方言 DDL 导出

> **场景痛点**：企业生产数据库禁止应用账号持有建表权限且需跨开源库与信创库统一运行，同时需要在 CI 与本地低成本验证并发抢占、双空 `bizKey` 与冲突局部回滚语义。

```bash
# 1. 一键导出全部 8 套方言幂等建表 DDL（postgresql / mysql / mariadb / dm8 / kingbase / oracle / h2 / sqlite）
bash scripts/export-ddl.sh --dialect all --out ./ddl

# 仅导出指定方言到标准输出
bash scripts/export-ddl.sh --dialect oracle --stdout

# 2. 执行 Testcontainers 多库并发与混沌测试（PostgreSQL 16 + MySQL 8.0 + MariaDB 10.11）
./mvnw -B -V verify -pl ateng-job-engine -am -Ptestcontainers -Dateng.job.virtual-threads=true

# 3. 预览或实跑国产信创与 Oracle 四阶段验证剧本（无真实凭据，支持环境变量覆写）
bash scripts/verify-xinchuang.sh --target all --dry-run
```

关闭启动期自动 DDL（零连接、零 DDL，交由 DBA 审批执行导出脚本）：

```java
SchemaMigrationConfig migrationConfig = SchemaMigrationConfig.disabled();
// 或通过 JVM 参数：-Dateng.job.schema.auto-migrate=false
new JdbcSchemaMigrator(provider, Clock.systemUTC(), migrationConfig).migrate();
```

预期输出与落库形态：一等快路径在 PostgreSQL 14+ 走单语句 CTE `FOR UPDATE OF a SKIP LOCKED ... RETURNING` + `ON CONFLICT DO NOTHING`，在 MySQL 8.0+ / MariaDB 10.6+ 走短事务单表 `FOR UPDATE SKIP LOCKED` + `INSERT IGNORE`；降级路径在 DM8 / KingbaseES / Oracle / H2 / SQLite 走 ANSI SQL + 乐观锁 `version` CAS + `Savepoint`（SQLite 走 `ON CONFLICT DO NOTHING`）；导出的 8 套 SQL 文件均统一 UUIDv7、UTC 毫秒 `BIGINT`（Oracle `NUMBER(19)`）、布尔 `SMALLINT`（Oracle `NUMBER(5)`）与单列 `active_biz_key_hash` 唯一约束，且末尾附带 SHA-256 校验和一致的 `ateng_job_schema_version` 幂等入账语句。

### 9. Spring Boot 3.5 Starter、`@AtengJob` DB-Wins 自发现与 30 秒 H2 快启示例

> **场景痛点**：在 Spring Boot 3.5 业务宿主机内以最小侵入复用现有 `DataSource`、`@Transactional` 事务与 Jackson 2 `ObjectMapper`，自动推导强类型 DTO 参数表单 Schema、透传 W3C `trace_parent` 并按需桥接 `Micrometer` 指标与 Logback MDC 业务日志。

最小 Maven 依赖与配置：

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-spring-boot-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

```yaml
ateng:
  job:
    schema:
      auto-migrate: true        # 生产无 DDL 权限时置为 false 并配合 scripts/export-ddl.sh
    scheduler:
      enabled: true             # 三正交角色开关，可任意独立组合
    worker:
      enabled: true
    console:
      enabled: true
    log:
      mdc-bridge-enabled: false # 默认关闭零开销；开启后自动捕获业务 SLF4J 日志
    metrics:
      enabled: true             # 类路径含 Micrometer 时自动生效，移除时零报错启动
```

注解任务与同事务延迟入队（完整示例见 [samples/sample-embedded-quickstart](./samples/sample-embedded-quickstart/)）：

```java
@AtengJob(name = "order-timeout", description = "接收同事务延迟入队的关单任务", maxRetries = 1)
public JobResult closeOrder(JobContext ctx, OrderTimeoutParam param) {
    ctx.log().info("处理订单超时关单: orderId={}", param.orderId());
    return JobResult.ok("closed:" + param.orderId());
}

// 一键体验 30 秒零依赖 H2 示例
./mvnw -pl samples/sample-embedded-quickstart -am spring-boot:run
```

预期输出与落库形态：首次启动自动建表并按 `victools` 4.x（结合 Jackson 与 Jakarta Validation 注解）生成标准 JSON Schema Draft 2020-12 落库至 `ateng_job_definition.params_schema`；重启后绝不覆盖数据库中已修改的 Cron / 启停状态（DB-Wins），代码侧移除处理器时既有定义保留不报错并输出未注册 `WARN` 日志；业务 `@Transactional` Service 内调用 `JobClient.enqueue(...)` 同提交/同回滚，入队指标与唤醒通知仅在事务提交后触发；携带 `Micrometer` 时自动注册 `ateng.job.enqueued` / `claimed` / `completed` / `execution.duration` / `worker.slots.available` 等指标，W3C `trace_parent` 执行线程 MDC 透传独立于 `Micrometer` 开关生效。说明：① Servlet Web 宿主且 `console.enabled=true` 时自动挂载 `${contextPath}/ateng-job/api/v1` 控制面 REST API、SSE 实时日志流端点、安全响应头与单 Jar 静态 SPA 入口（`-Pbuild-ui` 条件联编）；② 开启 `log.mdc-bridge-enabled=true` 时会自动跳过内核、存储、引擎、管理端及 Spring 自动配置/日志桥接内部包日志并启用 `ThreadLocal` 重入护栏以防止刷盘期间日志回灌；③ `@AtengJob` 方法若使用 JDK 动态代理，请将方法声明到接口上或启用 `spring.aop.proxy-target-class=true`。

### 10. 控制面 REST API、零表 6 项权限委派、多租户数据域隔离与 OpenAPI 3.1

> **场景痛点**：嵌入式调度台要融入企业业务系统，不能再另建一套账号/RBAC 表，也不能让无权用户或跨租户请求越权触发/取消任务或篡改定义，同时需无缝支持非根 `context-path`、反向代理前缀与 `iframe` 安全嵌入。

最小配置示例（零配置默认全放行 + 单租户 `default`；按需开启 Spring Security 软桥接或注册自定义 `AtengJobAuthProvider` 与 `TenantScopeResolver`）：

```yaml
ateng:
  job:
    console:
      enabled: true
      base-path: /ateng-job
      openapi-enabled: true
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com"  # 严禁配置 * 或 null
      auth:
        spring-security:
          enabled: false               # 设为 true 即零代码读取 GrantedAuthority
          authority-prefix: ""
          worker-group-authority-prefix: "ateng-job:group:"
          authority-mappings:
            ROLE_JOB_OPS:
              - ateng-job:read
              - ateng-job:execution:trigger
            ROLE_JOB_ADMIN:
              - "*"
```

```bash
# 查看运行时引导配置、当前主体权限与动态 apiPrefix（兼容反向代理前缀）
curl -H "Authorization: Bearer YOUR_API_TOKEN" \
     -H "X-Forwarded-Prefix: /gw" \
     -H "X-Tenant-Id: tenant-a" \
     "http://localhost:8080/biz-app/ateng-job/api/v1/bootstrap"

# 预演指定时区 6 位 Cron 未来 5 次触发时刻
curl -X POST -H "Content-Type: application/json" \
     -d '{"expression":"0 0 9 * * MON-FRI","zoneId":"Asia/Shanghai","count":5}' \
     "http://localhost:8080/biz-app/ateng-job/api/v1/cron/preview"
```

预期输出与契约形态：全部控制面端点位于 `${contextPath}/ateng-job/api/v1`（涵盖 `/bootstrap`、`/overview/metrics`、`/handlers`、`/definitions` 全套 CRUD/启停/触发/Schema、`/cron/preview`、`/executions` 精确时间窗检索/取消/人工重跑派生新不可变实例、`/nodes` 与 `/openapi.json`）；`PUT /definitions/{key}` 必须携带当前乐观锁 `version`（缺失返回 `400 VERSION_REQUIRED`，冲突返回 `409`）；列表分页统一返回 `{ page, size, total, items }`；鉴权/缺权/冲突/非法参数统一返回 RFC 9457 `application/problem+json`（缺权为 `403` 且含 `code: "PERMISSION_DENIED"` 与 `requiredPermission`，工作组越权为 `403 WORKER_GROUP_FORBIDDEN`）；写/控操作自动将操作人写入 `updated_by` / `triggered_by`；控制台与 API 路由统一输出 `Content-Security-Policy: frame-ancestors` 白名单；静态 OpenAPI 3.1.0 契约文件已落盘于 [docs/openapi/ateng-job-admin-v1.json](./docs/openapi/ateng-job-admin-v1.json) 并由单元测试守护零漂移。

精简 `GET /bootstrap` 预期响应示例：

```json
{
  "apiPrefix": "/gw/biz-app/ateng-job/api/v1",
  "basePath": "/gw/biz-app/ateng-job",
  "version": "0.1.0-SNAPSHOT",
  "embedMode": false,
  "roles": { "scheduler": true, "worker": true, "console": true },
  "authMode": "custom-spi",
  "principal": {
    "id": "ops-orders",
    "displayName": "订单运维",
    "permissions": ["ateng-job:read", "ateng-job:execution:trigger"],
    "allowedWorkerGroups": ["orders"]
  },
  "tenantScope": {
    "multiTenantEnabled": true,
    "current": "tenant-a",
    "globalSupported": false,
    "availableTenants": ["tenant-a"]
  }
}
```

### 11. 执行日志游标分页与原生鉴权 SSE 实时日志流

> **场景痛点**：原生浏览器 `EventSource` 无法携带 `Authorization: Bearer` 与多租户 `X-Tenant-Id` 请求头，且在任务重试或弱网断线时容易出现日志重复、漏行、网关超时断连或客户端断开后服务端句柄泄露。

最小配置示例（均沿用生产安全默认值，按需覆写）：

```yaml
ateng:
  job:
    log:
      tail-poll-interval: 500ms # 实时尾随轮询间隔
    console:
      sse-heartbeat-interval: 15s # 保活心跳间隔（防反向代理闲置断开）
      sse-stream-timeout: 0s      # 0 表示不设强杀超时，由终态或断连收口
```

最小调用示例（均强制校验 `ateng-job:log:read`、`TenantScope` 与 `allowedWorkerGroups` 数据域）：

```bash
# 1. 按 (attempt, seq) 游标分页查询执行日志（缺省 attempt 自动指向最新尝试）
curl -H "Authorization: Bearer YOUR_API_TOKEN" \
     -H "X-Tenant-Id: tenant-a" \
     "http://localhost:8080/biz-app/ateng-job/api/v1/executions/EXECUTION_ID/logs?attempt=1&afterSeq=0&limit=200"

# 2. 原生鉴权 SSE 实时追尾与断线续传（携带 Last-Event-ID: <attempt>:<seq>）
curl -N \
     -H "Accept: text/event-stream" \
     -H "Authorization: Bearer YOUR_API_TOKEN" \
     -H "X-Tenant-Id: tenant-a" \
     -H "Last-Event-ID: 1:2" \
     "http://localhost:8080/biz-app/ateng-job/api/v1/executions/EXECUTION_ID/logs/stream"
```

预期响应形态：

- 游标分页 `GET /executions/{id}/logs` 返回 `{ executionId, attempt, latestAttempt, executionStatus, afterSeq, limit, nextAfterSeq, hasMore, truncated, items }`（超单次执行软上限时 `truncated=true` 且末行包含 `SYSTEM` 截断提示）。
- 实时流 `GET /executions/{id}/logs/stream` 返回 `Content-Type: text/event-stream;charset=UTF-8`、`Cache-Control: no-cache, no-store, no-transform` 与 `X-Accel-Buffering: no`，仅包含 `log`、`heartbeat`、`end` 三类事件（仅 `event: log` 携带 `id: <attempt>:<seq>`，防止心跳覆盖客户端断点），跨 `attempt` 重试连续推送并在终态排空后发送 `end` 自动关闭：

```text
id: 1:3
event: log
data: {"attempt":1,"seq":3,"ts":1735286400123,"level":"INFO","message":"处理完成"}

event: heartbeat
data: {"ts":1735286415000}

id: 2:1
event: log
data: {"attempt":2,"seq":1,"ts":1735286416050,"level":"WARN","message":"重试执行开始"}

event: end
data: {"executionId":"EXECUTION_ID","status":"SUCCEEDED","lastAttempt":2,"lastSeq":1}
```

权限不足（`403`）、跨租户（`404`）、工作组越权（`403 WORKER_GROUP_FORBIDDEN`）或非法 `Last-Event-ID`（`400 INVALID_LAST_EVENT_ID`）即使请求头含 `Accept: text/event-stream`，仍统一返回 RFC 9457 `application/problem+json`。

### 12. React 19 控制台、单 Jar 条件联编（`-Pbuild-ui`）与本地热更新联调

> **场景痛点**：纯后端开发人员不想为了跑 Maven 构建而安装 Node/pnpm；同时运维与部署又希望控制台能零 Nginx 随单个 JAR 原子交付，并在任意非根 `server.servlet.context-path` 与反向代理前缀下刷新无 404。

最小命令（默认构建零 Node 依赖；发版或联编单 Jar 时显式开启 `-Pbuild-ui`）：

```bash
# 1. 默认构建（零 Node/pnpm 依赖，ateng-job-ui 仅保留 .gitkeep 空占位资源）
./mvnw -B clean test

# 2. 单 Jar 条件联编（编译 ateng-job-console 并打入 META-INF/resources/ateng-job/）
./mvnw -B -Pbuild-ui -pl ateng-job-ui,samples/sample-embedded-quickstart -am package -DskipTests

# 3. 本地前后端热更新联调（支持自定义 --context-path 与 --base-path）
bash scripts/dev-stack.sh --backend-port 8080 --frontend-port 5173

# 4. 前端依赖白名单、OpenAPI 3.1 ↔ TS 类型零漂移与 Vitest 单测
pnpm --dir ateng-job-console run check:deps
pnpm --dir ateng-job-console run check:openapi
pnpm --dir ateng-job-console run test

# 5. Playwright 接缝 3 端到端测试（驱动 -Pbuild-ui 打包后的真实非根 context-path 后端）
./mvnw -B -Pbuild-ui -Dateng.job.ui.skip-install=true -pl ateng-job-ui,ateng-job-spring-boot-starter -am package -DskipTests
pnpm --dir ateng-job-console run test:e2e
```

预期产物与访问形态：未激活 `-Pbuild-ui` 访问控制台路径时返回引导式 `404` 纯文本提示；激活 `-Pbuild-ui` 后，`ateng-job-ui/target/ateng-job-ui-0.1.0-SNAPSHOT.jar` 内包含 `META-INF/resources/ateng-job/index.html` 与指纹化 `./assets/*`（`Apache ECharts 6` 趋势图以独立异步 chunk 按需懒加载）；可通过 `ateng.job.console.base-path`（默认 `/ateng-job`，推荐不带尾斜杠）自定义挂载路径，访问无尾斜杠地址自动 `302` 重定向至带尾斜杠地址，Hash 路由页面刷新恒返回 `200`；控制台按 `/bootstrap` 下发的 `principal.permissions` 自动显隐新建/编辑/启停/触发/取消/重跑控件（缺 `ateng-job:log:read` 时在日志面板阻断建流并展示权限提示），单租户自动隐藏租户切换器，孤儿 `JobDefinition` 高亮显示「处理器未注册」告警徽标；手动触发基于自研轻薄 JSON Schema Draft 2020-12 递归表单完成校验与双向切换；执行历史页内置精确到秒的 `DateTimeRangePicker`（近 `15m`/`1h`/`24h`/`7d` 预设与起止顺序校验；大盘页叠加 31 天最大跨度校验）、右侧上下文详情抽屉（入参快照、`attempt` 分段轨迹、协作取消与人工重跑）以及基于原生 `fetch() + ReadableStream` 与 `@tanstack/react-virtual` 的 50,000 行有界环形缓冲实时日志终端（携 `Authorization`/`X-Tenant-Id`/`Last-Event-ID` 断点自动续传）；集群节点页展示在线/离线状态、并发槽位进度与心跳相对耗时，运行大盘页按需懒加载 ECharts 6 双轴吞吐与成功率趋势图（附语义数据明细表）。

### 13. 免登通信 `iframe` 桥接 SDK 与三方宿主集成（Spring Security / Sa-Token）

> **场景痛点**：跨框架三方管理后台嵌入调度控制台时，往往面临第三方 Cookie 受限、Token 落盘 `localStorage` 不安全、首屏并发 401 风暴、跨源 `postMessage` 伪造攻击、Safari 暗黑模式闪白及刷新丢失子路由深链等问题。

最小配置与接入示例（`embed-sdk.js` 随单 Jar 导出至 `${contextPath}/ateng-job/embed-sdk.js`，核心逻辑 `<150` 行 TS、零第三方依赖）：

```yaml
ateng:
  job:
    console:
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com" # 精确 (scheme, host, port) 白名单，严禁 * 或 null
      auth:
        spring-security:
          enabled: true # 零代码桥接 Spring Security GrantedAuthority
```

> **Spring Security 提醒**：请在宿主 `SecurityFilterChain` 中显式禁用默认 `X-Frame-Options`（`http.headers(h -> h.frameOptions(f -> f.disable()))`），交由 `AtengJobConsoleSecurityFilter` 输出的 `Content-Security-Policy: frame-ancestors` 统一授权；同时服务端会将该白名单同步注入 `index.html` 的 `<meta name="ateng-job-allowed-origins">`。

```html
<div id="job-console" style="height: 100vh;"></div>
<script src="https://jobs.example.com/ateng-job/embed-sdk.js"></script>
<script>
  const bridge = window.AtengJobEmbed.mount({
    container: document.getElementById('job-console'),
    consoleUrl: 'https://jobs.example.com/ateng-job/',
    theme: 'light',
    primaryColor: '#0369a1',
    density: 'compact',
    tenantId: 'tenant-alpha',
    getAccessToken: async (reason) => ({
      accessToken: reason === 'refresh' ? 'YOUR_REFRESHED_TOKEN' : 'YOUR_ACCESS_TOKEN',
      expiresAt: Date.now() + 120_000,
    }),
  });
</script>
```

预期行为与 8 消息契约（封套 `{ namespace: 'ateng-job', version: 1, type, payload }`）：

- **控制台 → 宿主**：`READY`、`AUTH_REFRESH_REQUEST`、`ROUTE_CHANGE`；**宿主 → 控制台**：`INIT`、`AUTH_TOKEN`、`THEME_CHANGE`、`TENANT_CHANGE`、`NAVIGATE`；
- `?embed=1` 启动后挂起业务请求直至收到合法 `INIT`（超时 5s 显示可诊断提示）；Access Token 仅驻留内存闭包（绝不写入 `localStorage`/`sessionStorage`/Cookie），临期或 401 自动触发单飞 `AUTH_REFRESH_REQUEST` 静默续期并原样重放 REST/SSE 请求；同源宿主可传 `?embed=1&auth=cookie` 复用 Cookie；
- 起源校验优先特性检测 `Origin.from(event)` 并回退 `new URL(event.origin)` 精确比对 `(scheme, host, port)`，严拒 `"null"` 与 `*`；
- 完整 Spring Security 零代码软桥接与 Sa-Token 自定义 `AtengJobAuthProvider` + `TenantScopeResolver` + `allowedWorkerGroups` 样板见 [samples/sample-host-integration/README.md](./samples/sample-host-integration/README.md)。

### 14. `ateng-job-server` 多形态发行物与 3 副本嵌入式集群示例

> **场景痛点**：脱离宿主独立部署控制台或验证多副本 Active-Active 高可用时，既需要零用户表的轻鉴权与探针/优雅停机保障，又需要开箱即用的 Fat Jar、多架构 Docker、Helm Chart、原生 K8s YAML 及共享库宕机自动接管演练。

最小构建、启动与验证命令：

```bash
# 1. 打包内置控制台静态资源的 Fat Jar 并同步生成 SHA-256 checksums.txt（ZIP 布局支持外置 /app/drivers）
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests
(cd ateng-job-server/target && sha256sum -c checksums.txt)

# 2. 单命令启动独立服务端（三态无表轻鉴权：NONE / STATIC_TOKEN / TRUSTED_HEADER）
ATENG_JOB_SERVER_AUTH_MODE=STATIC_TOKEN \
ATENG_JOB_SERVER_STATIC_TOKEN=YOUR_STATIC_TOKEN_MIN_32_CHARS \
java -jar ateng-job-server/target/ateng-job-server-0.1.0-SNAPSHOT.jar

# 3. Docker Compose 单机 / 双副本 + Nginx SSE 集群，或 Helm / K8s 部署（详情见 deploy/README.md）
cp deploy/docker/.env.example deploy/docker/.env
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.yml up -d
helm lint deploy/helm/ateng-job-server

# 4. 3 副本共享库嵌入式集群（均衡抢占 + 强杀 RUNNING 节点租约自动故障转移）
bash samples/sample-embedded-cluster/run-cluster.sh --dry-run
```

预期输出与运行契约：

- 访问 `http://127.0.0.1:8080/` 自动 `302` 跳转 `/ateng-job/`；`/actuator/health/liveness` 与 `/actuator/health/readiness`（纳入 `atengJobEngine` 指示器）返回 `UP`；`/actuator/prometheus` 暴露指标；
- `NONE` 模式启动打印显眼生产安全警告横幅，`STATIC_TOKEN` 缺失值即快速失败、`Bearer` 恒定时间校验（未认证请求 `/ateng-job/api/v1/bootstrap` 返回 `401`），`TRUSTED_HEADER` 支持反向代理共享密钥、`X-Forwarded-Permissions`（显式空/非法值不回退默认权限）、`X-Forwarded-Worker-Groups` 与 `X-Forwarded-Tenant`；
- `samples/sample-embedded-cluster` 通过 3 个独立子 JVM（共享 H2 TCP 或 PostgreSQL 16）验证 `18` 个任务均衡跨节点抢占（至少分布于 2 个节点），强杀正在执行任务的节点后由存活节点自动接管并完成（`SUCCEEDED`、`attempt=2`、`failoverAttempts=1`、宕机节点心跳超期转 `OFFLINE`）；
- 容器与编排详情见 [deploy/README.md](./deploy/README.md)，集群演示说明见 [samples/sample-embedded-cluster/README.md](./samples/sample-embedded-cluster/README.md)。

---

## 🛠️ 本地协作与开发规范

### 1. 克隆仓库并激活提交守门钩子

```bash
git clone https://github.com/atengk/ateng-job.git
cd ateng-job

# 激活本地 Conventional Commits 守门钩子
git config core.hooksPath .githooks
```

### 2. 分支协作流程（GitHub Flow）

本项目采用纯正 **GitHub Flow**（单主干 `main` + 短命特性分支）：
1. 从最新 `main` 切出短命分支（如 `feat/m1-core-ddl`、`fix/...`、`docs/...`）；
2. 使用精准路径暂存（`git add <file-path>`），并通过原生 `git commit` 或 [scripts/commit.sh](./scripts/commit.sh) 提交符合 Conventional Commits 规范的改动：
   ```bash
   git add <file-path>
   bash scripts/commit.sh -t feat -s core -m "清晰描述本次改动" -y
   ```
3. 推送分支并向 `main` 发起 Pull Request，等待 CI 全部门禁绿灯后采用 **Squash and merge** 合入（合并后自动删除源分支）。

### 3. 版本发版

本项目支持 GitHub 网页端一键发版、原生 Git 标签发版及本地防呆脚本 [scripts/release.sh](./scripts/release.sh) 三种发版路径，详见 [贡献指南 - 版本发版机制](./CONTRIBUTING.md#4-版本发版机制与发布说明)。历史版本记录可在 [GitHub Releases](https://github.com/atengk/ateng-job/releases) 查看。

---

## 📂 当前仓库目录结构

```text
.
├── .github/
│   ├── ISSUE_TEMPLATE/             # Bug / 特性反馈模板与治理配置
│   ├── workflows/
│   │   ├── ci.yml                  # 持续集成与质量门禁流水线
│   │   └── release.yml             # 自动化发版与更新日志生成流水线
│   ├── CODEOWNERS                  # 代码属主与 PR 审阅者配置
│   ├── dependabot.yml              # 依赖自动更新巡检配置
│   └── PULL_REQUEST_TEMPLATE.md    # Pull Request 提交模板
├── .githooks/
│   └── commit-msg                  # Git 原生提交规范守护钩子
├── .mvn/wrapper/                   # Maven Wrapper 配置（纯脚本模式，零二进制 JAR）
├── ateng-job-bom/                  # 对外统一依赖版本管控清单 (BOM)
├── ateng-job-core/                 # [内核层] 纯 Java 17 领域模型、UUIDv7、四大插件接缝与 SPI
├── ateng-job-storage-jdbc/         # [内核层] 6 表 DDL、幂等迁移器、JDBC 日志与 DirectJdbcTransport
├── ateng-job-engine/               # [内核层] Pull 执行引擎、Semaphore 背压与虚拟线程兼容工厂
├── ateng-job-admin-api/            # [适配层] victools 4.x Schema 推导与 REST / SSE 控制面
├── ateng-job-ui/                   # [静态壳] 单 Jar 控制台静态资源壳（-Pbuild-ui 条件联编位）
├── ateng-job-spring-boot-starter/  # [适配层] Spring Boot 3.5 WebMVC 嵌入式 Starter
├── ateng-job-server/               # [发行壳] 共享库多副本独立调度控制台服务端（Fat Jar / 3 态轻鉴权）
├── deploy/
│   ├── docker/                     # 多架构 Dockerfile、单机与双副本 Nginx SSE Compose 编排
│   ├── helm/ateng-job-server/      # Helm Chart（含探针、PDB、ServiceMonitor 与非 root 安全上下文）
│   ├── k8s/                        # 原生 Kubernetes YAML 清单
│   └── README.md                   # 多形态部署与外置 JDBC 驱动挂载说明
├── samples/
│   ├── sample-embedded-quickstart/ # [示例] 30 秒零依赖 H2 嵌入式快速体验工程
│   ├── sample-embedded-cluster/    # [示例] 3 副本共享库均衡抢占与租约故障转移集群工程
│   └── sample-host-integration/    # [示例] Spring Security / Sa-Token + 多租户 + 免登 iframe 宿主集成工程
├── docs/
│   ├── ROADMAP.md                  # M1 / M2 / M3 架构演进路线图总览
│   ├── adr/                        # 架构决策记录 (ADR-0001 ~ ADR-0008)
│   ├── agents/                     # AI Agent 协作规范配置
│   ├── openapi/                    # 控制面静态 OpenAPI 3.1.0 契约 (ateng-job-admin-v1.json)
│   └── research/                   # 4 份一手技术与架构调研档案
├── scripts/
│   ├── commit.sh                   # Conventional Commits 规范化提交助手
│   ├── export-ddl.sh               # 全方言幂等 DDL 导出脚本
│   ├── release.sh                  # 版本发版前置自检与防呆脚本
│   ├── sha256sum.java              # 跨平台纯 JDK 17 SHA-256 校验和生成器
│   └── verify-xinchuang.sh         # DM8 / KingbaseES / Oracle 四阶段验证剧本
├── mvnw / mvnw.cmd                 # 跨平台 Maven Wrapper 启动脚本
├── pom.xml                         # 多模块父 POM（含 Enforcer 依赖红线与许可证门禁）
├── .cliff.toml                     # git-cliff 变更日志提取配置
├── .dockerignore                   # Docker 构建上下文忽略配置
├── .editorconfig                   # 跨编辑器编码与缩进规范
├── .gitattributes                  # 跨平台换行符归一化配置 (LF)
├── .gitignore                      # 通用忽略配置
├── AGENTS.md                       # AI Agent 协作规范入口
├── CODE_OF_CONDUCT.md              # 社区行为准则
├── CONTEXT.md                      # 项目领域术语表
├── CONTRIBUTING.md                 # 贡献指南与提交规范
├── LICENSE                         # 开源许可证 (Apache-2.0)
├── README.md                       # 项目主文档
└── SECURITY.md                     # 安全策略与漏洞披露指南
```

---

## 🤝 参与贡献

欢迎任何形式的贡献与建议！提交代码前请先阅读 [贡献指南 (CONTRIBUTING.md)](./CONTRIBUTING.md) 与 [路线图 (docs/ROADMAP.md)](./docs/ROADMAP.md)。

---

## 📄 开源许可证

本项目基于 [Apache License 2.0](./LICENSE) 协议开源。
