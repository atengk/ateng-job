package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 集成测试：验证 {@code ONE_SHOT} 延迟任务、{@code TransactionalEnqueue} 同事务原子性、
 * 活跃态 {@code bizKey} 冲突策略（{@code IGNORE_EXISTING} / {@code RESCHEDULE_IF_PENDING}）、
 * 按 {@code bizKey} 取消及事务提交后唤醒契约。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class TransactionalEnqueueIntegrationTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    private record OrderParams(long orderId, String tag) {
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant next) {
            current.set(next);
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

    private static final class RecordingWakeupNotifier implements ScheduleWakeupNotifier {
        private final InMemoryScheduleWakeupNotifier delegate = new InMemoryScheduleWakeupNotifier();
        private final CopyOnWriteArrayList<String> calls = new CopyOnWriteArrayList<>();
        private final Consumer<String> onNotify;

        RecordingWakeupNotifier(Consumer<String> onNotify) {
            this.onNotify = onNotify;
        }

        @Override
        public void notifyDue(String workerGroup) {
            if (onNotify != null) {
                onNotify.accept(workerGroup);
            }
            calls.add(workerGroup);
            delegate.notifyDue(workerGroup);
        }

        @Override
        public AutoCloseable subscribe(String workerGroup, Runnable listener) {
            return delegate.subscribe(workerGroup, listener);
        }
    }

    private JdbcDataSource createMigratedH2WithOrderTable(Clock clock) throws SQLException {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_tx_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, clock).migrate();
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE demo_orders (id BIGINT PRIMARY KEY, status VARCHAR(32) NOT NULL)");
        }
        return ds;
    }

    private JobEngine buildEngine(ThreadBoundConnectionProvider provider,
                                  Clock clock,
                                  JobEngineConfig config,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  JobHandler<?>... handlers) {
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
                .executionStore(new JdbcJobExecutionStore(provider, dialect))
                .executionTransport(transport)
                .wakeupNotifier(wakeupNotifier)
                .transactionHookRegistry(provider)
                .logStore(logStore)
                .eventSink(ExecutionEventSink.noop())
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    @Test
    void sameTransactionCommitRunsAfterDelayAndRollbackLeavesZeroRows() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-timeout";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) {
                return JobResult.ok("closed:" + params.orderId() + ":" + params.tag());
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-tx")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, new InMemoryScheduleWakeupNotifier(), handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 提交分支：业务订单与延迟 30m 的 ONE_SHOT 任务同事务提交
            String committedId = provider.executeInTransaction(() -> {
                insertOrder(provider, 1L, "PENDING");
                return client.enqueue(EnqueueRequest.builder("order-timeout")
                        .delay(Duration.ofMinutes(30))
                        .bizKey("order-1")
                        .params(new OrderParams(1L, "commit"))
                        .build());
            });

            assertThat(countRows(ds, "SELECT COUNT(*) FROM demo_orders WHERE id = 1")).isEqualTo(1);
            JobExecution beforeDue = client.findExecution(committedId).orElseThrow();
            assertThat(beforeDue.triggerSource()).isEqualTo(TriggerSource.ONE_SHOT);
            assertThat(beforeDue.scheduledAt()).isEqualTo(base.plus(Duration.ofMinutes(30)).toEpochMilli());
            assertThat(beforeDue.status()).isEqualTo(JobExecutionStatus.PENDING);

            // 推进到 T0 + 29m：尚未到期，必须保持 PENDING
            clock.set(base.plus(Duration.ofMinutes(29)));
            Thread.sleep(100);
            assertThat(client.findExecution(committedId).orElseThrow().status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(client.isExecutionActive(committedId)).isTrue();

            // 推进到 T0 + 30m：立即执行并收口至 SUCCEEDED
            clock.set(base.plus(Duration.ofMinutes(30)));
            JobExecution done = awaitTerminal(client, committedId);
            assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(done.resultSummary()).isEqualTo("closed:1:commit");
            assertThat(client.isExecutionActive(committedId)).isFalse();

            // 2. 回滚分支：抛异常后业务表、热表与冷表均应零残留
            assertThatThrownBy(() -> provider.runInTransaction(() -> {
                insertOrder(provider, 2L, "PENDING");
                client.enqueue(EnqueueRequest.builder("order-timeout")
                        .delay(Duration.ofMinutes(30))
                        .bizKey("order-2")
                        .params(new OrderParams(2L, "rollback"))
                        .build());
                throw new IllegalStateException("simulate-rollback");
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("simulate-rollback");

            assertThat(countRows(ds, "SELECT COUNT(*) FROM demo_orders WHERE id = 2")).isZero();
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution_active WHERE biz_key = 'order-2'"))
                    .isZero();
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'order-2'"))
                    .isZero();
        }
    }

    @Test
    void ignoreExistingReturnsExistingIdWithoutColdOrphanOrOuterTxPollution() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-ignore";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) {
                return JobResult.ok();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-ignore")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, new InMemoryScheduleWakeupNotifier(), handler)) {
            engine.start();
            JobClient client = engine.client();

            String firstId = client.enqueue(EnqueueRequest.builder("order-ignore")
                    .delay(Duration.ofMinutes(30))
                    .bizKey("order-101")
                    .params(new OrderParams(101L, "first"))
                    .build());

            // 在外层业务事务内重复提交相同活跃 bizKey：必须返回原 ID、零冷表孤儿且不污染外层事务提交
            String duplicateId = provider.executeInTransaction(() -> {
                insertOrder(provider, 101L, "CREATED");
                return client.enqueue(EnqueueRequest.builder("order-ignore")
                        .delay(Duration.ofMinutes(10))
                        .bizKey("order-101")
                        .params(new OrderParams(101L, "duplicate"))
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build());
            });

            assertThat(duplicateId).isEqualTo(firstId);
            assertThat(countRows(ds, "SELECT COUNT(*) FROM demo_orders WHERE id = 101")).isEqualTo(1);
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution_active")).isEqualTo(1);
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution")).isEqualTo(1);
            assertThat(client.findExecution(firstId).orElseThrow().paramsSnapshot()).contains("first");
        }
    }

    @Test
    void nullAndBlankBizKeyAllowConcurrentInsertsAndTerminalStatesAllowReentry() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-reenter";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) {
                if ("fail".equals(params.tag())) {
                    return JobResult.failed("BIZ_ERR", "模拟业务失败");
                }
                return JobResult.ok("ok:" + params.tag());
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-reenter")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, new InMemoryScheduleWakeupNotifier(), handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 8 线程并发写入 bizKey = null（以及空白键），验证单列可空 UNIQUE 索引全部放行
            int concurrency = 8;
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            Set<String> nullKeyIds = new HashSet<>();
            try {
                CountDownLatch ready = new CountDownLatch(concurrency);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> futures = new ArrayList<>();
                for (int i = 0; i < concurrency; i++) {
                    String bizKey = (i == 0) ? "   " : null;
                    long orderId = 1000L + i;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        start.await();
                        return client.enqueue(EnqueueRequest.builder("order-reenter")
                                .delay(Duration.ofHours(1))
                                .bizKey(bizKey)
                                .params(new OrderParams(orderId, "null-key"))
                                .build());
                    }));
                }
                ready.await();
                start.countDown();
                for (Future<String> future : futures) {
                    nullKeyIds.add(future.get(10, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(nullKeyIds).hasSize(concurrency);
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution_active")).isEqualTo(concurrency);
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution")).isEqualTo(concurrency);

            // 2. 依次验证 SUCCEEDED -> FAILED -> CANCELLED 三类终态释放热表后同 bizKey 均可立即重入
            String bizKey = "reenter-order-1";
            String id1 = client.enqueue(EnqueueRequest.builder("order-reenter")
                    .bizKey(bizKey)
                    .params(new OrderParams(1L, "ok-1"))
                    .build());
            assertThat(awaitTerminal(client, id1).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(client.isExecutionActive(id1)).isFalse();

            String id2 = client.enqueue(EnqueueRequest.builder("order-reenter")
                    .bizKey(bizKey)
                    .params(new OrderParams(1L, "fail"))
                    .build());
            assertThat(id2).isNotEqualTo(id1);
            assertThat(awaitTerminal(client, id2).status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(client.isExecutionActive(id2)).isFalse();

            String id3 = client.enqueue(EnqueueRequest.builder("order-reenter")
                    .delay(Duration.ofHours(1))
                    .bizKey(bizKey)
                    .params(new OrderParams(1L, "to-cancel"))
                    .build());
            assertThat(id3).isNotIn(id1, id2);
            assertThat(client.cancelByBizKey("order-reenter", bizKey)).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(client.findExecution(id3).orElseThrow().status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(client.isExecutionActive(id3)).isFalse();

            String id4 = client.enqueue(EnqueueRequest.builder("order-reenter")
                    .bizKey(bizKey)
                    .params(new OrderParams(1L, "ok-after-cancel"))
                    .build());
            assertThat(id4).isNotIn(id1, id2, id3);
            assertThat(awaitTerminal(client, id4).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
        }
    }

    @Test
    void rescheduleIfPendingUpdatesHotAndColdAndRejectsRunningWithoutMutation() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);

        CountDownLatch enteredRunning = new CountDownLatch(1);
        CountDownLatch releaseRunning = new CountDownLatch(1);
        AtomicReference<OrderParams> runningObservedParams = new AtomicReference<>();

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-reschedule";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) throws Exception {
                if ("running-v1".equals(params.tag())) {
                    runningObservedParams.set(params);
                    enteredRunning.countDown();
                    releaseRunning.await(10, TimeUnit.SECONDS);
                }
                return JobResult.ok("seen:" + params.tag());
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-reschedule")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, new InMemoryScheduleWakeupNotifier(), handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. PENDING 态重排：热冷两表同步更新 scheduled_at 与 params_snapshot
            String pendingId = client.enqueue(EnqueueRequest.builder("order-reschedule")
                    .delay(Duration.ofMinutes(30))
                    .bizKey("order-201")
                    .params(new OrderParams(201L, "v1"))
                    .build());

            String rescheduledId = client.enqueue(EnqueueRequest.builder("order-reschedule")
                    .delay(Duration.ofMinutes(5))
                    .bizKey("order-201")
                    .params(new OrderParams(201L, "v2"))
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build());

            long expectedAt = base.plus(Duration.ofMinutes(5)).toEpochMilli();
            assertThat(rescheduledId).isEqualTo(pendingId);
            assertThat(queryLong(ds, "SELECT scheduled_at FROM ateng_job_execution_active WHERE id = ?", pendingId))
                    .isEqualTo(expectedAt);
            assertThat(queryLong(ds, "SELECT version FROM ateng_job_execution_active WHERE id = ?", pendingId))
                    .isEqualTo(1L);
            JobExecution coldPending = client.findExecution(pendingId).orElseThrow();
            assertThat(coldPending.scheduledAt()).isEqualTo(expectedAt);
            assertThat(coldPending.paramsSnapshot()).contains("v2");

            clock.set(Instant.ofEpochMilli(expectedAt));
            JobExecution pendingDone = awaitTerminal(client, pendingId);
            assertThat(pendingDone.resultSummary()).isEqualTo("seen:v2");

            // 2. RUNNING 态重排：抛 ExecutionAlreadyRunningException，不改运行中入参且不污染外层事务
            String runningId = client.enqueue(EnqueueRequest.builder("order-reschedule")
                    .bizKey("order-202")
                    .params(new OrderParams(202L, "running-v1"))
                    .build());
            assertThat(enteredRunning.await(10, TimeUnit.SECONDS)).isTrue();

            AtomicReference<ExecutionAlreadyRunningException> caught = new AtomicReference<>();
            provider.runInTransaction(() -> {
                insertOrder(provider, 202L, "PAID");
                try {
                    client.enqueue(EnqueueRequest.builder("order-reschedule")
                            .delay(Duration.ofMinutes(1))
                            .bizKey("order-202")
                            .params(new OrderParams(202L, "tampered-v2"))
                            .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                            .build());
                } catch (ExecutionAlreadyRunningException ex) {
                    caught.set(ex);
                }
            });

            assertThat(caught.get()).isNotNull();
            assertThat(caught.get().getExecutionId()).isEqualTo(runningId);
            assertThat(caught.get().getDefinitionKey()).isEqualTo("order-reschedule");
            assertThat(caught.get().getBizKey()).isEqualTo("order-202");
            assertThat(countRows(ds, "SELECT COUNT(*) FROM demo_orders WHERE id = 202")).isEqualTo(1);
            assertThat(client.findExecution(runningId).orElseThrow().paramsSnapshot())
                    .contains("running-v1")
                    .doesNotContain("tampered-v2");

            releaseRunning.countDown();
            JobExecution runningDone = awaitTerminal(client, runningId);
            assertThat(runningDone.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(runningObservedParams.get().tag()).isEqualTo("running-v1");
        }
    }

    @Test
    void cancelByBizKeyHandlesPendingRunningAndMissing() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);

        CountDownLatch enteredRunning = new CountDownLatch(1);
        CountDownLatch releaseRunning = new CountDownLatch(1);

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-cancel";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) throws Exception {
                if ("running".equals(params.tag())) {
                    enteredRunning.countDown();
                    releaseRunning.await(10, TimeUnit.SECONDS);
                }
                return JobResult.ok();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-cancel")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, new InMemoryScheduleWakeupNotifier(), handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 不存在 / 空键均返回 NOT_FOUND
            assertThat(client.cancelByBizKey("order-cancel", "missing")).isEqualTo(CancelResult.NOT_FOUND);
            assertThat(client.cancelByBizKey("order-cancel", "   ")).isEqualTo(CancelResult.NOT_FOUND);
            assertThat(client.cancelByBizKey("order-cancel", null)).isEqualTo(CancelResult.NOT_FOUND);

            // 2. PENDING 态：原子删热表并将冷表置为 CANCELLED
            String pendingId = client.enqueue(EnqueueRequest.builder("order-cancel")
                    .delay(Duration.ofMinutes(30))
                    .bizKey("cancel-pending")
                    .params(new OrderParams(301L, "pending"))
                    .build());
            assertThat(client.cancelByBizKey("order-cancel", "cancel-pending"))
                    .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(client.isExecutionActive(pendingId)).isFalse();
            JobExecution cancelled = client.findExecution(pendingId).orElseThrow();
            assertThat(cancelled.status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(cancelled.cancelRequested()).isTrue();
            assertThat(cancelled.finishedAt()).isEqualTo(base.toEpochMilli());
            assertThat(client.cancelByBizKey("order-cancel", "cancel-pending")).isEqualTo(CancelResult.NOT_FOUND);

            // 3. RUNNING 态：热冷两表同步置 cancel_requested = 1 且热表行保留直至执行结束
            String runningId = client.enqueue(EnqueueRequest.builder("order-cancel")
                    .bizKey("cancel-running")
                    .params(new OrderParams(302L, "running"))
                    .build());
            assertThat(enteredRunning.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(client.cancelByBizKey("order-cancel", "cancel-running"))
                    .isEqualTo(CancelResult.CANCEL_REQUESTED);
            assertThat(client.isExecutionActive(runningId)).isTrue();
            assertThat(queryLong(ds, "SELECT cancel_requested FROM ateng_job_execution_active WHERE id = ?", runningId))
                    .isEqualTo(1L);
            JobExecution runningCold = client.findExecution(runningId).orElseThrow();
            assertThat(runningCold.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(runningCold.cancelRequested()).isTrue();

            // 推进时钟验证已取消的 PENDING 实例不会被重新执行
            clock.set(base.plus(Duration.ofMinutes(60)));
            Thread.sleep(80);
            assertThat(client.findExecution(pendingId).orElseThrow().status()).isEqualTo(JobExecutionStatus.CANCELLED);

            releaseRunning.countDown();
            awaitTerminal(client, runningId);
            assertThat(client.isExecutionActive(runningId)).isFalse();
        }
    }

    @Test
    void wakeupNotifierFiresOnlyAfterCommitAndNeverOnRollbackOrIgnoreHit() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        AtomicReference<String> lastCommittedId = new AtomicReference<>();
        List<Long> visibleRowsDuringWakeup = new CopyOnWriteArrayList<>();

        RecordingWakeupNotifier notifier = new RecordingWakeupNotifier(group -> {
            assertThat(provider.isTransactionActive()).isFalse();
            String id = lastCommittedId.get();
            if (id != null) {
                visibleRowsDuringWakeup.add(queryScalarCount(ds,
                        "SELECT COUNT(*) FROM ateng_job_execution_active WHERE id = ?", id));
            }
        });

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-wake";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) {
                return JobResult.ok();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-wake")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, notifier, handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 提交前必须为 0 次，提交后触发 1 次且独立连接可见已提交记录
            provider.runInTransaction(() -> {
                String id = client.enqueue(EnqueueRequest.builder("order-wake")
                        .delay(Duration.ofMinutes(10))
                        .bizKey("wake-1")
                        .params(new OrderParams(401L, "commit"))
                        .build());
                lastCommittedId.set(id);
                assertThat(notifier.calls).isEmpty();
            });
            assertThat(notifier.calls).hasSize(1);
            assertThat(visibleRowsDuringWakeup).containsExactly(1L);

            // 2. 回滚分支：不得触发任何唤醒
            assertThatThrownBy(() -> provider.runInTransaction(() -> {
                client.enqueue(EnqueueRequest.builder("order-wake")
                        .delay(Duration.ofMinutes(10))
                        .bizKey("wake-rollback")
                        .params(new OrderParams(402L, "rollback"))
                        .build());
                throw new IllegalStateException("rollback-no-wakeup");
            }))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(notifier.calls).hasSize(1);

            // 3. IGNORE_EXISTING 幂等命中：不新增唤醒
            provider.runInTransaction(() -> client.enqueue(EnqueueRequest.builder("order-wake")
                    .delay(Duration.ofMinutes(5))
                    .bizKey("wake-1")
                    .params(new OrderParams(401L, "dup"))
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build()));
            assertThat(notifier.calls).hasSize(1);

            // 4. RESCHEDULE_IF_PENDING 更新 PENDING：提交前不唤醒，提交后再唤醒 1 次
            provider.runInTransaction(() -> {
                client.enqueue(EnqueueRequest.builder("order-wake")
                        .delay(Duration.ofMinutes(2))
                        .bizKey("wake-1")
                        .params(new OrderParams(401L, "rescheduled"))
                        .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                        .build());
                assertThat(notifier.calls).hasSize(1);
            });
            assertThat(notifier.calls).hasSize(2);
        }
    }

    @Test
    void handlesConcurrentSameBizKeyTenantsDiscardedReentryRescheduleRollbackAndRawExternalTx() throws Exception {
        Instant base = Instant.parse("2026-12-27T02:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2WithOrderTable(clock);
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        RecordingWakeupNotifier notifier = new RecordingWakeupNotifier(null);
        CountDownLatch enteredRunning = new CountDownLatch(1);
        CountDownLatch releaseRunning = new CountDownLatch(1);

        JobHandler<OrderParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "order-edge";
            }

            @Override
            public Class<OrderParams> parameterType() {
                return OrderParams.class;
            }

            @Override
            public JobResult execute(JobContext ctx, OrderParams params) throws Exception {
                if ("block-running".equals(params.tag())) {
                    enteredRunning.countDown();
                    releaseRunning.await(10, TimeUnit.SECONDS);
                }
                return JobResult.ok();
            }
        };

        // 额外在 tenant-b 预置同名定义，验证多租户活跃 bizKey 隔离
        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-edge")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = buildEngine(provider, clock, config, notifier, handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 8 线程并发提交相同 bizKey（IGNORE_EXISTING）：全部收敛到同一 executionId 且冷表零孤儿
            ExecutorService pool = Executors.newFixedThreadPool(8);
            Set<String> ids = new HashSet<>();
            try {
                CountDownLatch ready = new CountDownLatch(8);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    long seq = i;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        start.await();
                        return client.enqueue(EnqueueRequest.builder("order-edge")
                                .delay(Duration.ofHours(1))
                                .bizKey("race-biz-1")
                                .params(new OrderParams(seq, "race"))
                                .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                                .build());
                    }));
                }
                ready.await();
                start.countDown();
                for (Future<String> future : futures) {
                    ids.add(future.get(10, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(ids).hasSize(1);
            String raceId = ids.iterator().next();
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'race-biz-1'"))
                    .isEqualTo(1);
            assertThat(notifier.calls).hasSize(1);

            // 2. PENDING 重排所在外层事务回滚：scheduled_at 与 params_snapshot 必须恢复原值
            long originalScheduledAt = client.findExecution(raceId).orElseThrow().scheduledAt();
            assertThatThrownBy(() -> provider.runInTransaction(() -> {
                client.enqueue(EnqueueRequest.builder("order-edge")
                        .delay(Duration.ofMinutes(1))
                        .bizKey("race-biz-1")
                        .params(new OrderParams(99L, "rolled-back-v2"))
                        .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                        .build());
                throw new IllegalStateException("rollback-reschedule");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(queryLong(ds, "SELECT scheduled_at FROM ateng_job_execution_active WHERE id = ?", raceId))
                    .isEqualTo(originalScheduledAt);
            assertThat(client.findExecution(raceId).orElseThrow().paramsSnapshot())
                    .contains("race")
                    .doesNotContain("rolled-back-v2");
            assertThat(notifier.calls).hasSize(1);

            // 3. 模拟 DISCARDED 终态移出热表后，相同 bizKey 可立即重入新实例
            try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("DELETE FROM ateng_job_execution_active WHERE id = '" + raceId + "'");
                stmt.executeUpdate("UPDATE ateng_job_execution SET status = 'DISCARDED' WHERE id = '" + raceId + "'");
            }
            String reenteredId = client.enqueue(EnqueueRequest.builder("order-edge")
                    .delay(Duration.ofHours(1))
                    .bizKey("race-biz-1")
                    .params(new OrderParams(200L, "after-discarded"))
                    .build());
            assertThat(reenteredId).isNotEqualTo(raceId);
            assertThat(notifier.calls).hasSize(2);

            // 4. 多租户隔离：复制同名定义到 tenant-b，同 bizKey 互不冲突
            try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        INSERT INTO ateng_job_definition (
                            id, tenant_id, definition_key, worker_group, handler_name, display_name,
                            description, trigger_type, trigger_config, default_params, params_schema,
                            overlapping_policy, misfire_policy, misfire_threshold_ms, max_concurrency,
                            max_queue_size, running_count, max_retries, retry_backoff_ms, failover_max_retries,
                            timeout_ms, enabled, next_fire_at, last_fire_at, consecutive_failures,
                            alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                            calendar_key, source, updated_by, version, created_at, updated_at
                        )
                        SELECT 'tenant-b-def-id', 'tenant-b', definition_key, worker_group, handler_name,
                               display_name, description, trigger_type, trigger_config, default_params,
                               params_schema, overlapping_policy, misfire_policy, misfire_threshold_ms,
                               max_concurrency, max_queue_size, running_count, max_retries, retry_backoff_ms,
                               failover_max_retries, timeout_ms, enabled, next_fire_at, last_fire_at,
                               consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at,
                               suppressed_alert_count, calendar_key, source, updated_by, version, created_at, updated_at
                        FROM ateng_job_definition
                        WHERE tenant_id = 'default' AND definition_key = 'order-edge'
                        """);
            }
            String tenantBId = client.enqueue(EnqueueRequest.builder("order-edge")
                    .tenantId("tenant-b")
                    .delay(Duration.ofHours(1))
                    .bizKey("race-biz-1")
                    .params(new OrderParams(201L, "tenant-b"))
                    .build());
            assertThat(tenantBId).isNotEqualTo(reenteredId);
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution_active WHERE biz_key = 'race-biz-1'"))
                    .isEqualTo(2);

            // 5. RUNNING 态重排抛冲突异常时不得产生任何唤醒
            int wakeBeforeRunning = notifier.calls.size();
            String runningId = client.enqueue(EnqueueRequest.builder("order-edge")
                    .bizKey("running-no-wake")
                    .params(new OrderParams(300L, "block-running"))
                    .build());
            assertThat(enteredRunning.await(10, TimeUnit.SECONDS)).isTrue();
            int wakeDuringRunning = notifier.calls.size();
            assertThat(wakeDuringRunning).isEqualTo(wakeBeforeRunning + 1);
            assertThatThrownBy(() -> client.enqueue(EnqueueRequest.builder("order-edge")
                    .bizKey("running-no-wake")
                    .params(new OrderParams(300L, "tamper"))
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build()))
                    .isInstanceOf(ExecutionAlreadyRunningException.class);
            assertThat(notifier.calls).hasSize(wakeDuringRunning);
            releaseRunning.countDown();
            awaitTerminal(client, runningId);

            // 6. 原生 !prevAutoCommit 外部事务（即使 isTransactionActive() 返回 false）：存储层不越权提交或改 autoCommit
            try (Connection rawConn = ds.getConnection()) {
                rawConn.setAutoCommit(false);
                ConnectionProvider rawProvider = new ConnectionProvider() {
                    @Override
                    public Connection getConnection() {
                        return rawConn;
                    }

                    @Override
                    public void releaseConnection(Connection connection) {
                        // 交由外部 try-with-resources 管理
                    }
                };
                SqlDialect dialect = DialectDetector.detect(rawProvider);
                JdbcJobExecutionStore rawStore = new JdbcJobExecutionStore(rawProvider, dialect);
                JobExecution baseExec = client.findExecution(reenteredId).orElseThrow();
                JobExecution manualTxExec = new JobExecution(
                        "01950000-0000-7000-8000-000000000099",
                        baseExec.tenantId(), baseExec.definitionId(), baseExec.definitionKey(),
                        baseExec.workerGroup(), baseExec.handlerName(), TriggerSource.ONE_SHOT,
                        null, JobExecutionStatus.PENDING, base.plus(Duration.ofHours(1)).toEpochMilli(),
                        null, null, 1, 0, 0, null, false, "raw-ext-tx",
                        baseExec.paramsSnapshot(), null, null, null, null, null, null, null, null,
                        base.toEpochMilli(), base.toEpochMilli()
                );
                rawStore.enqueue(manualTxExec, BizKeyConflictPolicy.IGNORE_EXISTING);
                assertThat(rawConn.getAutoCommit()).isFalse();
                rawConn.rollback();
            }
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution_active WHERE biz_key = 'raw-ext-tx'"))
                    .isZero();
            assertThat(countRows(ds, "SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'raw-ext-tx'"))
                    .isZero();
        }
    }

    private void insertOrder(ThreadBoundConnectionProvider provider, long orderId, String status) throws SQLException {
        Connection conn = provider.getConnection();
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO demo_orders (id, status) VALUES (?, ?)")) {
            ps.setLong(1, orderId);
            ps.setString(2, status);
            ps.executeUpdate();
        } finally {
            provider.releaseConnection(conn);
        }
    }

    private long countRows(JdbcDataSource ds, String sql) throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private long queryScalarCount(JdbcDataSource ds, String sql, String param) {
        try {
            return queryLong(ds, sql, param);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private long queryLong(JdbcDataSource ds, String sql, String param) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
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
}
