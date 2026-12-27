package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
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
 * 接缝 1 端到端 Walking Skeleton 测试：穿透真实 H2、幂等迁移器、热冷双表与 {@link DirectJdbcTransport}。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JobEngineWalkingSkeletonTest {

    record GreetingParams(String target, int count) {
    }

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
        ds.setURL("jdbc:h2:mem:ateng_job_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        new JdbcSchemaMigrator(provider, clock).migrate();
        return ds;
    }

    private JobEngine buildEngine(JdbcDataSource ds,
                                  Clock clock,
                                  JobEngineConfig config,
                                  ExecutionEventSink eventSink,
                                  JobHandler<?>... handlers) {
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
                .executionStore(new JdbcJobExecutionStore(provider))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .eventSink(eventSink)
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    @Test
    void executesTypedJavaHandlerEndToEndAndMovesOutOfActiveTable() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T03:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();
        AtomicReference<GreetingParams> capturedParams = new AtomicReference<>();
        AtomicReference<String> capturedExecutionId = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);

        JobHandler<GreetingParams> handler = new JobHandler<>() {
            @Override
            public String name() {
                return "greeting-job";
            }

            @Override
            public Class<GreetingParams> parameterType() {
                return GreetingParams.class;
            }

            @Override
            public JobResult execute(JobContext context, GreetingParams params) {
                capturedExecutionId.set(context.executionId());
                capturedParams.set(params);
                context.logInfo("开始问候 " + params.target());
                clock.advance(Duration.ofSeconds(2));
                context.logInfo("已完成 " + params.count() + " 次问候");
                return JobResult.ok("greeted:" + params.target() + "x" + params.count());
            }
        };

        ExecutionEventSink eventSink = event -> {
            events.add(event);
            if (event.type() == ExecutionEventType.EXECUTION_SUCCEEDED) {
                finished.countDown();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-1")
                .maxConcurrency(2)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(100))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, eventSink, handler)) {
            engine.start();
            JobClient client = engine.client();

            boolean expectedVirtual = Boolean.getBoolean("ateng.job.virtual-threads")
                    && Runtime.version().feature() >= 21;
            assertThat(engine.isVirtualThreadsActive()).isEqualTo(expectedVirtual);

            String executionId = client.enqueue(EnqueueRequest.immediate(
                    "greeting-job", new GreetingParams("ateng-job", 3)));

            assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue();
            // 给热表删除与冷表终态提交完成的微小同步窗口后做确定性轮询
            JobExecution execution = awaitTerminal(client, executionId);

            assertThat(capturedExecutionId.get()).isEqualTo(executionId);
            assertThat(capturedParams.get()).isEqualTo(new GreetingParams("ateng-job", 3));
            assertThat(execution.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(execution.resultSummary()).isEqualTo("greeted:ateng-jobx3");
            assertThat(execution.attempt()).isEqualTo(1);
            assertThat(execution.paramsSnapshot()).contains("\"target\":\"ateng-job\"").contains("\"count\":3");
            assertThat(execution.startedAt()).isEqualTo(Instant.parse("2026-12-27T03:00:00Z").toEpochMilli());
            assertThat(execution.finishedAt()).isEqualTo(Instant.parse("2026-12-27T03:00:02Z").toEpochMilli());
            assertThat(client.isExecutionActive(executionId)).isFalse();

            List<ExecutionLogEntry> logs = client.queryLogs(executionId, 1, 0, 100);
            assertThat(logs).hasSize(2);
            assertThat(logs.get(0).level()).isEqualTo(LogLevel.INFO);
            assertThat(logs.get(0).message()).isEqualTo("开始问候 ateng-job");
            assertThat(logs.get(1).message()).isEqualTo("已完成 3 次问候");

            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_SUCCEEDED);
        }
    }

    @Test
    void recordsFailedTerminalStateAndReleasesSlotWhenHandlerThrows() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T03:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        SimpleJobHandler failing = new SimpleJobHandler() {
            @Override
            public String name() {
                return "failing-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                throw new IllegalStateException("模拟下游账务校验失败");
            }
        };
        SimpleJobHandler followUp = new SimpleJobHandler() {
            @Override
            public String name() {
                return "followup-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("recovered");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-fail-test")
                .maxConcurrency(1)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(100))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, events::add, failing, followUp)) {
            engine.start();
            JobClient client = engine.client();

            String failedId = client.enqueue(EnqueueRequest.immediate("failing-job", null));
            JobExecution failed = awaitTerminal(client, failedId);

            assertThat(failed.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(failed.errorCode()).isEqualTo("HANDLER_EXCEPTION");
            assertThat(failed.errorMessage()).contains("模拟下游账务校验失败");
            assertThat(failed.errorStack()).contains("IllegalStateException");
            assertThat(client.isExecutionActive(failedId)).isFalse();

            // 确认唯一槽位已释放，后续任务可正常认领执行
            String followUpId = client.enqueue(EnqueueRequest.immediate("followup-job", null));
            JobExecution ok = awaitTerminal(client, followUpId);
            assertThat(ok.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(ok.resultSummary()).isEqualTo("recovered");

            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_FAILED, ExecutionEventType.EXECUTION_SUCCEEDED);
        }
    }

    @Test
    void preservesDatabaseDefinitionConfigurationOnRestartDbWins() throws SQLException {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T03:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);

        SimpleJobHandler firstBootHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "db-wins-job";
            }

            @Override
            public String displayName() {
                return "初次代码名称";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder().nodeId("node-a").build();
        try (JobEngine engine = buildEngine(ds, clock, config, ExecutionEventSink.noop(), firstBootHandler)) {
            engine.start();
        }

        // 模拟运维在控制台修改展示名并停用任务
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE ateng_job_definition SET display_name = ?, enabled = 0 WHERE definition_key = ?")) {
            ps.setString(1, "运维在线修改名称");
            ps.setString(2, "db-wins-job");
            ps.executeUpdate();
        }

        SimpleJobHandler secondBootHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "db-wins-job";
            }

            @Override
            public String displayName() {
                return "发版后代码新名称";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };

        try (JobEngine engine = buildEngine(ds, clock, config, ExecutionEventSink.noop(), secondBootHandler)) {
            engine.start();
        }

        JdbcJobDefinitionStore store = new JdbcJobDefinitionStore(
                new DataSourceConnectionProvider(ds), DialectDetector.detect(new DataSourceConnectionProvider(ds)));
        JobDefinition persisted = store.findByKey(TenantScope.DEFAULT_ID, "db-wins-job").orElseThrow();
        assertThat(persisted.displayName()).isEqualTo("运维在线修改名称");
        assertThat(persisted.enabled()).isFalse();
    }

    @Test
    void enforcesMaxConcurrencySemaphoreBackpressure() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T03:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);

        int totalTasks = 6;
        int maxConcurrency = 2;
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch twoEntered = new CountDownLatch(maxConcurrency);
        CountDownLatch releaseGate = new CountDownLatch(1);

        SimpleJobHandler slowHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "semaphore-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public JobResult execute(JobContext context) throws Exception {
                int current = inFlight.incrementAndGet();
                peak.accumulateAndGet(current, Math::max);
                twoEntered.countDown();
                try {
                    releaseGate.await(10, TimeUnit.SECONDS);
                    return JobResult.ok("done");
                } finally {
                    inFlight.decrementAndGet();
                }
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-concurrency")
                .maxConcurrency(maxConcurrency)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(100))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, ExecutionEventSink.noop(), slowHandler)) {
            engine.start();
            JobClient client = engine.client();

            List<String> ids = new ArrayList<>();
            for (int i = 0; i < totalTasks; i++) {
                ids.add(client.enqueue(EnqueueRequest.immediate("semaphore-job", null)));
            }

            assertThat(twoEntered.await(10, TimeUnit.SECONDS)).isTrue();
            // 释放闸门前观察短暂窗口确保不会超过 Semaphore 上限
            Thread.sleep(150);
            assertThat(peak.get()).isLessThanOrEqualTo(maxConcurrency);

            releaseGate.countDown();

            for (String id : ids) {
                JobExecution exec = awaitTerminal(client, id);
                assertThat(exec.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(client.isExecutionActive(id)).isFalse();
            }
            assertThat(peak.get()).isEqualTo(maxConcurrency);
        }
    }

    private JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElseThrow();
            if (exec.status().isTerminal()) {
                return exec;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待执行进入终态超时: executionId=" + executionId);
    }
}
