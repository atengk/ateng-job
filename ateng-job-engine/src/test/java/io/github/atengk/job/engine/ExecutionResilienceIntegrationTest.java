package io.github.atengk.job.engine;

import io.github.atengk.job.core.clock.DatabaseSyncedClock;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.storage.jdbc.clock.JdbcDatabaseTimeSource;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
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
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1 执行韧性综合集成测试：覆盖租约心跳续期、Fencing 护栏、宕机 Failover 自愈、
 * 退避重试与额度解耦、致命异常短路、协作取消、硬超时宽限期、{@code WorkerNode} 心跳与离线判定，
 * 以及 {@link DatabaseSyncedClock} 与虚拟线程 {@code Semaphore} 背压。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class ExecutionResilienceIntegrationTest {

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
        ds.setURL("jdbc:h2:mem:ateng_job_resilience_" + UUID.randomUUID().toString().replace("-", "")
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
    void leaseRenewalFencingAndFailoverRecoveryRespectBudgetsAndBatchSize() throws Exception {
        Instant base = Instant.parse("2026-12-27T04:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        ScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicInteger failoverRuns = new AtomicInteger();
        CountDownLatch enteredAttempt1 = new CountDownLatch(1);
        CountDownLatch releaseStaleThread = new CountDownLatch(1);

        SimpleJobHandler failoverJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "failover-job";
            }

            @Override
            public int failoverMaxRetries() {
                return 1;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int run = failoverRuns.incrementAndGet();
                ctx.logInfo("attempt-" + ctx.attempt() + "-run-" + run);
                if (run == 1) {
                    enteredAttempt1.countDown();
                    releaseStaleThread.await(10, TimeUnit.SECONDS);
                    return JobResult.ok("stale-should-be-rejected");
                }
                return JobResult.ok("recovered-attempt-" + ctx.attempt());
            }
        };

        SimpleJobHandler atMostOnceJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "at-most-once-job";
            }

            @Override
            public int failoverMaxRetries() {
                return 0;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        SimpleJobHandler cancelExpiredJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cancel-expired-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        JobEngineConfig nodeAConfig = JobEngineConfig.builder()
                .nodeId("node-a")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .leaseDuration(Duration.ofSeconds(60))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        JobEngineConfig sweeperConfig = JobEngineConfig.builder()
                .nodeId("node-sweeper")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .leaseSweepBatchSize(2)
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        DirectJdbcTransport rawTransport = new DirectJdbcTransport(
                provider, dialect, new JdbcJobLogStore(provider), jsonCodec);

        try (JobEngine nodeA = buildEngine(ds, clock, nodeAConfig, wakeup, events,
                failoverJob, atMostOnceJob, cancelExpiredJob);
             JobEngine sweeper = buildEngine(ds, clock, sweeperConfig, wakeup, events,
                     failoverJob, atMostOnceJob, cancelExpiredJob)) {
            nodeA.start();
            sweeper.start();
            JobClient client = nodeA.client();

            // 1. 验证心跳续期延长 lease_until
            String failoverId = client.enqueue(EnqueueRequest.immediate("failover-job", null));
            assertThat(enteredAttempt1.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(queryLong(ds, "SELECT lease_until FROM ateng_job_execution_active WHERE id = ?", failoverId))
                    .isEqualTo(base.plusSeconds(60).toEpochMilli());

            clock.set(base.plusSeconds(15));
            HeartbeatResponse renewResp = nodeA.sendExecutionHeartbeatOnce();
            assertThat(renewResp.lostLeaseIds()).isEmpty();
            assertThat(queryLong(ds, "SELECT lease_until FROM ateng_job_execution_active WHERE id = ?", failoverId))
                    .isEqualTo(base.plusSeconds(75).toEpochMilli());

            // 2. 准备另外两条过期 RUNNING 记录验证批量上限(2)、failoverMaxRetries=0 与 cancel_requested=1
            String onceId = client.enqueue(EnqueueRequest.builder("at-most-once-job")
                    .delay(Duration.ofHours(2)).build());
            String cancelExpId = client.enqueue(EnqueueRequest.builder("cancel-expired-job")
                    .delay(Duration.ofHours(2)).build());
            long expiredAt = base.plusSeconds(60).toEpochMilli();
            executeUpdate(ds,
                    "UPDATE ateng_job_execution_active SET status='RUNNING', lease_owner='dead-node', "
                            + "lease_until=?, cancel_requested=0 WHERE id=?", expiredAt, onceId);
            executeUpdate(ds, "UPDATE ateng_job_execution SET status='RUNNING' WHERE id=?", onceId);
            executeUpdate(ds,
                    "UPDATE ateng_job_execution_active SET status='RUNNING', lease_owner='dead-node', "
                            + "lease_until=?, cancel_requested=1 WHERE id=?", expiredAt + 1L, cancelExpId);
            executeUpdate(ds, "UPDATE ateng_job_execution SET status='RUNNING', cancel_requested=1 WHERE id=?",
                    cancelExpId);

            // 3. 推进至 +76s：首次扫描受 batchSize=2 限制仅回收前 2 条（onceId + cancelExpId）
            clock.set(base.plusSeconds(76));
            assertThat(sweeper.sweepExpiredLeasesOnce()).isEqualTo(2);
            assertThat(client.findExecution(onceId).orElseThrow().status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(client.findExecution(onceId).orElseThrow().errorCode()).isEqualTo("LEASE_EXPIRED");
            assertThat(client.isExecutionActive(onceId)).isFalse();
            assertThat(client.findExecution(cancelExpId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(client.isExecutionActive(cancelExpId)).isFalse();
            assertThat(client.findExecution(failoverId).orElseThrow().status()).isEqualTo(JobExecutionStatus.RUNNING);

            // 4. 第二次扫描回收 failoverId 至 PENDING (attempt=2, failover_attempts=1) 并被节点重新认领完成
            assertThat(sweeper.sweepExpiredLeasesOnce()).isEqualTo(1);
            JobExecution recoveredDone = awaitTerminal(client, failoverId);
            assertThat(recoveredDone.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(recoveredDone.attempt()).isEqualTo(2);
            assertThat(recoveredDone.failoverAttempts()).isEqualTo(1);
            assertThat(recoveredDone.resultSummary()).isEqualTo("recovered-attempt-2");

            // attempt 2 日志已独立留痕
            List<ExecutionLogEntry> attempt2Logs = client.queryLogs(failoverId, 2, 0, 10);
            assertThat(attempt2Logs).extracting(ExecutionLogEntry::message).containsExactly("attempt-2-run-2");

            // 5. 验证失权僵尸节点携带旧 (node-a, attempt=1) 上报心跳/完成/重试全部被严格拒写
            HeartbeatResponse zombieHb = rawTransport.heartbeat(new HeartbeatRequest(
                    "node-a",
                    List.of(new HeartbeatRequest.ExecutionLeaseRef(failoverId, 1)),
                    clock.millis() + 60_000L));
            assertThat(zombieHb.lostLeaseIds()).containsExactly(failoverId);
            assertThat(rawTransport.complete(new ExecutionCompletion(
                    failoverId, "node-a", 1, JobExecutionStatus.FAILED, clock.millis(),
                    null, "ZOMBIE", "stale", null))).isFalse();
            assertThat(rawTransport.retry(new ExecutionRetryRequest(
                    failoverId, "node-a", 1, clock.millis() + 1_000L, clock.millis(),
                    "ZOMBIE", "stale", null))).isFalse();

            // 放行旧线程，确认终态结果未被覆写且 attempt 1 与 attempt 2 日志各自精确独立留痕
            releaseStaleThread.countDown();
            Thread.sleep(100);
            assertThat(client.findExecution(failoverId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(client.queryLogs(failoverId, 1, 0, 10))
                    .extracting(ExecutionLogEntry::message)
                    .containsExactly("attempt-1-run-1");
            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_CANCELLED, ExecutionEventType.EXECUTION_FAILED);
        }
    }

    @Test
    void expiredLeaseHeartbeatRejectedBeforeSweepAndFixedDelayRearmedOnExpiryFailure() throws Exception {
        Instant base = Instant.parse("2026-12-27T04:30:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        SimpleJobHandler fixedDelayJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "expired-fixed-delay";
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
            public int failoverMaxRetries() {
                return 0;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        JobEngineConfig sweeperCfg = JobEngineConfig.builder()
                .nodeId("node-fd-sweeper")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .build();

        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(
                provider, dialect, new JdbcJobLogStore(provider), jsonCodec);

        try (JobEngine engine = buildEngine(ds, clock, sweeperCfg, new InMemoryScheduleWakeupNotifier(),
                events, fixedDelayJob)) {
            engine.start();
            JobClient client = engine.client();

            // 通过调度器正常派发 SCHEDULED 实例使 next_fire_at 置空，随后认领制造过期租约
            clock.set(base.plusSeconds(30));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "expired-fixed-delay").orElseThrow().nextFireAt())
                    .isNull();

            var claimed = transport.claimBatch("ghost-node", "default", List.of("expired-fixed-delay"),
                    clock.millis(), clock.millis() + 60_000L, 1);
            assertThat(claimed).hasSize(1);
            String execId = claimed.get(0).id();

            // 巡检尚未执行，但时间已越过 lease_until：携带 heartbeatAt 的僵尸续命必须立即被拒绝
            clock.advance(Duration.ofSeconds(61));
            HeartbeatResponse expiredRenew = transport.heartbeat(new HeartbeatRequest(
                    "ghost-node",
                    List.of(new HeartbeatRequest.ExecutionLeaseRef(execId, 1)),
                    clock.millis() + 60_000L,
                    clock.millis()));
            assertThat(expiredRenew.lostLeaseIds()).containsExactly(execId);

            // 过期耗尽 failoverMaxRetries=0 进入 FAILED 时，FIXED_DELAY 应同事务按 nowMs + 30s 回填 next_fire_at
            assertThat(engine.sweepExpiredLeasesOnce()).isEqualTo(1);
            assertThat(client.findExecution(execId).orElseThrow().status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "expired-fixed-delay").orElseThrow().nextFireAt())
                    .isEqualTo(clock.millis() + 30_000L);
        }
    }

    @Test
    void businessRetryExponentialBackoffDecoupledFromFailoverAndFatalShortCircuit() throws Exception {
        Instant base = Instant.parse("2026-12-27T05:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        ScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicInteger retryJobCalls = new AtomicInteger();
        CountDownLatch enteredAttempt2 = new CountDownLatch(1);
        CountDownLatch releaseStaleAttempt2 = new CountDownLatch(1);
        AtomicInteger nonRetryableCalls = new AtomicInteger();
        AtomicInteger fatalCalls = new AtomicInteger();
        AtomicInteger defaultNoRetryCalls = new AtomicInteger();

        SimpleJobHandler retryJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "retry-job";
            }

            @Override
            public int maxRetries() {
                return 2;
            }

            @Override
            public long retryBackoffMs() {
                return 5_000L;
            }

            @Override
            public int failoverMaxRetries() {
                return 1;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int call = retryJobCalls.incrementAndGet();
                if (call == 2) {
                    enteredAttempt2.countDown();
                    releaseStaleAttempt2.await(10, TimeUnit.SECONDS);
                    return JobResult.ok("stale-attempt-2");
                }
                return JobResult.failed("TEMP_ERR", "transient-" + ctx.attempt());
            }
        };

        SimpleJobHandler defaultNoRetryJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "default-no-retry";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                defaultNoRetryCalls.incrementAndGet();
                return JobResult.failed("BIZ_FAIL", "no-retry");
            }
        };

        SimpleJobHandler nonRetryableJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "non-retryable-job";
            }

            @Override
            public int maxRetries() {
                return 3;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                nonRetryableCalls.incrementAndGet();
                throw new NonRetryableJobException("BAD_INPUT", "fatal-biz-input");
            }
        };

        SimpleJobHandler fatalJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "fatal-job";
            }

            @Override
            public int maxRetries() {
                return 3;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                fatalCalls.incrementAndGet();
                throw new RuntimeException("wrapped", new IllegalStateException("fatal-config"));
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-retry")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofHours(1))
                .fatalException(IllegalStateException.class)
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, wakeup, events,
                retryJob, defaultNoRetryJob, nonRetryableJob, fatalJob)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 默认 maxRetries=0：失败直接进终态
            String noRetryId = client.enqueue(EnqueueRequest.immediate("default-no-retry", null));
            JobExecution noRetryDone = awaitTerminal(client, noRetryId);
            assertThat(noRetryDone.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(noRetryDone.attempt()).isEqualTo(1);
            assertThat(defaultNoRetryCalls.get()).isEqualTo(1);

            // 2. NonRetryableJobException 与配置致命异常类直接短路终态
            String nrId = client.enqueue(EnqueueRequest.immediate("non-retryable-job", null));
            JobExecution nrDone = awaitTerminal(client, nrId);
            assertThat(nrDone.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(nrDone.errorCode()).isEqualTo("BAD_INPUT");
            assertThat(nrDone.attempt()).isEqualTo(1);
            assertThat(nonRetryableCalls.get()).isEqualTo(1);

            String fatalId = client.enqueue(EnqueueRequest.immediate("fatal-job", null));
            JobExecution fatalDone = awaitTerminal(client, fatalId);
            assertThat(fatalDone.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(fatalDone.attempt()).isEqualTo(1);
            assertThat(fatalCalls.get()).isEqualTo(1);

            // 3. 指数退避 + ±20% 抖动 + 与 failoverMaxRetries 解耦
            String retryId = client.enqueue(EnqueueRequest.immediate("retry-job", null));
            awaitStatusAndAttempt(client, retryId, JobExecutionStatus.PENDING, 2);
            long firstRetryAt = client.findExecution(retryId).orElseThrow().scheduledAt();
            assertThat(firstRetryAt).isBetween(base.toEpochMilli() + 4_000L, base.toEpochMilli() + 6_000L);

            // 推进到首次重试到期：attempt 2 开始执行后模拟宕机
            clock.set(Instant.ofEpochMilli(firstRetryAt));
            assertThat(enteredAttempt2.await(10, TimeUnit.SECONDS)).isTrue();
            clock.advance(Duration.ofSeconds(61));
            assertThat(engine.sweepExpiredLeasesOnce()).isEqualTo(1);

            // 宕机回收至 attempt=3, failoverAttempts=1；执行失败后仍剩余 1 次业务重试额度！
            awaitStatusAndAttempt(client, retryId, JobExecutionStatus.PENDING, 4);
            JobExecution beforeFinal = client.findExecution(retryId).orElseThrow();
            assertThat(beforeFinal.failoverAttempts()).isEqualTo(1);
            long secondRetryAt = beforeFinal.scheduledAt();
            assertThat(secondRetryAt).isBetween(clock.millis() + 8_000L, clock.millis() + 12_000L);

            // 放行旧线程后推进到第 4 次尝试，业务额度耗尽进入终态 FAILED
            releaseStaleAttempt2.countDown();
            clock.set(Instant.ofEpochMilli(secondRetryAt));
            JobExecution retryDone = awaitTerminal(client, retryId);
            assertThat(retryDone.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(retryDone.attempt()).isEqualTo(4);
            assertThat(retryDone.failoverAttempts()).isEqualTo(1);
        }
    }

    @Test
    void cooperativeCancelPropagatesViaHeartbeatToJobContextAndCompletesCancelled() throws Exception {
        Instant base = Instant.parse("2026-12-27T06:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch entered = new CountDownLatch(1);
        AtomicBoolean observedCancelled = new AtomicBoolean(false);

        SimpleJobHandler cancelableJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cancelable-job";
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                entered.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!ctx.isCancelled() && System.nanoTime() < deadline) {
                    Thread.sleep(15);
                }
                observedCancelled.set(ctx.isCancelled());
                return JobResult.ok("exited-gracefully");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-cancel")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(),
                events, cancelableJob)) {
            engine.start();
            JobClient client = engine.client();

            String id = client.enqueue(EnqueueRequest.builder("cancelable-job").bizKey("cancel-me").build());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(client.cancelByBizKey("cancelable-job", "cancel-me"))
                    .isEqualTo(CancelResult.CANCEL_REQUESTED);

            HeartbeatResponse hb = engine.sendExecutionHeartbeatOnce();
            assertThat(hb.cancelledIds()).containsExactly(id);

            JobExecution done = awaitTerminal(client, id);
            assertThat(observedCancelled.get()).isTrue();
            assertThat(done.status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(client.isExecutionActive(id)).isFalse();
            assertThat(events).extracting(ExecutionEvent::type).contains(ExecutionEventType.EXECUTION_CANCELLED);
        }
    }

    @Test
    void hardTimeoutInterruptsGracefullyAndForceFailsAfterGracePeriodReleasingSlot() throws Exception {
        Instant base = Instant.parse("2026-12-27T07:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch enteredGraceful = new CountDownLatch(1);
        CountDownLatch enteredStubborn = new CountDownLatch(1);
        CountDownLatch releaseStubborn = new CountDownLatch(1);
        AtomicBoolean gracefulInterrupted = new AtomicBoolean(false);

        SimpleJobHandler gracefulTimeoutJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "graceful-timeout-job";
            }

            @Override
            public long timeoutMs() {
                return 1_000L;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                enteredGraceful.countDown();
                try {
                    Thread.sleep(10_000L);
                } catch (InterruptedException e) {
                    gracefulInterrupted.set(true);
                    ctx.logWarn("received-timeout-interrupt-and-cleaned");
                    return JobResult.ok("cleanup-done");
                }
                return JobResult.ok("unexpected");
            }
        };

        SimpleJobHandler stubbornTimeoutJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "stubborn-timeout-job";
            }

            @Override
            public long timeoutMs() {
                return 1_000L;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                enteredStubborn.countDown();
                while (releaseStubborn.getCount() > 0) {
                    try {
                        releaseStubborn.await(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        // 恶意忽略中断以验证超过 5s 宽限期后的强制收尾与槽位释放
                    }
                }
                return JobResult.ok("late-exit");
            }
        };

        SimpleJobHandler quickJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "quick-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("slot-freed-ok");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-timeout")
                .schedulerEnabled(false)
                .maxConcurrency(1)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofHours(1))
                .timeoutGracePeriod(Duration.ofSeconds(5))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(),
                events, gracefulTimeoutJob, stubbornTimeoutJob, quickJob)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 宽限期内响应中断优雅收尾
            String gracefulId = client.enqueue(EnqueueRequest.immediate("graceful-timeout-job", null));
            assertThat(enteredGraceful.await(10, TimeUnit.SECONDS)).isTrue();
            clock.advance(Duration.ofMillis(1_000));
            assertThat(engine.checkTimeoutsOnce()).isEqualTo(1);
            JobExecution gracefulDone = awaitTerminal(client, gracefulId);
            assertThat(gracefulInterrupted.get()).isTrue();
            assertThat(gracefulDone.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(gracefulDone.errorCode()).isEqualTo("TIMEOUT");
            assertThat(client.queryLogs(gracefulId, 1, 0, 10))
                    .extracting(ExecutionLogEntry::message)
                    .contains("received-timeout-interrupt-and-cleaned");

            // 2. 恶意忽略中断：超 5s 宽限期后停续租、强写 TIMEOUT 终态并释放并发槽位
            String stubbornId = client.enqueue(EnqueueRequest.immediate("stubborn-timeout-job", null));
            assertThat(enteredStubborn.await(10, TimeUnit.SECONDS)).isTrue();

            clock.advance(Duration.ofMillis(1_000));
            assertThat(engine.checkTimeoutsOnce()).isEqualTo(1);
            assertThat(client.findExecution(stubbornId).orElseThrow().status()).isEqualTo(JobExecutionStatus.RUNNING);

            // 4_999ms 仍在宽限期内，不得强杀
            clock.advance(Duration.ofMillis(4_999));
            assertThat(engine.checkTimeoutsOnce()).isZero();
            assertThat(client.findExecution(stubbornId).orElseThrow().status()).isEqualTo(JobExecutionStatus.RUNNING);

            // 再推进 1ms（满 5s 宽限期）：强制结算、停续租、释放唯一槽位
            clock.advance(Duration.ofMillis(1));
            assertThat(engine.checkTimeoutsOnce()).isEqualTo(1);
            JobExecution stubbornDone = client.findExecution(stubbornId).orElseThrow();
            assertThat(stubbornDone.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(stubbornDone.errorCode()).isEqualTo("TIMEOUT");
            assertThat(client.isExecutionActive(stubbornId)).isFalse();
            assertThat(engine.sendExecutionHeartbeatOnce().lostLeaseIds()).isEmpty();

            // 槽位已释放：在 stubborn 线程仍未退出时，quick-job 可立即占用唯一槽位并完成
            String quickId = client.enqueue(EnqueueRequest.immediate("quick-job", null));
            JobExecution quickDone = awaitTerminal(client, quickId);
            assertThat(quickDone.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(quickDone.resultSummary()).isEqualTo("slot-freed-ok");

            releaseStubborn.countDown();
            Thread.sleep(80);
            assertThat(client.findExecution(stubbornId).orElseThrow().status()).isEqualTo(JobExecutionStatus.FAILED);
        }
    }

    @Test
    void workerNodeHeartbeatTracksRolesHandlersActiveCountAndOfflineBoundary() throws Exception {
        Instant base = Instant.parse("2026-12-27T08:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        SimpleJobHandler jobB = new SimpleJobHandler() {
            @Override
            public String name() {
                return "z-job";
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                entered.countDown();
                release.await(10, TimeUnit.SECONDS);
                return JobResult.ok();
            }
        };
        SimpleJobHandler jobA = new SimpleJobHandler() {
            @Override
            public String name() {
                return "a-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-hb-1")
                .schedulerEnabled(true)
                .workerEnabled(true)
                .consoleEnabled(true)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofHours(1))
                .leaseSweepInterval(Duration.ofHours(1))
                .workerOfflineThreshold(Duration.ofSeconds(45))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(),
                events, jobB, jobA)) {
            engine.start();
            JobClient client = engine.client();

            WorkerNodeInfo initial = client.findWorkerNode("node-hb-1").orElseThrow();
            assertThat(initial.rolesMask()).isEqualTo(NodeRole.toMask(
                    EnumSet.of(NodeRole.SCHEDULER, NodeRole.WORKER, NodeRole.CONSOLE)));
            assertThat(initial.registeredHandlers()).containsExactly("a-job", "z-job");
            assertThat(initial.status()).isEqualTo(WorkerNodeStatus.ONLINE);
            assertThat(initial.activeCount()).isZero();

            String execId = client.enqueue(EnqueueRequest.immediate("z-job", null));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            engine.sendNodeHeartbeatOnce();
            assertThat(client.findWorkerNode("node-hb-1").orElseThrow().activeCount()).isEqualTo(1);

            // 刚好 45s 仍属 ONLINE；45s + 1ms 自动判定 OFFLINE
            clock.advance(Duration.ofSeconds(45));
            assertThat(engine.markOfflineNodesOnce()).isZero();
            assertThat(client.findWorkerNode("node-hb-1").orElseThrow().status()).isEqualTo(WorkerNodeStatus.ONLINE);

            clock.advance(Duration.ofMillis(1));
            assertThat(engine.markOfflineNodesOnce()).isEqualTo(1);
            WorkerNodeInfo offlineNode = client.findWorkerNode("node-hb-1").orElseThrow();
            assertThat(offlineNode.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
            assertThat(offlineNode.activeCount())
                    .as("被动超时巡检标记 OFFLINE 时必须同步清零 active_count")
                    .isZero();

            // 重新心跳恢复 ONLINE
            engine.sendNodeHeartbeatOnce();
            assertThat(client.findWorkerNode("node-hb-1").orElseThrow().status()).isEqualTo(WorkerNodeStatus.ONLINE);
            assertThat(client.listWorkerNodes()).hasSize(1);

            release.countDown();
            awaitTerminal(client, execId);
        }
    }

    @Test
    void virtualThreadsAndSemaphoreBackpressureWorkWithDatabaseSyncedClock() throws Exception {
        JdbcDataSource ds = createMigratedH2(Clock.systemUTC());
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicInteger currentActive = new AtomicInteger();
        AtomicInteger peakActive = new AtomicInteger();
        AtomicInteger virtualRuns = new AtomicInteger();
        int totalTasks = 6;
        CountDownLatch doneLatch = new CountDownLatch(totalTasks);

        SimpleJobHandler concurrentJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "vt-backpressure-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int active = currentActive.incrementAndGet();
                peakActive.accumulateAndGet(active, Math::max);
                if (VirtualThreadExecutors.isCurrentThreadVirtual()) {
                    virtualRuns.incrementAndGet();
                }
                try {
                    Thread.sleep(40);
                    return JobResult.ok();
                } finally {
                    currentActive.decrementAndGet();
                    doneLatch.countDown();
                }
            }
        };

        try (DatabaseSyncedClock syncedClock = DatabaseSyncedClock.builder(
                new JdbcDatabaseTimeSource(provider, dialect))
                .syncInterval(Duration.ofSeconds(60))
                .build()) {
            syncedClock.start();
            assertThat(syncedClock.isCalibrated()).isTrue();

            JobEngineConfig config = JobEngineConfig.builder()
                    .nodeId("node-vt-bp")
                    .schedulerEnabled(false)
                    .maxConcurrency(2)
                    .virtualThreads(true)
                    .pollMinBackoff(Duration.ofMillis(20))
                    .pollMaxBackoff(Duration.ofMillis(60))
                    .heartbeatInterval(Duration.ofSeconds(15))
                    .build();

            try (JobEngine engine = buildEngine(ds, syncedClock, config, new InMemoryScheduleWakeupNotifier(),
                    events, concurrentJob)) {
                engine.start();
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < totalTasks; i++) {
                    ids.add(engine.client().enqueue(EnqueueRequest.immediate("vt-backpressure-job", null)));
                }
                assertThat(doneLatch.await(10, TimeUnit.SECONDS)).isTrue();
                for (String id : ids) {
                    assertThat(awaitTerminal(engine.client(), id).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                }
                assertThat(peakActive.get()).isBetween(1, 2);
                if (Runtime.version().feature() >= 21) {
                    assertThat(engine.isVirtualThreadsActive()).isTrue();
                    assertThat(virtualRuns.get()).isEqualTo(totalTasks);
                }
            }
        }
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
        throw new AssertionError("等待执行进入终态超时: id=" + executionId + ", status=" + last.status());
    }

    private long queryLong(JdbcDataSource ds, String sql, String id) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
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
