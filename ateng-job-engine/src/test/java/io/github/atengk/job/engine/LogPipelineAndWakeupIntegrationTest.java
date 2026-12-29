package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenSession;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenSessionFactory;
import io.github.atengk.job.storage.jdbc.wakeup.PostgresListenWakeupNotifier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1 结构化日志自动攒批、跨 attempt 分段与 50,000 行截断护栏集成测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class LogPipelineAndWakeupIntegrationTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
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
        ds.setURL("jdbc:h2:mem:ateng_job_log_pipe_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), clock).migrate();
        return ds;
    }

    @Test
    void batchesLogsDuringExecutionAndFlushesViaTransportBeforeCompletion() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T09:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport delegate = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        CopyOnWriteArrayList<Integer> batchSizes = new CopyOnWriteArrayList<>();
        ExecutionTransport recordingTransport = new ForwardingExecutionTransport(delegate) {
            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                batchSizes.add(entries.size());
                super.appendLogs(entries);
            }
        };

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "batch-log-job";
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                // 写入 5 条：超过 logBatchSize=3 会立即触发攒批刷盘；剩余 2 条在后台定时刷写中落盘
                ctx.log().info("step-{}", 1);
                ctx.log().info("step-{}", 2);
                ctx.log().warn("step-{}", 3);
                ctx.log().error("step-{}", 4);
                ctx.log().info("step-{}", 5);
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                ctx.log().info("step-{}", 6);
                return JobResult.ok("done");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-batch")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(80))
                .logBatchSize(3)
                .logFlushInterval(Duration.ofMillis(50))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(recordingTransport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(handler)
                .build()) {
            engine.start();
            JobClient client = engine.client();
            String executionId = client.enqueue(EnqueueRequest.immediate("batch-log-job", null));

            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            // 任务尚未完成时，前 5 条日志应已通过阈值触发 + 周期刷写全部落盘可读
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            List<ExecutionLogEntry> inFlightLogs = List.of();
            while (System.nanoTime() < deadline) {
                inFlightLogs = client.queryLogs(executionId, 1, 0, 20);
                if (inFlightLogs.size() >= 5) {
                    break;
                }
                Thread.sleep(20);
            }
            assertThat(inFlightLogs).hasSize(5);
            assertThat(inFlightLogs).extracting(ExecutionLogEntry::message)
                    .containsExactly("step-1", "step-2", "step-3", "step-4", "step-5");
            assertThat(inFlightLogs).extracting(ExecutionLogEntry::level)
                    .containsExactly(LogLevel.INFO, LogLevel.INFO, LogLevel.WARN, LogLevel.ERROR, LogLevel.INFO);
            assertThat(batchSizes).anyMatch(size -> size == 3);

            release.countDown();
            JobExecution finished = awaitTerminal(client, executionId, Duration.ofSeconds(5));
            assertThat(finished.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            List<ExecutionLogEntry> allLogs = client.queryLogs(executionId, 1, 0, 20);
            assertThat(allLogs).hasSize(6);
            assertThat(allLogs).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        }
    }

    @Test
    void isolatesLogsPerAttemptAcrossRetryAndLeaseFailover() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T09:10:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        // 1. 业务异常重试场景：attempt 1 失败 -> attempt 2 成功，两段日志各自独立
        AtomicInteger retryCounter = new AtomicInteger(0);
        SimpleJobHandler retryHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "retry-log-job";
            }

            @Override
            public int maxRetries() {
                return 1;
            }

            @Override
            public long retryBackoffMs() {
                return 1000L;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                int run = retryCounter.incrementAndGet();
                ctx.log().info("attempt={} started", ctx.attempt());
                if (run == 1) {
                    ctx.log().error("attempt={} transient error", ctx.attempt());
                    return JobResult.failed("TEMP", "boom");
                }
                ctx.log().info("attempt={} recovered", ctx.attempt());
                return JobResult.ok("ok");
            }
        };

        JobEngineConfig retryCfg = JobEngineConfig.builder()
                .nodeId("node-retry")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(retryCfg)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(retryHandler)
                .build()) {
            engine.start();
            JobClient client = engine.client();
            String retryExecId = client.enqueue(EnqueueRequest.immediate("retry-log-job", null));

            // 等待 attempt 1 回拨到 attempt 2 PENDING
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < waitDeadline) {
                JobExecution snap = client.findExecution(retryExecId).orElseThrow();
                if (snap.attempt() == 2 && snap.status() == JobExecutionStatus.PENDING) {
                    break;
                }
                Thread.sleep(20);
            }
            clock.advance(Duration.ofSeconds(5));

            JobExecution finished = awaitTerminal(client, retryExecId, Duration.ofSeconds(5));
            assertThat(finished.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(finished.attempt()).isEqualTo(2);

            List<ExecutionLogEntry> attempt1Logs = client.queryLogs(retryExecId, 1, 0, 10);
            List<ExecutionLogEntry> attempt2Logs = client.queryLogs(retryExecId, 2, 0, 10);
            assertThat(attempt1Logs).extracting(ExecutionLogEntry::message)
                    .containsExactly("attempt=1 started", "attempt=1 transient error");
            assertThat(attempt1Logs).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L);
            assertThat(attempt2Logs).extracting(ExecutionLogEntry::message)
                    .containsExactly("attempt=2 started", "attempt=2 recovered");
            assertThat(attempt2Logs).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L);
        }

        // 2. 租约过期 Failover 场景：旧节点写入 attempt=1 日志后宕机，接管节点写入 attempt=2 独立日志
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();

        SimpleJobHandler failoverHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "failover-log-job";
            }

            @Override
            public int failoverMaxRetries() {
                return 1;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ctx.log().info("failover-worker attempt={}", ctx.attempt());
                return JobResult.ok("recovered");
            }
        };

        JobEngineConfig schedCfg = JobEngineConfig.builder()
                .nodeId("node-sched")
                .schedulerEnabled(true)
                .workerEnabled(false)
                .leaseDuration(Duration.ofSeconds(10))
                .build();
        try (JobEngine schedEngine = JobEngine.builder()
                .clock(clock)
                .config(schedCfg)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(failoverHandler)
                .build()) {
            schedEngine.start();
            String execId = schedEngine.client().enqueue(EnqueueRequest.immediate("failover-log-job", null));

            // 模拟已宕机节点认领 attempt=1 并刷出部分日志后失联（不续租也不上报终态）
            long now = clock.millis();
            List<ClaimedExecution> claimed = transport.claimBatch(
                    "dead-worker", "default", List.of("failover-log-job"), now, now + 10_000L, 1);
            assertThat(claimed).hasSize(1);
            transport.appendLogs(List.of(
                    new ExecutionLogEntry(execId, 1, 1, "default", LogLevel.INFO, now + 100, "dead-worker partial log")
            ));

            // 推进时钟触发过期租约回收 -> attempt 递增为 2
            clock.advance(Duration.ofSeconds(15));
            assertThat(schedEngine.sweepExpiredLeasesOnce()).isEqualTo(1);

            // 启动健康执行节点接管 attempt=2
            JobEngineConfig healthyWorkerCfg = JobEngineConfig.builder()
                    .nodeId("healthy-worker")
                    .schedulerEnabled(false)
                    .workerEnabled(true)
                    .pollMinBackoff(Duration.ofMillis(20))
                    .pollMaxBackoff(Duration.ofMillis(60))
                    .build();
            try (JobEngine workerEngine = JobEngine.builder()
                    .clock(clock)
                    .config(healthyWorkerCfg)
                    .definitionStore(defStore)
                    .executionStore(execStore)
                    .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                    .executionTransport(transport)
                    .wakeupNotifier(wakeup)
                    .logStore(logStore)
                    .jsonCodec(jsonCodec)
                    .registerHandler(failoverHandler)
                    .build()) {
                workerEngine.start();
                JobExecution done = awaitTerminal(schedEngine.client(), execId, Duration.ofSeconds(5));
                assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(done.attempt()).isEqualTo(2);
                assertThat(done.failoverAttempts()).isEqualTo(1);

                assertThat(schedEngine.client().queryLogs(execId, 1, 0, 10))
                        .extracting(ExecutionLogEntry::message)
                        .containsExactly("dead-worker partial log");
                assertThat(schedEngine.client().queryLogs(execId, 2, 0, 10))
                        .extracting(ExecutionLogEntry::message)
                        .containsExactly("failover-worker attempt=2");
            }
        }
    }

    @Test
    void truncatesRunawayLoggingAtDefaultFiftyThousandLimitAndShortCircuitsTransport() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T09:30:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport delegate = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        AtomicInteger totalEntriesSentToTransport = new AtomicInteger(0);
        ExecutionTransport countingTransport = new ForwardingExecutionTransport(delegate) {
            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                totalEntriesSentToTransport.addAndGet(entries.size());
                super.appendLogs(entries);
            }
        };

        SimpleJobHandler runawayHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "runaway-log-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                // 模拟死循环/失控日志写入 50,500 行，超过默认 50,000 行软上限
                for (int i = 1; i <= 50_500; i++) {
                    ctx.log().info("runaway-line-{}", i);
                }
                return JobResult.ok("finished-with-truncation");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-runaway")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .logBatchSize(500)
                .mirrorLogToSlf4j(false)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(countingTransport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(runawayHandler)
                .build()) {
            engine.start();
            JobClient client = engine.client();
            String executionId = client.enqueue(EnqueueRequest.immediate("runaway-log-job", null));

            JobExecution done = awaitTerminal(client, executionId, Duration.ofSeconds(15));
            assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            // Worker 侧短路防爆：绝不向 ExecutionTransport 发送超限后的 499 条垃圾日志
            assertThat(totalEntriesSentToTransport.get())
                    .isEqualTo(JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION + 1);

            List<ExecutionLogEntry> tail = client.queryLogs(executionId, 1, 49_998L, 10);
            assertThat(tail).hasSize(3);
            assertThat(tail.get(0).message()).isEqualTo("runaway-line-49999");
            assertThat(tail.get(1).message()).isEqualTo("runaway-line-50000");
            assertThat(tail.get(2).seq()).isEqualTo(50_001L);
            assertThat(tail.get(2).level()).isEqualTo(LogLevel.SYSTEM);
            assertThat(JobLogStore.isTruncationNotice(tail.get(2))).isTrue();
        }
    }

    @Test
    void tailsLiveExecutionLogsViaJobClientUntilTerminalCompletion() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T09:40:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = JdbcJobLogStore.builder(provider)
                .tailPollInterval(Duration.ofMillis(40))
                .build();
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        CountDownLatch phase1Flushed = new CountDownLatch(1);
        CountDownLatch proceedToPhase2 = new CountDownLatch(1);

        SimpleJobHandler streamHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "stream-tail-job";
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                ctx.log().info("phase-1-a");
                ctx.log().warn("phase-1-b");
                proceedToPhase2.await(5, TimeUnit.SECONDS);
                ctx.log().info("phase-2-final");
                return JobResult.ok("streamed");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-tail")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .logBatchSize(2)
                .logFlushInterval(Duration.ofMillis(30))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(transport)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(streamHandler)
                .build()) {
            engine.start();
            JobClient client = engine.client();
            String executionId = client.enqueue(EnqueueRequest.immediate("stream-tail-job", null));

            CopyOnWriteArrayList<ExecutionLogEntry> streamed = new CopyOnWriteArrayList<>();
            CountDownLatch completedLatch = new CountDownLatch(1);
            try (AutoCloseable ignored = client.tailLogs(executionId, 1, 0L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> entries) {
                    streamed.addAll(entries);
                    if (streamed.size() >= 2) {
                        phase1Flushed.countDown();
                    }
                }

                @Override
                public void onComplete() {
                    completedLatch.countDown();
                }
            })) {
                assertThat(phase1Flushed.await(3, TimeUnit.SECONDS)).isTrue();
                // 此时任务仍在运行，尾随流尚未结束
                assertThat(completedLatch.getCount()).isEqualTo(1L);

                proceedToPhase2.countDown();
                assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(streamed).extracting(ExecutionLogEntry::message)
                        .containsExactly("phase-1-a", "phase-1-b", "phase-2-final");
            }
        }
    }

    @Test
    void backsOffPollingFrequencyWhenIdleAndWakesImmediatelyOnNotifyDue() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T09:50:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport delegate = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        CopyOnWriteArrayList<Long> emptyPollNanos = new CopyOnWriteArrayList<>();
        CountDownLatch backedOffPollObserved = new CountDownLatch(1);
        ExecutionTransport observingTransport = new ForwardingExecutionTransport(delegate) {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                     long nowMs, long leaseUntilMs, int maxBatch) {
                List<ClaimedExecution> claimed = super.claimBatch(
                        nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
                if (claimed.isEmpty()) {
                    long nowNano = System.nanoTime();
                    if (!emptyPollNanos.isEmpty()) {
                        long gapMs = TimeUnit.NANOSECONDS.toMillis(nowNano - emptyPollNanos.get(emptyPollNanos.size() - 1));
                        if (gapMs >= 300L) {
                            backedOffPollObserved.countDown();
                        }
                    }
                    emptyPollNanos.add(nowNano);
                }
                return claimed;
            }
        };

        CountDownLatch executed = new CountDownLatch(1);
        SimpleJobHandler quickHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "wakeup-quick-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                executed.countDown();
                return JobResult.ok("fast");
            }
        };

        // 50ms -> 100ms -> 200ms -> 400ms -> 1500ms 退避，便于验证空闲降频与收到 notifyDue 秒醒
        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-backoff")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .pollMinBackoff(Duration.ofMillis(50))
                .pollMaxBackoff(Duration.ofMillis(1500))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(observingTransport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(quickHandler)
                .build()) {
            engine.start();

            // 1. 等待拉取循环空闲退避至长间隔（>= 300ms），证明空闲时自动降低 DB 轮询频率
            assertThat(backedOffPollObserved.await(4, TimeUnit.SECONDS)).isTrue();
            int pollsBeforeEnqueue = emptyPollNanos.size();
            assertThat(pollsBeforeEnqueue).isLessThan(12);

            // 2. 此时拉取线程正休眠在长退避窗口（~800ms~1500ms）内，入队触发 notifyDue 必须远早于 maxBackoff 立即唤醒认领
            long enqueueStartNano = System.nanoTime();
            String id = engine.client().enqueue(EnqueueRequest.immediate("wakeup-quick-job", null));
            assertThat(executed.await(500, TimeUnit.MILLISECONDS)).isTrue();
            long wakeupCostMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enqueueStartNano);
            assertThat(wakeupCostMs).isLessThan(500L);
            assertThat(awaitTerminal(engine.client(), id, Duration.ofSeconds(3)).status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
        }
    }

    @Test
    void executesZeroLossJobsWhenPostgresListenDegradesToPollingFallback() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T10:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        // 模拟 PgBouncer 事务池拒绝 LISTEN 与远程 pg_notify
        PostgresListenSessionFactory restrictedFactory = new PostgresListenSessionFactory() {
            @Override
            public PostgresListenSession openListenSession() {
                return new PostgresListenSession() {
                    @Override
                    public void listen(String channel) throws SQLException {
                        throw new SQLException("LISTEN is not supported in transaction pooling mode", "0A000");
                    }

                    @Override
                    public List<String> pollPayloads(int timeoutMillis) {
                        return List.of();
                    }

                    @Override
                    public void ping() {
                    }

                    @Override
                    public void close() {
                    }
                };
            }

            @Override
            public void sendNotify(String channel, String payload) throws SQLException {
                throw new SQLException("pg_notify rejected in transaction pooling", "0A000");
            }
        };

        AtomicInteger executedCount = new AtomicInteger(0);
        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "pg-fallback-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                executedCount.incrementAndGet();
                ctx.log().info("ran-under-polling-fallback");
                return JobResult.ok("ok");
            }
        };

        try (PostgresListenWakeupNotifier workerWakeup = PostgresListenWakeupNotifier.builder(restrictedFactory).build();
             PostgresListenWakeupNotifier remoteProducerWakeup = PostgresListenWakeupNotifier.builder(restrictedFactory).build();
             JobEngine workerEngine = JobEngine.builder()
                     .clock(clock)
                     .config(JobEngineConfig.builder()
                             .nodeId("worker-pg-fallback")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(120))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(transport)
                     .wakeupNotifier(workerWakeup)
                     .logStore(logStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(handler)
                     .build();
             JobEngine producerEngine = JobEngine.builder()
                     .clock(clock)
                     .config(JobEngineConfig.builder()
                             .nodeId("producer-pg-fallback")
                             .schedulerEnabled(false)
                             .workerEnabled(false)
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(transport)
                     .wakeupNotifier(remoteProducerWakeup)
                     .logStore(logStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(handler)
                     .build()) {
            workerEngine.start();
            producerEngine.start();

            // 确认 worker 侧监听已无感降级回轮询模式
            long modeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < modeDeadline
                    && workerWakeup.mode() != PostgresListenWakeupNotifier.ListenerMode.DEGRADED_FALLBACK_ONLY) {
                Thread.sleep(15);
            }
            assertThat(workerWakeup.mode())
                    .isEqualTo(PostgresListenWakeupNotifier.ListenerMode.DEGRADED_FALLBACK_ONLY);

            // 由另一独立进程/节点（独立 notifier，无共享内存唤醒）连续提交 3 条任务，验证轮询兜底 100% 零丢任务
            String id1 = producerEngine.client().enqueue(EnqueueRequest.immediate("pg-fallback-job", null));
            String id2 = producerEngine.client().enqueue(EnqueueRequest.immediate("pg-fallback-job", null));
            String id3 = producerEngine.client().enqueue(EnqueueRequest.immediate("pg-fallback-job", null));

            assertThat(awaitTerminal(workerEngine.client(), id1, Duration.ofSeconds(5)).status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(awaitTerminal(workerEngine.client(), id2, Duration.ofSeconds(5)).status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(awaitTerminal(workerEngine.client(), id3, Duration.ofSeconds(5)).status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(executedCount.get()).isEqualTo(3);
        }
    }

    @Test
    void retainsAndFlushesLogsAfterTransientAppendFailure() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T10:15:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport delegate = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        AtomicInteger appendAttempts = new AtomicInteger(0);
        ExecutionTransport flakyTransport = new ForwardingExecutionTransport(delegate) {
            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                if (appendAttempts.incrementAndGet() == 1) {
                    throw new RuntimeException("simulated transient DB blip during appendLogs");
                }
                super.appendLogs(entries);
            }
        };

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "flaky-log-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                // logBatchSize=2：前 2 条触发首次刷盘并遭遇瞬时异常，随后应保留在队头并随终态刷盘完整落库
                ctx.log().info("entry-1");
                ctx.log().info("entry-2");
                ctx.log().warn("entry-3");
                return JobResult.ok("recovered-logs");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-flaky-log")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .logBatchSize(2)
                .logFlushInterval(Duration.ofMillis(50))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(flakyTransport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(handler)
                .build()) {
            engine.start();
            JobClient client = engine.client();
            String executionId = client.enqueue(EnqueueRequest.immediate("flaky-log-job", null));

            JobExecution done = awaitTerminal(client, executionId, Duration.ofSeconds(5));
            assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(appendAttempts.get()).isGreaterThanOrEqualTo(2);

            List<ExecutionLogEntry> logs = client.queryLogs(executionId, 1, 0L, 10);
            assertThat(logs).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L, 3L);
            assertThat(logs).extracting(ExecutionLogEntry::message)
                    .containsExactly("entry-1", "entry-2", "entry-3");
        }
    }

    private static class ForwardingExecutionTransport implements ExecutionTransport {

        private final ExecutionTransport delegate;

        private ForwardingExecutionTransport(ExecutionTransport delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                 long nowMs, long leaseUntilMs, int maxBatch) {
            return delegate.claimBatch(nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
        }

        @Override
        public HeartbeatResponse heartbeat(HeartbeatRequest request) {
            return delegate.heartbeat(request);
        }

        @Override
        public void appendLogs(List<ExecutionLogEntry> entries) {
            delegate.appendLogs(entries);
        }

        @Override
        public boolean complete(ExecutionCompletion completion) {
            return delegate.complete(completion);
        }

        @Override
        public CompleteResult completeWithEvents(ExecutionCompletion completion) {
            return delegate.completeWithEvents(completion);
        }

        @Override
        public boolean retry(ExecutionRetryRequest request) {
            return delegate.retry(request);
        }

        @Override
        public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
            delegate.registerNodeHeartbeat(heartbeat);
        }

        @Override
        public void deregisterNode(String nodeId, long offlineAtMs) {
            delegate.deregisterNode(nodeId, offlineAtMs);
        }
    }

    private JobExecution awaitTerminal(JobClient client, String executionId, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = client.findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待任务进入终态超时: executionId=" + executionId);
    }
}
