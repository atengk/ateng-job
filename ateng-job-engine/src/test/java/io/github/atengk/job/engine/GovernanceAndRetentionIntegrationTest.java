package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1 治理与清理综合集成测试：覆盖 {@link OverlappingPolicy} 四策略、
 * 多节点 {@code running_count} 原子配额与崩溃自愈、集群持久化三阶防风暴告警
 * 以及仅在调度节点运行的低冲击 Retention 自动清理。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class GovernanceAndRetentionIntegrationTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant next) {
            current.set(next);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private JdbcDataSource createMigratedH2(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_gov_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), clock).migrate();
        return ds;
    }

    private JobEngine buildEngine(JdbcDataSource ds,
                                  Clock clock,
                                  JobEngineConfig config,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  CopyOnWriteArrayList<ExecutionEvent> events,
                                  JobHandler<?>... handlers) {
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider))
                .executionTransport(transport)
                .wakeupNotifier(wakeupNotifier)
                .logStore(logStore)
                .eventSink(events::add)
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    @Test
    void skipAndQueueWithMaxQueueSizeDiscardToColdOnlyWithoutAlerting() throws Exception {
        Instant base = Instant.parse("2026-12-27T09:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch skipEntered = new CountDownLatch(1);
        CountDownLatch skipRelease = new CountDownLatch(1);
        CountDownLatch queueEntered = new CountDownLatch(1);
        CountDownLatch queueRelease = new CountDownLatch(1);
        AtomicInteger queueRuns = new AtomicInteger();

        SimpleJobHandler skipJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "skip-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.FIXED_RATE;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.fixedRate(10_000L));
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.SKIP;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                skipEntered.countDown();
                skipRelease.await(10, TimeUnit.SECONDS);
                return JobResult.ok("skip-done");
            }
        };

        SimpleJobHandler queueJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "queue-bounded-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.FIXED_RATE;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.fixedRate(10_000L));
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.QUEUE;
            }

            @Override
            public int maxQueueSize() {
                return 1;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int run = queueRuns.incrementAndGet();
                if (run == 1) {
                    queueEntered.countDown();
                    queueRelease.await(10, TimeUnit.SECONDS);
                    clock.advance(Duration.ofSeconds(1));
                } else {
                    clock.advance(Duration.ofSeconds(1));
                }
                return JobResult.ok("queue-" + run);
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-skip-queue")
                .schedulerEnabled(false)
                .schedulerScanInterval(Duration.ofHours(1))
                .retentionEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(),
                events, skipJob, queueJob)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 首轮触发：两个定义均正常进入 RUNNING
            clock.set(base.plusSeconds(10));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(2);
            assertThat(skipEntered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(queueEntered.await(10, TimeUnit.SECONDS)).isTrue();

            // 2. 第 2 轮触发：SKIP 丢弃至冷表 DISCARDED；QUEUE 排队 1 条（达 maxQueueSize=1）
            clock.set(base.plusSeconds(20));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(2);

            // 3. 第 3 轮触发：QUEUE 超出 maxQueueSize=1 丢弃至冷表 DISCARDED
            clock.set(base.plusSeconds(30));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(2);

            List<JobExecution> skipExecs = client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "skip-job", 10);
            assertThat(skipExecs).hasSize(3);
            assertThat(skipExecs.get(0).status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(skipExecs.get(1).status()).isEqualTo(JobExecutionStatus.DISCARDED);
            assertThat(skipExecs.get(1).errorCode()).isEqualTo("OVERLAP_SKIPPED");
            assertThat(client.isExecutionActive(skipExecs.get(1).id())).isFalse();
            assertThat(skipExecs.get(2).status()).isEqualTo(JobExecutionStatus.DISCARDED);
            assertThat(client.isExecutionActive(skipExecs.get(2).id())).isFalse();

            List<JobExecution> queueExecs = client.findExecutionsByDefinition(
                    TenantScope.DEFAULT_ID, "queue-bounded-job", 10);
            assertThat(queueExecs).hasSize(3);
            assertThat(queueExecs.get(0).status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(queueExecs.get(1).status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(queueExecs.get(2).status()).isEqualTo(JobExecutionStatus.DISCARDED);
            assertThat(queueExecs.get(2).errorCode()).isEqualTo("QUEUE_FULL");
            assertThat(client.isExecutionActive(queueExecs.get(2).id())).isFalse();

            // 放行首轮并确认无任何重叠与告警
            skipRelease.countDown();
            queueRelease.countDown();
            awaitTerminal(client, skipExecs.get(0).id());
            awaitTerminal(client, queueExecs.get(0).id());
            JobExecution queuedDone = awaitTerminal(client, queueExecs.get(1).id());
            assertThat(queuedDone.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(queuedDone.startedAt())
                    .isGreaterThanOrEqualTo(client.findExecution(queueExecs.get(0).id()).orElseThrow().finishedAt());

            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_DISCARDED)
                    .doesNotContain(ExecutionEventType.ALERT_TRIGGERED);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "skip-job").orElseThrow().runningCount())
                    .isZero();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "queue-bounded-job").orElseThrow().runningCount())
                    .isZero();
        }
    }

    @Test
    void cancelPreviousCancelsPendingSignalsRunningAndGuaranteesZeroOverlap() throws Exception {
        Instant base = Instant.parse("2026-12-27T09:10:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch run1Entered = new CountDownLatch(1);
        AtomicInteger runSeq = new AtomicInteger();

        SimpleJobHandler cancelPrevJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cancel-prev-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.FIXED_RATE;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.fixedRate(10_000L));
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CANCEL_PREVIOUS;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int seq = runSeq.incrementAndGet();
                if (seq == 1) {
                    run1Entered.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!ctx.isCancelled() && System.nanoTime() < deadline) {
                        Thread.sleep(15);
                    }
                    clock.advance(Duration.ofSeconds(1));
                    return JobResult.ok("first-exited");
                }
                clock.advance(Duration.ofSeconds(1));
                return JobResult.ok("latest-" + seq);
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-cancel-prev")
                .schedulerEnabled(false)
                .schedulerScanInterval(Duration.ofHours(1))
                .retentionEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(),
                events, cancelPrevJob)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 第 1 轮进入 RUNNING
            clock.set(base.plusSeconds(10));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(run1Entered.await(10, TimeUnit.SECONDS)).isTrue();

            // 2. 第 2 轮触发：向第 1 轮置位 cancel_requested=1，第 2 轮进入 PENDING 且等待槽位
            clock.set(base.plusSeconds(20));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);

            // 3. 第 3 轮触发：第 2 轮 PENDING 被立即取消，第 3 轮进入 PENDING 等待第 1 轮退出
            clock.set(base.plusSeconds(30));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);

            List<JobExecution> execs = client.findExecutionsByDefinition(
                    TenantScope.DEFAULT_ID, "cancel-prev-job", 10);
            assertThat(execs).hasSize(3);
            assertThat(execs.get(0).status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(execs.get(0).cancelRequested()).isTrue();
            assertThat(execs.get(1).status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(client.isExecutionActive(execs.get(1).id())).isFalse();
            assertThat(execs.get(2).status()).isEqualTo(JobExecutionStatus.PENDING);

            // 4. 触发心跳将取消信号送达第 1 轮 -> 第 1 轮退出释放槽位 -> 第 3 轮才会被认领执行（严格零重叠）
            engine.sendExecutionHeartbeatOnce();
            JobExecution exec1Done = awaitTerminal(client, execs.get(0).id());
            JobExecution exec3Done = awaitTerminal(client, execs.get(2).id());

            assertThat(exec1Done.status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(exec3Done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(exec3Done.startedAt()).isGreaterThanOrEqualTo(exec1Done.finishedAt());
            assertThat(exec3Done.resultSummary()).isEqualTo("latest-2");
            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_CANCELLED)
                    .doesNotContain(ExecutionEventType.ALERT_TRIGGERED);
        }
    }

    @Test
    void multiNodeConcurrentQuotaAndCrashReconciliationKeepRunningCountExact() throws Exception {
        Instant base = Instant.parse("2026-12-27T09:20:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        ScheduleWakeupNotifier sharedWakeup = new InMemoryScheduleWakeupNotifier();
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicInteger activeNow = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        int total = 6;
        CountDownLatch finished = new CountDownLatch(total);

        SimpleJobHandler concurrentJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "conc-quota-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public int maxConcurrency() {
                return 2;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int now = activeNow.incrementAndGet();
                peak.accumulateAndGet(now, Math::max);
                try {
                    Thread.sleep(60);
                    return JobResult.ok();
                } finally {
                    activeNow.decrementAndGet();
                    finished.countDown();
                }
            }
        };

        SimpleJobHandler extraDef = new SimpleJobHandler() {
            @Override
            public String name() {
                return "negative-drift-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        JobEngineConfig workerACfg = JobEngineConfig.builder()
                .nodeId("quota-worker-a")
                .schedulerEnabled(false)
                .maxConcurrency(4)
                .pollMinBackoff(Duration.ofMillis(15))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .build();
        JobEngineConfig workerBCfg = JobEngineConfig.builder()
                .nodeId("quota-worker-b")
                .schedulerEnabled(false)
                .maxConcurrency(4)
                .pollMinBackoff(Duration.ofMillis(15))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine workerA = buildEngine(ds, clock, workerACfg, sharedWakeup, events, concurrentJob, extraDef);
             JobEngine workerB = buildEngine(ds, clock, workerBCfg, sharedWakeup, events, concurrentJob, extraDef)) {
            workerA.start();
            workerB.start();
            JobClient client = workerA.client();

            List<String> ids = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                ids.add(client.enqueue(EnqueueRequest.immediate("conc-quota-job", null)));
            }
            assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue();
            for (String id : ids) {
                assertThat(awaitTerminal(client, id).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            }
            // 两节点合计 maxConcurrency=8，但受定义级 running_count 配额约束，全局并发峰值必须 <= 2
            assertThat(peak.get()).isBetween(1, 2);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "conc-quota-job").orElseThrow().runningCount())
                    .isZero();

            // 模拟异常崩溃导致的泄露（5）与负值污染（-2），租约巡检自愈后必须全部归零
            executeUpdate(ds, "UPDATE ateng_job_definition SET running_count = 5 WHERE definition_key = ?",
                    "conc-quota-job");
            executeUpdate(ds, "UPDATE ateng_job_definition SET running_count = -2 WHERE definition_key = ?",
                    "negative-drift-job");
            workerA.sweepExpiredLeasesOnce();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "conc-quota-job").orElseThrow().runningCount())
                    .isZero();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "negative-drift-job").orElseThrow().runningCount())
                    .isZero();
        }
    }

    @Test
    void threeStageAntiStormAlertingHandlesCooldownSuppressionAndRecovery() throws Exception {
        Instant base = Instant.parse("2026-12-27T09:30:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        SimpleJobHandler alertJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "alert-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public int maxConcurrency() {
                return 4;
            }

            @Override
            public int maxRetries() {
                return 1;
            }

            @Override
            public long retryBackoffMs() {
                return 1_000L;
            }

            @Override
            public int alertFailureThreshold() {
                return 2;
            }

            @Override
            public long alertCooldownMs() {
                return 300_000L;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.failed("DOWNSTREAM_ERR", "mock-failure");
            }
        };

        SimpleJobHandler flakyRecoveryJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "alert-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("recovered");
            }
        };

        JobEngineConfig nodeACfg = JobEngineConfig.builder()
                .nodeId("alert-node-a")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, nodeACfg, new InMemoryScheduleWakeupNotifier(),
                events, alertJob)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 首次运行：中间重试永不告警，耗尽重试进入终态 FAILED 时 consecutive_failures=1 (<2) 仍不告警
            String id1 = client.enqueue(EnqueueRequest.immediate("alert-job", null));
            awaitStatusAndAttempt(client, id1, JobExecutionStatus.PENDING, 2);
            assertThat(eventsOfType(events, ExecutionEventType.ALERT_TRIGGERED)).isEmpty();
            clock.advance(Duration.ofSeconds(2));
            assertThat(awaitTerminal(client, id1).status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(eventsOfType(events, ExecutionEventType.ALERT_TRIGGERED)).isEmpty();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "alert-job")
                    .orElseThrow().consecutiveFailures()).isEqualTo(1);

            // 2. 取消任务不改变 consecutive_failures 也不告警
            String cancelId = client.enqueue(EnqueueRequest.builder("alert-job")
                    .delay(Duration.ofHours(1)).bizKey("cancel-no-alert").build());
            client.cancelByBizKey("alert-job", "cancel-no-alert");
            assertThat(client.findExecution(cancelId).orElseThrow().status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "alert-job")
                    .orElseThrow().consecutiveFailures()).isEqualTo(1);

            // 3. 第 2 次终态失败：达阈值 2，发送首个 ALERT_TRIGGERED
            runFailedExecution(client, clock, "alert-job");
            List<ExecutionEvent> alerts1 = eventsOfType(events, ExecutionEventType.ALERT_TRIGGERED);
            assertThat(alerts1).hasSize(1);
            assertThat(alerts1.get(0).consecutiveFailures()).isEqualTo(2);
            assertThat(alerts1.get(0).suppressedAlertCount()).isZero();

            // 4. 冷却窗（5 分钟）内连续失败 3 次：零新增告警，suppressed_alert_count 累计为 3
            clock.advance(Duration.ofSeconds(60));
            for (int i = 0; i < 3; i++) {
                runFailedExecution(client, clock, "alert-job");
            }
            assertThat(eventsOfType(events, ExecutionEventType.ALERT_TRIGGERED)).hasSize(1);
            JobDefinition duringCooldown = client.findDefinition(TenantScope.DEFAULT_ID, "alert-job").orElseThrow();
            assertThat(duringCooldown.suppressedAlertCount()).isEqualTo(3);
            assertThat(duringCooldown.consecutiveFailures()).isEqualTo(5);

            // 5. 冷却期结束后再失败：触发第 2 条 ALERT_TRIGGERED 并附带 suppressedAlertCount=3
            clock.advance(Duration.ofSeconds(250));
            runFailedExecution(client, clock, "alert-job");
            List<ExecutionEvent> alerts2 = eventsOfType(events, ExecutionEventType.ALERT_TRIGGERED);
            assertThat(alerts2).hasSize(2);
            assertThat(alerts2.get(1).consecutiveFailures()).isEqualTo(6);
            assertThat(alerts2.get(1).suppressedAlertCount()).isEqualTo(3);
        }

        // 6. 切换为成功实现模拟恢复：首次 SUCCEEDED 清零并发 ALERT_RECOVERED，次次 SUCCEEDED 不重发
        try (JobEngine engine = buildEngine(ds, clock, nodeACfg, new InMemoryScheduleWakeupNotifier(),
                events, flakyRecoveryJob)) {
            engine.start();
            JobClient client = engine.client();

            String ok1 = client.enqueue(EnqueueRequest.immediate("alert-job", null));
            assertThat(awaitTerminal(client, ok1).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(eventsOfType(events, ExecutionEventType.ALERT_RECOVERED)).hasSize(1);
            JobDefinition recoveredDef = client.findDefinition(TenantScope.DEFAULT_ID, "alert-job").orElseThrow();
            assertThat(recoveredDef.consecutiveFailures()).isZero();
            assertThat(recoveredDef.lastAlertAt()).isNull();
            assertThat(recoveredDef.suppressedAlertCount()).isZero();

            String ok2 = client.enqueue(EnqueueRequest.immediate("alert-job", null));
            assertThat(awaitTerminal(client, ok2).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(eventsOfType(events, ExecutionEventType.ALERT_RECOVERED)).hasSize(1);
        }
    }

    @Test
    void lowImpactRetentionRunsOnlyOnSchedulerNodeAndProtectsActiveRecords() throws Exception {
        Instant base = Instant.parse("2026-12-27T10:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        long nowMs = base.toEpochMilli();
        long oldExecAt = nowMs - 31L * 86_400_000L;
        long oldLogAt = nowMs - 8L * 86_400_000L;
        long oldNodeAt = nowMs - 25L * 3_600_000L;

        executeUpdate(ds, """
                INSERT INTO ateng_job_execution (
                    id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                    trigger_source, status, scheduled_at, finished_at, attempt, max_retries,
                    failover_attempts, cancel_requested, created_at, updated_at
                ) VALUES ('ret-old-done', 'default', 'd1', 'k', 'default', 'k', 'MANUAL', 'SUCCEEDED', ?, ?, 1, 0, 0, 0, ?, ?)
                """, oldExecAt, oldExecAt, oldExecAt, oldExecAt);
        executeUpdate(ds, """
                INSERT INTO ateng_job_execution (
                    id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                    trigger_source, status, scheduled_at, finished_at, attempt, max_retries,
                    failover_attempts, cancel_requested, created_at, updated_at
                ) VALUES ('ret-active-pend', 'default', 'd1', 'k', 'default', 'k', 'MANUAL', 'PENDING', ?, ?, 1, 0, 0, 0, ?, ?)
                """, oldExecAt, oldExecAt, oldExecAt, oldExecAt);
        executeUpdate(ds, """
                INSERT INTO ateng_job_execution_active (
                    id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                    status, scheduled_at, attempt, cancel_requested, version, created_at
                ) VALUES ('ret-active-pend', 'default', 'd1', 'k', 'default', 'k', 'PENDING', ?, 1, 0, 0, ?)
                """, oldExecAt, oldExecAt);
        executeUpdate(ds, """
                INSERT INTO ateng_job_execution_log (
                    execution_id, attempt, seq, tenant_id, level, logged_at, message
                ) VALUES ('ret-old-done', 1, 1, 'default', 'INFO', ?, 'old-log')
                """, oldLogAt);
        executeUpdate(ds, """
                INSERT INTO ateng_job_execution_log (
                    execution_id, attempt, seq, tenant_id, level, logged_at, message
                ) VALUES ('ret-active-pend', 1, 1, 'default', 'INFO', ?, 'active-log')
                """, oldLogAt);
        executeUpdate(ds, """
                INSERT INTO ateng_job_worker_node (
                    node_id, worker_group, roles_mask, registered_handlers,
                    max_concurrency, active_count, status, started_at, last_heartbeat_at
                ) VALUES ('ret-old-offline', 'default', 2, '[]', 2, 0, 'OFFLINE', ?, ?)
                """, oldNodeAt, oldNodeAt);

        // 1. 纯 worker 节点即使 retentionEnabled=true 也不得运行 Retention 清理
        JobEngineConfig workerOnlyCfg = JobEngineConfig.builder()
                .nodeId("ret-worker-only")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .retentionEnabled(true)
                .retentionInterval(Duration.ofMillis(40))
                .heartbeatInterval(Duration.ofHours(1))
                .build();
        try (JobEngine workerOnly = buildEngine(ds, clock, workerOnlyCfg, new InMemoryScheduleWakeupNotifier(),
                events)) {
            workerOnly.start();
            Thread.sleep(150);
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE id = 'ret-old-done'"))
                    .isEqualTo(1);
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_worker_node WHERE node_id = 'ret-old-offline'"))
                    .isEqualTo(1);
        }

        // 2. schedulerEnabled=true 节点自动按小批量低冲击淘汰超期记录并保护活跃任务与日志
        JobEngineConfig schedulerCfg = JobEngineConfig.builder()
                .nodeId("ret-scheduler")
                .schedulerEnabled(true)
                .workerEnabled(false)
                .schedulerScanInterval(Duration.ofMillis(30))
                .retentionEnabled(true)
                .retentionInterval(Duration.ofMillis(40))
                .retentionBatchSize(500)
                .retentionBatchPause(Duration.ofMillis(10))
                .heartbeatInterval(Duration.ofHours(1))
                .build();
        try (JobEngine scheduler = buildEngine(ds, clock, schedulerCfg, new InMemoryScheduleWakeupNotifier(),
                events)) {
            scheduler.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                if (queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE id = 'ret-old-done'") == 0
                        && queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = 'ret-old-done'") == 0
                        && queryCount(ds, "SELECT COUNT(*) FROM ateng_job_worker_node WHERE node_id = 'ret-old-offline'") == 0) {
                    break;
                }
                Thread.sleep(20);
            }
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE id = 'ret-old-done'")).isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE id = 'ret-active-pend'"))
                    .isEqualTo(1);
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = 'ret-old-done'"))
                    .isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = 'ret-active-pend'"))
                    .isEqualTo(1);
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_worker_node WHERE node_id = 'ret-old-offline'"))
                    .isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM ateng_job_worker_node WHERE node_id = 'ret-scheduler'"))
                    .isEqualTo(1);
        }
    }

    @Test
    void edgeCasesCoverCancelPrevRetryGuardFixedDelaySkipMultiNodeAlertAndRetentionDefaults() throws Exception {
        Instant base = Instant.parse("2026-12-27T11:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        // 1. 核对 Retention 生产默认值（1h、30d、7d、1h、500、100ms，ADR-0016 将离线节点保留期收紧至 1h）
        JobEngineConfig defaults = JobEngineConfig.builder().build();
        assertThat(defaults.retentionEnabled()).isTrue();
        assertThat(defaults.retentionInterval()).isEqualTo(Duration.ofHours(1));
        assertThat(defaults.executionRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(defaults.logRetention()).isEqualTo(Duration.ofDays(7));
        assertThat(defaults.offlineNodeRetention()).isEqualTo(Duration.ofHours(1));
        assertThat(defaults.retentionBatchSize()).isEqualTo(500);
        assertThat(defaults.retentionBatchPause()).isEqualTo(Duration.ofMillis(100));

        CountDownLatch retryOldEntered = new CountDownLatch(1);
        CountDownLatch retryOldRelease = new CountDownLatch(1);
        AtomicInteger retryOldCalls = new AtomicInteger();

        SimpleJobHandler cancelPrevRetryJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cancel-prev-retry-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.FIXED_RATE;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.fixedRate(10_000L));
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CANCEL_PREVIOUS;
            }

            @Override
            public int maxRetries() {
                return 2;
            }

            @Override
            public long retryBackoffMs() {
                return 1_000L;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                if (retryOldCalls.incrementAndGet() == 1) {
                    retryOldEntered.countDown();
                    retryOldRelease.await(10, TimeUnit.SECONDS);
                    // 心跳未送达前返回失败，retry() 必须因 cancel_requested=0 拒写并收口为 CANCELLED
                    return JobResult.failed("TRANSIENT", "should-not-resurrect");
                }
                return JobResult.ok("fresh-succeeded");
            }
        };

        CountDownLatch fdManualEntered = new CountDownLatch(1);
        CountDownLatch fdManualRelease = new CountDownLatch(1);
        SimpleJobHandler fixedDelaySkipJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "fd-skip-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.FIXED_DELAY;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.fixedDelay(30_000L));
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.SKIP;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                fdManualEntered.countDown();
                fdManualRelease.await(10, TimeUnit.SECONDS);
                return JobResult.ok();
            }
        };

        CountDownLatch multiFailEntered = new CountDownLatch(2);
        CountDownLatch multiFailRelease = new CountDownLatch(1);
        SimpleJobHandler multiNodeAlertJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "multi-alert-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public int maxConcurrency() {
                return 4;
            }

            @Override
            public int alertFailureThreshold() {
                return 1;
            }

            @Override
            public long alertCooldownMs() {
                return 300_000L;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                multiFailEntered.countDown();
                multiFailRelease.await(10, TimeUnit.SECONDS);
                return JobResult.failed("ERR", "concurrent-boom");
            }
        };

        SimpleJobHandler unlimitedQueueJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "unlimited-queue-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.QUEUE;
            }

            @Override
            public int maxQueueSize() {
                return 0;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        ScheduleWakeupNotifier sharedWakeup = new InMemoryScheduleWakeupNotifier();
        JobEngineConfig nodeACfg = JobEngineConfig.builder()
                .nodeId("edge-node-a")
                .schedulerEnabled(false)
                .schedulerScanInterval(Duration.ofHours(1))
                .retentionEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .build();
        JobEngineConfig nodeBCfg = JobEngineConfig.builder()
                .nodeId("edge-node-b")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine nodeA = buildEngine(ds, clock, nodeACfg, sharedWakeup, events,
                cancelPrevRetryJob, fixedDelaySkipJob, multiNodeAlertJob, unlimitedQueueJob);
             JobEngine nodeB = buildEngine(ds, clock, nodeBCfg, sharedWakeup, events,
                     cancelPrevRetryJob, fixedDelaySkipJob, multiNodeAlertJob, unlimitedQueueJob)) {
            nodeA.start();
            nodeB.start();
            JobClient client = nodeA.client();

            // 2. CANCEL_PREVIOUS + 旧实例失败前未收心跳：严禁被 retry() 复活，直接收口 CANCELLED
            clock.set(base.plusSeconds(10));
            nodeA.scanDueDefinitionsOnce();
            assertThat(retryOldEntered.await(10, TimeUnit.SECONDS)).isTrue();
            clock.set(base.plusSeconds(20));
            nodeA.scanDueDefinitionsOnce();
            retryOldRelease.countDown();
            List<JobExecution> cpExecs = client.findExecutionsByDefinition(
                    TenantScope.DEFAULT_ID, "cancel-prev-retry-job", 10);
            assertThat(awaitTerminal(client, cpExecs.get(0).id()).status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(awaitTerminal(client, cpExecs.get(1).id()).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            // 3. FIXED_DELAY 活跃 MANUAL 期间触发 SKIP 丢弃：next_fire_at 必须立即回填，绝不停摆在 NULL
            String manualFdId = client.enqueue(EnqueueRequest.immediate("fd-skip-job", null));
            assertThat(fdManualEntered.await(10, TimeUnit.SECONDS)).isTrue();
            clock.set(base.plusSeconds(30));
            nodeA.scanDueDefinitionsOnce();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "fd-skip-job").orElseThrow().nextFireAt())
                    .isEqualTo(base.plusSeconds(60).toEpochMilli());
            // DISCARDED 不得扰动 consecutiveFailures
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "fd-skip-job")
                    .orElseThrow().consecutiveFailures()).isZero();
            fdManualRelease.countDown();
            awaitTerminal(client, manualFdId);

            // 4. 双节点并发失败（冷却窗口内）：严格仅产生 1 条 ALERT_TRIGGERED，抑制计数为 1
            String mf1 = client.enqueue(EnqueueRequest.immediate("multi-alert-job", null));
            String mf2 = client.enqueue(EnqueueRequest.immediate("multi-alert-job", null));
            assertThat(multiFailEntered.await(10, TimeUnit.SECONDS)).isTrue();
            multiFailRelease.countDown();
            assertThat(awaitTerminal(client, mf1).status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(awaitTerminal(client, mf2).status()).isEqualTo(JobExecutionStatus.FAILED);
            List<ExecutionEvent> multiAlerts = eventsOfType(events, ExecutionEventType.ALERT_TRIGGERED).stream()
                    .filter(e -> "multi-alert-job".equals(e.definitionKey()))
                    .toList();
            assertThat(multiAlerts).hasSize(1);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "multi-alert-job")
                    .orElseThrow().suppressedAlertCount()).isEqualTo(1);

            // 5. 租约过期进入 FAILED 时同样联动三阶防风暴告警（累计 suppressed_alert_count）
            String expAlertId = client.enqueue(EnqueueRequest.builder("multi-alert-job")
                    .delay(Duration.ofHours(2)).build());
            executeUpdate(ds,
                    "UPDATE ateng_job_execution_active SET status='RUNNING', lease_owner='dead', lease_until=? WHERE id=?",
                    clock.millis() - 1L, expAlertId);
            executeUpdate(ds, "UPDATE ateng_job_execution SET status='RUNNING' WHERE id=?", expAlertId);
            executeUpdate(ds, "UPDATE ateng_job_definition SET failover_max_retries=0 WHERE definition_key='multi-alert-job'");
            assertThat(nodeA.sweepExpiredLeasesOnce()).isEqualTo(1);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "multi-alert-job")
                    .orElseThrow().suppressedAlertCount()).isEqualTo(2);

            // 6. maxQueueSize=0 默认不限排队：入队 5 条全部成功执行且零 DISCARDED
            List<String> qIds = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                qIds.add(client.enqueue(EnqueueRequest.immediate("unlimited-queue-job", null)));
            }
            for (String id : qIds) {
                assertThat(awaitTerminal(client, id).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            }
        }
    }

    private void runFailedExecution(JobClient client, MutableClock clock, String definitionKey)
            throws InterruptedException {
        String id = client.enqueue(EnqueueRequest.immediate(definitionKey, null));
        awaitStatusAndAttempt(client, id, JobExecutionStatus.PENDING, 2);
        clock.advance(Duration.ofSeconds(2));
        assertThat(awaitTerminal(client, id).status()).isEqualTo(JobExecutionStatus.FAILED);
    }

    private List<ExecutionEvent> eventsOfType(List<ExecutionEvent> events, ExecutionEventType type) {
        return events.stream().filter(e -> e.type() == type).toList();
    }

    private void awaitStatusAndAttempt(JobClient client,
                                       String executionId,
                                       JobExecutionStatus expectedStatus,
                                       int expectedAttempt) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElseThrow();
            if (exec.status() == expectedStatus && exec.attempt() == expectedAttempt) {
                return;
            }
            Thread.sleep(20);
        }
        JobExecution last = client.findExecution(executionId).orElseThrow();
        throw new AssertionError("等待状态超时: id=" + executionId + ", expected=(" + expectedStatus + ","
                + expectedAttempt + "), actual=(" + last.status() + "," + last.attempt() + ")");
    }

    private JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            JobExecution execution = client.findExecution(executionId).orElseThrow();
            if (execution.status().isTerminal()) {
                return execution;
            }
            Thread.sleep(20);
        }
        JobExecution last = client.findExecution(executionId).orElseThrow();
        throw new AssertionError("等待终态超时: id=" + executionId + ", status=" + last.status());
    }

    private long queryCount(JdbcDataSource ds, String sql) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void executeUpdate(JdbcDataSource ds, String sql, Object... args) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }
}
