package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1 周期调度集成测试：覆盖 {@code CRON}、{@code FIXED_RATE}、{@code FIXED_DELAY}、{@code MANUAL}、
 * {@link MisfirePolicy}、正交节点角色分离与 Active-Active 多调度节点无重复派发。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class PeriodicSchedulingIntegrationTest {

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

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    private JdbcDataSource createMigratedH2(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), clock).migrate();
        return ds;
    }

    private JobEngine buildEngine(JdbcDataSource ds,
                                  Clock clock,
                                  JobEngineConfig config,
                                  ScheduleWakeupNotifier wakeupNotifier,
                                  JobHandler<?>... handlers) {
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect))
                .executionStore(new JdbcJobExecutionStore(provider))
                .executionTransport(transport)
                .wakeupNotifier(wakeupNotifier)
                .logStore(logStore)
                .eventSink(ExecutionEventSink.noop())
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    @Test
    void schedulesCronFixedRateAndSkipsManualAutomatically() throws Exception {
        Instant base = Instant.parse("2026-12-27T01:00:00Z"); // 上海时间 09:00:00
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);

        SimpleJobHandler cronHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cron-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.CRON;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.cron("0 10 * * * *", ZoneId.of("Asia/Shanghai")));
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("cron-ok");
            }
        };

        SimpleJobHandler rateHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "rate-job";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.FIXED_RATE;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.fixedRate(30_000L));
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("rate-ok");
            }
        };

        SimpleJobHandler manualHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "manual-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("manual-ok");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-periodic")
                .schedulerScanInterval(Duration.ofMillis(20))
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(80))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(),
                cronHandler, rateHandler, manualHandler)) {
            engine.start();
            JobClient client = engine.client();

            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "cron-job").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-12-27T01:10:00Z").toEpochMilli());
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "rate-job").orElseThrow().nextFireAt())
                    .isEqualTo(base.toEpochMilli() + 30_000L);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "manual-job").orElseThrow().nextFireAt())
                    .isNull();

            // 推进 30s：仅 FIXED_RATE 触发第 1 次
            clock.set(base.plusSeconds(30));
            awaitCountAndTerminal(client, "rate-job", 1);
            assertThat(client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "cron-job", 10)).isEmpty();
            assertThat(client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "manual-job", 10)).isEmpty();

            // 推进至 01:10:00：CRON 触发第 1 次并推进至 02:10:00；MANUAL 始终 0 次
            clock.set(Instant.parse("2026-12-27T01:10:00Z"));
            awaitCountAndTerminal(client, "cron-job", 1);
            JobExecution cronExec = client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "cron-job", 10).get(0);
            assertThat(cronExec.triggerSource()).isEqualTo(TriggerSource.SCHEDULED);
            assertThat(cronExec.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(client.isExecutionActive(cronExec.id())).isFalse();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "cron-job").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-12-27T02:10:00Z").toEpochMilli());
            assertThat(client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "manual-job", 10)).isEmpty();
        }
    }

    @Test
    void fixedDelayClearsNextFireAtWhileRunningAndRecomputesFromFinishedAt() throws Exception {
        Instant base = Instant.parse("2026-12-27T01:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);

        AtomicInteger runCount = new AtomicInteger();
        CountDownLatch enteredFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);

        SimpleJobHandler fixedDelayHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "delay-job";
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
            public JobResult execute(JobContext context) throws Exception {
                int current = runCount.incrementAndGet();
                if (current == 1) {
                    enteredFirst.countDown();
                    releaseFirst.await(10, TimeUnit.SECONDS);
                    // 模拟首轮执行耗时 40 秒后在 01:01:10 结束
                    clock.set(base.plusSeconds(70));
                    return JobResult.ok("first-done");
                }
                return JobResult.failed("SIMULATED", "模拟失败验证仍按 finishedAt 回填");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("node-delay")
                .schedulerScanInterval(Duration.ofMillis(20))
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(80))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, config, new InMemoryScheduleWakeupNotifier(), fixedDelayHandler)) {
            engine.start();
            JobClient client = engine.client();

            // 推进至首轮触发点 01:00:30
            clock.set(base.plusSeconds(30));
            assertThat(enteredFirst.await(10, TimeUnit.SECONDS)).isTrue();

            // 运行中时 next_fire_at 必须为 null，推进时钟超过 delayMs 也不得派发第二轮
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "delay-job").orElseThrow().nextFireAt()).isNull();
            clock.advance(Duration.ofSeconds(120));
            engine.scanDueDefinitionsOnce();
            assertThat(client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "delay-job", 10)).hasSize(1);

            // 放行首轮：将在 01:01:10 终态完成 -> 应回填 next_fire_at = 01:01:40
            releaseFirst.countDown();
            awaitCountAndTerminal(client, "delay-job", 1);
            long expectedSecond = base.plusSeconds(70 + 30).toEpochMilli();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "delay-job").orElseThrow().nextFireAt())
                    .isEqualTo(expectedSecond);

            // 仅推进到 01:01:39：不得触发第 2 轮
            clock.set(Instant.ofEpochMilli(expectedSecond - 1_000L));
            engine.scanDueDefinitionsOnce();
            assertThat(client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "delay-job", 10)).hasSize(1);

            // 推进到 01:01:40：触发第 2 轮（即使返回 FAILED 也应继续按 finishedAt + 30s 回填）
            clock.set(Instant.ofEpochMilli(expectedSecond));
            awaitCountAndTerminal(client, "delay-job", 2);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "delay-job").orElseThrow().nextFireAt())
                    .isEqualTo(expectedSecond + 30_000L);
        }
    }

    @Test
    void enforcesMisfireIgnoreAndFireOnceAndWithinThreshold() throws Exception {
        Instant base = Instant.parse("2026-12-27T01:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);

        SimpleJobHandler ignoreHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "misfire-ignore";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.CRON;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.cron("0 * * * * *", ZoneId.of("UTC")));
            }

            @Override
            public MisfirePolicy misfirePolicy() {
                return MisfirePolicy.IGNORE;
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };

        SimpleJobHandler fireOnceHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "misfire-fire-once";
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.CRON;
            }

            @Override
            public String triggerConfig() {
                return jsonCodec.toJson(TriggerConfig.cron("0 * * * * *", ZoneId.of("UTC")));
            }

            @Override
            public MisfirePolicy misfirePolicy() {
                return MisfirePolicy.FIRE_ONCE;
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };

        JobEngineConfig bootConfig = JobEngineConfig.builder()
                .nodeId("node-boot")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .build();
        try (JobEngine boot = buildEngine(ds, clock, bootConfig, new InMemoryScheduleWakeupNotifier(),
                ignoreHandler, fireOnceHandler)) {
            boot.start();
        }

        // 1. 停机延迟 30s（未超过 60s 阈值）：即使 IGNORE 也应正常触发 01:01:00
        clock.set(Instant.parse("2026-12-27T01:01:30Z"));
        JobEngineConfig runnerConfig = JobEngineConfig.builder()
                .nodeId("node-runner")
                .schedulerEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(80))
                .build();
        try (JobEngine engine = buildEngine(ds, clock, runnerConfig, new InMemoryScheduleWakeupNotifier(),
                ignoreHandler, fireOnceHandler)) {
            engine.start();
            engine.scanDueDefinitionsOnce();
            awaitCountAndTerminal(engine.client(), "misfire-ignore", 1);
            awaitCountAndTerminal(engine.client(), "misfire-fire-once", 1);
        }

        // 2. 停机延迟 270s（01:02:00 到期，于 01:06:30 恢复）：超过 60s 阈值
        Instant recoveryTime = Instant.parse("2026-12-27T01:06:30Z");
        clock.set(recoveryTime);
        try (JobEngine engine = buildEngine(ds, clock, runnerConfig, new InMemoryScheduleWakeupNotifier(),
                ignoreHandler, fireOnceHandler)) {
            engine.start();
            engine.scanDueDefinitionsOnce();
            awaitCountAndTerminal(engine.client(), "misfire-fire-once", 2);

            JobClient client = engine.client();
            long expectedNext = Instant.parse("2026-12-27T01:07:00Z").toEpochMilli();
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "misfire-ignore").orElseThrow().nextFireAt())
                    .isEqualTo(expectedNext);
            assertThat(client.findDefinition(TenantScope.DEFAULT_ID, "misfire-fire-once").orElseThrow().nextFireAt())
                    .isEqualTo(expectedNext);
            assertThat(client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "misfire-ignore", 10)).hasSize(1);

            List<JobExecution> fireOnceExecs = client.findExecutionsByDefinition(
                    TenantScope.DEFAULT_ID, "misfire-fire-once", 10);
            assertThat(fireOnceExecs).hasSize(2);
            assertThat(fireOnceExecs.get(1).scheduledAt()).isEqualTo(recoveryTime.toEpochMilli());
        }
    }

    @Test
    void activeActiveSchedulersNeverDoubleDispatchAndRespectOrthogonalRoles() throws Exception {
        Instant base = Instant.parse("2026-12-27T01:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);
        ScheduleWakeupNotifier sharedWakeup = new InMemoryScheduleWakeupNotifier();

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cluster-rate-job";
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
            public JobResult execute(JobContext context) {
                return JobResult.ok("cluster-ok");
            }
        };

        // 3 个纯调度节点 + 1 个纯执行节点，验证三正交角色开关解耦
        List<JobEngine> schedulers = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            JobEngineConfig cfg = JobEngineConfig.builder()
                    .nodeId("scheduler-" + i)
                    .schedulerEnabled(true)
                    .workerEnabled(false)
                    .schedulerScanInterval(Duration.ofMillis(20))
                    .build();
            JobEngine engine = buildEngine(ds, clock, cfg, sharedWakeup, handler);
            engine.start();
            schedulers.add(engine);
        }
        JobEngine workerOnly = buildEngine(
                ds,
                clock,
                JobEngineConfig.builder()
                        .nodeId("worker-only")
                        .schedulerEnabled(false)
                        .workerEnabled(true)
                        .pollMinBackoff(Duration.ofMillis(20))
                        .pollMaxBackoff(Duration.ofMillis(80))
                        .build(),
                sharedWakeup,
                handler
        );
        workerOnly.start();

        try {
            // 连续推进 3 个到期点，同时用 8 线程栅栏并发触发 scanDueDefinitionsOnce()
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                for (int round = 1; round <= 3; round++) {
                    clock.set(base.plusSeconds(10L * round));
                    CountDownLatch ready = new CountDownLatch(8);
                    CountDownLatch start = new CountDownLatch(1);
                    List<Future<?>> futures = new ArrayList<>();
                    for (int t = 0; t < 8; t++) {
                        JobEngine target = schedulers.get(t % schedulers.size());
                        futures.add(pool.submit(() -> {
                            ready.countDown();
                            try {
                                start.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new RuntimeException(e);
                            }
                            target.scanDueDefinitionsOnce();
                        }));
                    }
                    ready.await();
                    start.countDown();
                    for (Future<?> f : futures) {
                        f.get(10, TimeUnit.SECONDS);
                    }
                    awaitCountAndTerminal(workerOnly.client(), "cluster-rate-job", round);
                }
            } finally {
                pool.shutdownNow();
            }

            List<JobExecution> executions = workerOnly.client()
                    .findExecutionsByDefinition(TenantScope.DEFAULT_ID, "cluster-rate-job", 20);
            assertThat(executions).hasSize(3);
            assertThat(executions).allMatch(e -> e.status() == JobExecutionStatus.SUCCEEDED);
            assertThat(executions).allMatch(e -> "worker-only".equals(e.leaseOwner()));
            assertThat(executions).allMatch(e -> !workerOnly.client().isExecutionActive(e.id()));
        } finally {
            workerOnly.close();
            for (JobEngine s : schedulers) {
                s.close();
            }
        }
    }

    private void awaitCountAndTerminal(JobClient client, String definitionKey, int expectedCount)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            List<JobExecution> list = client.findExecutionsByDefinition(
                    TenantScope.DEFAULT_ID, definitionKey, Math.max(10, expectedCount + 5));
            if (list.size() >= expectedCount && list.stream().allMatch(e -> e.status().isTerminal())) {
                return;
            }
            Thread.sleep(20);
        }
        List<JobExecution> actual = client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, definitionKey, 20);
        throw new AssertionError("等待执行完成超时: key=" + definitionKey + ", expected=" + expectedCount
                + ", actualSize=" + actual.size() + ", statuses=" + actual.stream().map(JobExecution::status).toList());
    }
}
