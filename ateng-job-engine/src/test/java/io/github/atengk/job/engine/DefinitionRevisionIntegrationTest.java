package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionRevisionDiff;
import io.github.atengk.job.core.model.DefinitionRevisionDiffItem;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RetentionCleanupResult;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcDefinitionRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcExclusionCalendarStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 {@code DefinitionRevision} 全链路集成测试：
 * 覆盖代码首次建档、动态 CRUD/启停审计留痕与字段级 Diff、高频运行态零版本污染、
 * 叠加 {@code ExclusionCalendar} 的追加式一键回滚、乐观锁并发冲突拒写以及低冲击 Retention 修剪。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class DefinitionRevisionIntegrationTest {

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
        ds.setURL("jdbc:h2:mem:ateng_job_rev_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), clock).migrate();
        return ds;
    }

    private JobEngine buildEngine(JdbcDataSource ds,
                                  Clock clock,
                                  JobEngineConfig config,
                                  JobHandler<?>... handlers) {
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .calendarStore(new JdbcExclusionCalendarStore(provider, dialect))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(provider, dialect))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    @Test
    void auditsCodeDiscoveryAndAllManagedMutationsWhileIgnoringHighFrequencyRuntimeUpdates() throws Exception {
        Instant base = Instant.parse("2026-12-29T08:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);

        SimpleJobHandler scheduledHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "auto-code-job";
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
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("done");
            }
        };

        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId("rev-node-1")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .retentionEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        // 1. 首次启动代码自动发现生成 rev 1（CREATE）；重启同库 DB-Wins 跳过绝不生成 rev 2
        try (JobEngine engine = buildEngine(ds, clock, cfg, scheduledHandler)) {
            engine.start();
            List<DefinitionRevision> revs = engine.client().listDefinitionRevisions("auto-code-job");
            assertThat(revs).hasSize(1);
            assertThat(revs.get(0).revisionNo()).isEqualTo(1L);
            assertThat(revs.get(0).action()).isEqualTo(DefinitionRevisionAction.CREATE);
            assertThat(revs.get(0).operator()).isEqualTo("system:code");
        }
        try (JobEngine restarted = buildEngine(ds, clock, cfg, scheduledHandler)) {
            restarted.start();
            JobClient client = restarted.client();
            assertThat(client.listDefinitionRevisions("auto-code-job")).hasSize(1);

            // 2. 高频周期调度扫描与多次实际执行推进（刷新 next_fire_at / last_fire_at / running_count）绝不产生多余版本
            for (int i = 1; i <= 3; i++) {
                clock.set(base.plusSeconds(10L * i));
                assertThat(restarted.scanDueDefinitionsOnce()).isEqualTo(1);
            }
            List<JobExecution> execs = client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, "auto-code-job", 10);
            assertThat(execs).isNotEmpty();
            awaitTerminal(client, execs.get(0).id());
            assertThat(client.listDefinitionRevisions("auto-code-job")).hasSize(1);

            // 3. 编程式新建 -> 更新 -> 停用 -> 启用 -> saveOrUpdate 全写路径单调留痕与精准 Diff
            JobDefinition created = client.createDefinition(CreateJobDefinitionRequest.builder("billing-job", "auto-code-job")
                    .displayName("账单汇总")
                    .description("初版账单任务")
                    .cron("0 0 9 * * *", "UTC")
                    .maxRetries(1)
                    .executionMode(ExecutionMode.CLUSTER)
                    .updatedBy("alice")
                    .reason("上线账单汇总")
                    .build());

            clock.advance(Duration.ofSeconds(10));
            JobDefinition updated = client.updateDefinition(UpdateJobDefinitionRequest.builder("billing-job", created.version())
                    .description("")
                    .cron("0 30 9 * * *", "UTC")
                    .maxRetries(4)
                    .calendarKey("cn-holidays")
                    .executionMode(ExecutionMode.BROADCAST)
                    .updatedBy("bob")
                    .reason("切换广播并绑定节假日日历")
                    .build());

            clock.advance(Duration.ofSeconds(10));
            client.disableDefinition(TenantScope.DEFAULT_ID, "billing-job", "ops-1", "发布维护暂停");
            // 同态重复停用必须幂等短路：不递增 version 且不产生空 Diff 冗余修订
            JobDefinition idempotentDisabled = client.disableDefinition(
                    TenantScope.DEFAULT_ID, "billing-job", "ops-1", "重复停用不应入表");
            assertThat(idempotentDisabled.version()).isEqualTo(2L);

            clock.advance(Duration.ofSeconds(10));
            JobDefinition reEnabled = client.enableDefinition(TenantScope.DEFAULT_ID, "billing-job", "ops-2", "维护完毕恢复");

            // 匿名更新（updatedBy = null）绝不将修订 operator 误归因给前任操作人
            clock.advance(Duration.ofSeconds(10));
            client.updateDefinition(UpdateJobDefinitionRequest.builder("billing-job", reEnabled.version())
                    .maxRetries(5)
                    .reason("匿名脚本微调")
                    .build());

            List<DefinitionRevision> history = client.listDefinitionRevisions("billing-job");
            assertThat(history).hasSize(5);
            assertThat(history).extracting(DefinitionRevision::revisionNo).containsExactly(1L, 2L, 3L, 4L, 5L);
            assertThat(history).extracting(DefinitionRevision::action).containsExactly(
                    DefinitionRevisionAction.CREATE,
                    DefinitionRevisionAction.UPDATE,
                    DefinitionRevisionAction.DISABLE,
                    DefinitionRevisionAction.ENABLE,
                    DefinitionRevisionAction.UPDATE
            );
            assertThat(history.get(4).operator()).isNull();
            assertThat(history.get(4).reason()).isEqualTo("匿名脚本微调");
            assertThat(history.get(0).reason()).isEqualTo("上线账单汇总");
            assertThat(history.get(1).operator()).isEqualTo("bob");
            assertThat(history.get(1).reason()).isEqualTo("切换广播并绑定节假日日历");

            DefinitionRevisionDiff updateDiff = history.get(1).parseDiff(jsonCodec);
            assertThat(updateDiff.changes()).containsExactly(
                    new DefinitionRevisionDiffItem("description", "初版账单任务", null),
                    new DefinitionRevisionDiffItem(
                            "triggerConfig",
                            "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"UTC\",\"intervalMs\":null,\"delayMs\":null}",
                            "{\"cron\":\"0 30 9 * * *\",\"zoneId\":\"UTC\",\"intervalMs\":null,\"delayMs\":null}"),
                    new DefinitionRevisionDiffItem("maxRetries", "1", "4"),
                    new DefinitionRevisionDiffItem("calendarKey", null, "cn-holidays"),
                    new DefinitionRevisionDiffItem("executionMode", "CLUSTER", "BROADCAST")
            );
            assertThat(history.get(2).parseDiff(jsonCodec).changes())
                    .containsExactly(new DefinitionRevisionDiffItem("enabled", "true", "false"));
            assertThat(history.get(3).parseDiff(jsonCodec).changes())
                    .containsExactly(new DefinitionRevisionDiffItem("enabled", "false", "true"));

            // 分页倒序查询与单版本精确查询
            PageResult<DefinitionRevision> page = client.queryDefinitionRevisions("billing-job", 1, 2);
            assertThat(page.total()).isEqualTo(5L);
            assertThat(page.items()).extracting(DefinitionRevision::revisionNo).containsExactly(5L, 4L);
            assertThat(client.findDefinitionRevision("billing-job", 2L)).isPresent()
                    .get().extracting(DefinitionRevision::id).isEqualTo(history.get(1).id());
            assertThat(updated.version()).isEqualTo(1L);
        }
    }

    @Test
    void rollbackRestoresManagedConfigRecomputesNextFireAtWithCalendarAppendsRevisionAndRejectsVersionConflict() {
        Instant base = Instant.parse("2026-09-30T10:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);

        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId("rollback-node")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .retentionEnabled(false)
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, cfg)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 先创建排除 2026-10-01 的日历
            client.createCalendar(CreateExclusionCalendarRequest.builder("national-day")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(List.of("2026-10-01"), List.of(), List.of(), List.of()))
                    .updatedBy("admin")
                    .build());

            // 2. rev 1: 绑定日历 + CRON 每天 09:00 UTC + CLUSTER + maxRetries=2 + enabled=true
            JobDefinition v1 = client.createDefinition(CreateJobDefinitionRequest.builder("settle-job", "settle-handler")
                    .displayName("清算任务 V1")
                    .description("稳态配置")
                    .cron("0 0 9 * * *", "UTC")
                    .defaultParams("{\"mode\":\"safe\"}")
                    .maxRetries(2)
                    .calendarKey("national-day")
                    .executionMode(ExecutionMode.CLUSTER)
                    .enabled(true)
                    .updatedBy("alice")
                    .build());
            // base = 2026-09-30T10:00Z -> 跳过排除日 2026-10-01 -> 2026-10-02T09:00Z
            long expectedOct2NineUtc = Instant.parse("2026-10-02T09:00:00Z").toEpochMilli();
            assertThat(v1.nextFireAt()).isEqualTo(expectedOct2NineUtc);

            // 3. rev 2: 误改为 BROADCAST、解绑日历、改 CRON 并停用
            clock.advance(Duration.ofMinutes(5));
            JobDefinition v2 = client.updateDefinition(UpdateJobDefinitionRequest.builder("settle-job", v1.version())
                    .displayName("清算任务误配 V2")
                    .cron("0 0 12 * * *", "UTC")
                    .defaultParams("{\"mode\":\"broken\"}")
                    .maxRetries(9)
                    .calendarKey("")
                    .executionMode(ExecutionMode.BROADCAST)
                    .enabled(false)
                    .updatedBy("junior")
                    .reason("误配参数")
                    .build());
            assertThat(v2.enabled()).isFalse();
            assertThat(v2.nextFireAt()).isNull();
            assertThat(v2.calendarKey()).isNull();
            assertThat(v2.executionMode()).isEqualTo(ExecutionMode.BROADCAST);

            // 4. 并发乐观锁冲突：传入过旧 expectedVersion 必须明确失败拒绝覆盖且不产生新修订
            assertThatThrownBy(() -> client.rollbackDefinition(RollbackJobDefinitionRequest.builder("settle-job", 1L)
                    .expectedVersion(0L)
                    .reason("过旧版本回滚")
                    .updatedBy("sre")
                    .build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_VERSION_CONFLICT);
            assertThat(client.listDefinitionRevisions("settle-job")).hasSize(2);

            // 5. 不存在的版本号回滚 -> 404 资源不存在
            assertThatThrownBy(() -> client.rollbackDefinition(RollbackJobDefinitionRequest.builder("settle-job", 99L)
                    .expectedVersion(v2.version())
                    .updatedBy("sre")
                    .build()))
                    .isInstanceOf(JobResourceNotFoundException.class);

            // 6. 正确版本一键回滚至 rev 1：完整还原受管配置、叠加日历重算 next_fire_at、追加 rev 3 (ROLLBACK) 且原 1/2 完好无损
            clock.advance(Duration.ofMinutes(5));
            RollbackDefinitionResult rolled = client.rollbackDefinition(
                    RollbackJobDefinitionRequest.builder("settle-job", 1L)
                            .expectedVersion(v2.version())
                            .reason("紧急恢复至稳态版本 1")
                            .updatedBy("sre-lead")
                            .build());

            JobDefinition restored = rolled.definition();
            assertThat(restored.displayName()).isEqualTo("清算任务 V1");
            assertThat(restored.description()).isEqualTo("稳态配置");
            assertThat(restored.triggerConfig())
                    .isEqualTo("{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"UTC\",\"intervalMs\":null,\"delayMs\":null}");
            assertThat(restored.defaultParams()).isEqualTo("{\"mode\":\"safe\"}");
            assertThat(restored.maxRetries()).isEqualTo(2);
            assertThat(restored.calendarKey()).isEqualTo("national-day");
            assertThat(restored.executionMode()).isEqualTo(ExecutionMode.CLUSTER);
            assertThat(restored.enabled()).isTrue();
            assertThat(restored.nextFireAt()).isEqualTo(expectedOct2NineUtc);
            assertThat(restored.version()).isEqualTo(v2.version() + 1L);
            assertThat(restored.updatedBy()).isEqualTo("sre-lead");

            DefinitionRevision rollbackRev = rolled.revision();
            assertThat(rollbackRev.revisionNo()).isEqualTo(3L);
            assertThat(rollbackRev.action()).isEqualTo(DefinitionRevisionAction.ROLLBACK);
            assertThat(rollbackRev.rollbackFromRevision()).isEqualTo(1L);
            assertThat(rollbackRev.reason()).isEqualTo("紧急恢复至稳态版本 1");
            assertThat(rollbackRev.operator()).isEqualTo("sre-lead");
            assertThat(rollbackRev.parseDiff(jsonCodec).changes())
                    .extracting(DefinitionRevisionDiffItem::field)
                    .contains("displayName", "triggerConfig", "defaultParams", "maxRetries", "enabled", "calendarKey", "executionMode");

            List<DefinitionRevision> allRevs = client.listDefinitionRevisions("settle-job");
            assertThat(allRevs).hasSize(3);
            assertThat(allRevs).extracting(DefinitionRevision::revisionNo).containsExactly(1L, 2L, 3L);
            assertThat(allRevs).extracting(DefinitionRevision::action).containsExactly(
                    DefinitionRevisionAction.CREATE,
                    DefinitionRevisionAction.UPDATE,
                    DefinitionRevisionAction.ROLLBACK
            );
        }
    }

    @Test
    void retentionTrimsExcessDefinitionRevisionsInSmallBatchesKeepingNewestN() {
        Instant base = Instant.parse("2026-12-29T12:00:00Z");
        MutableClock clock = new MutableClock(base);
        JdbcDataSource ds = createMigratedH2(clock);

        // 核对默认保留上限为 100
        assertThat(JobEngineConfig.builder().build().definitionRevisionRetentionCount()).isEqualTo(100);

        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId("ret-rev-node")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .retentionEnabled(true)
                .definitionRevisionRetentionCount(3)
                .retentionBatchSize(2)
                .retentionBatchPause(Duration.ZERO)
                .heartbeatInterval(Duration.ofHours(1))
                .build();

        try (JobEngine engine = buildEngine(ds, clock, cfg)) {
            engine.start();
            JobClient client = engine.client();

            JobDefinition current = client.createDefinition(CreateJobDefinitionRequest.builder("trim-job", "h1")
                    .maxRetries(0)
                    .updatedBy("ops")
                    .build());
            // 再更新 7 次，合计 8 条修订（revision_no = 1..8）
            for (int i = 1; i <= 7; i++) {
                clock.advance(Duration.ofSeconds(1));
                current = client.updateDefinition(UpdateJobDefinitionRequest.builder("trim-job", current.version())
                        .maxRetries(i)
                        .updatedBy("ops")
                        .build());
            }
            assertThat(client.listDefinitionRevisions("trim-job")).hasSize(8);

            RetentionCleanupResult cleanup = engine.runRetentionCleanupOnce();
            assertThat(cleanup.deletedDefinitionRevisions()).isEqualTo(5);
            assertThat(cleanup.batchesExecuted()).isGreaterThanOrEqualTo(3);

            List<DefinitionRevision> remaining = client.listDefinitionRevisions("trim-job");
            assertThat(remaining).extracting(DefinitionRevision::revisionNo).containsExactly(6L, 7L, 8L);
        }
    }

    private static void awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElseThrow();
            if (exec.status().isTerminal()) {
                assertThat(exec.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待执行进入终态超时: " + executionId);
    }
}
