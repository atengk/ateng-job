package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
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
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 纯 Java {@link JobClient} 动态任务管控全生命周期契约测试：
 * 覆盖动态创建（{@link DefinitionSource#API}）、乐观锁更新、幂等保存、启停、无活跃保护删除、
 * 手动触发、不可变重跑、6 位 Cron 预演、统一缺省策略以及物理列宽前置校验。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class DynamicJobClientLifecycleTest {

    record DemoPayload(String tag) {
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

    @Test
    void managesDefinitionsLifecycleTriggersRerunAndCronPreviewThroughJobClient() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-28T00:00:00Z"));
        try (JobEngine engine = createH2Engine(clock, true)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 动态创建：缺省 OverlappingPolicy=SKIP、retryBackoffMs=5000、source=API、自动计算 nextFireAt
            JobDefinition created = client.createDefinition(
                    CreateJobDefinitionRequest.builder("dyn-report", "demo-handler")
                            .displayName("动态报表任务")
                            .description("通过 JobClient 编程建档")
                            .cron("0 */10 * * * *", ZoneId.of("Asia/Shanghai"))
                            .defaultParams("{\"tag\":\"v1\"}")
                            .updatedBy("biz-service")
                            .build()
            );
            assertThat(created.tenantId()).isEqualTo(TenantScope.DEFAULT_ID);
            assertThat(created.source()).isEqualTo(DefinitionSource.API);
            assertThat(created.overlappingPolicy()).isEqualTo(OverlappingPolicy.SKIP);
            assertThat(created.retryBackoffMs()).isEqualTo(5_000L);
            assertThat(created.enabled()).isTrue();
            assertThat(created.nextFireAt()).isEqualTo(Instant.parse("2026-12-28T00:10:00Z").toEpochMilli());
            assertThat(created.version()).isEqualTo(0L);
            assertThat(created.updatedBy()).isEqualTo("biz-service");

            // 同名重复创建显式冲突
            assertThatThrownBy(() -> client.createDefinition(
                    CreateJobDefinitionRequest.builder("dyn-report", "demo-handler").build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_DEFINITION_ALREADY_EXISTS);

            // 2. 乐观锁更新与版本冲突显式失败
            JobDefinition updated = client.updateDefinition(
                    UpdateJobDefinitionRequest.builder("dyn-report", 0L)
                            .displayName("动态报表任务-v2")
                            .cron("0 */15 * * * *", ZoneId.of("Asia/Shanghai"))
                            .updatedBy("biz-service-2")
                            .build()
            );
            assertThat(updated.version()).isEqualTo(1L);
            assertThat(updated.displayName()).isEqualTo("动态报表任务-v2");
            assertThat(updated.nextFireAt()).isEqualTo(Instant.parse("2026-12-28T00:15:00Z").toEpochMilli());
            assertThat(updated.updatedBy()).isEqualTo("biz-service-2");

            assertThatThrownBy(() -> client.updateDefinition(
                    UpdateJobDefinitionRequest.builder("dyn-report", 0L)
                            .displayName("stale")
                            .build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_VERSION_CONFLICT);

            // 3. 幂等 saveOrUpdateDefinition：不存在时新建，已存在时保留 id/source/createdAt 并覆盖配置
            JobDefinition upsertedNew = client.saveOrUpdateDefinition(
                    CreateJobDefinitionRequest.builder("upsert-job", "demo-handler")
                            .fixedRate(Duration.ofSeconds(30))
                            .displayName("幂等任务初版")
                            .build()
            );
            assertThat(upsertedNew.source()).isEqualTo(DefinitionSource.API);
            assertThat(upsertedNew.version()).isEqualTo(0L);

            JobDefinition upsertedSecond = client.saveOrUpdateDefinition(
                    CreateJobDefinitionRequest.builder("upsert-job", "demo-handler")
                            .fixedRate(Duration.ofSeconds(60))
                            .displayName("幂等任务新版")
                            .updatedBy("sync-bot")
                            .build()
            );
            assertThat(upsertedSecond.id()).isEqualTo(upsertedNew.id());
            assertThat(upsertedSecond.createdAt()).isEqualTo(upsertedNew.createdAt());
            assertThat(upsertedSecond.source()).isEqualTo(DefinitionSource.API);
            assertThat(upsertedSecond.version()).isEqualTo(1L);
            assertThat(upsertedSecond.displayName()).isEqualTo("幂等任务新版");
            assertThat(upsertedSecond.triggerConfig()).contains("60000");

            // 4. 启停切换（含缺省租户重载）
            JobDefinition disabled = client.disableDefinition("dyn-report");
            assertThat(disabled.enabled()).isFalse();
            assertThat(disabled.nextFireAt()).isNull();

            clock.advance(Duration.ofMinutes(1));
            JobDefinition reEnabled = client.enableDefinition("dyn-report");
            assertThat(reEnabled.enabled()).isTrue();
            assertThat(reEnabled.nextFireAt()).isEqualTo(Instant.parse("2026-12-28T00:15:00Z").toEpochMilli());

            // 5. 手动触发 + 真实引擎执行 + 人工重跑不可变语义
            JobExecution triggered = client.triggerDefinition(
                    TriggerJobRequest.builder("dyn-report")
                            .params(new DemoPayload("manual-run"))
                            .bizKey("bk-dyn-1")
                            .triggeredBy("api-caller")
                            .build()
            );
            assertThat(triggered.triggerSource()).isEqualTo(TriggerSource.MANUAL);
            assertThat(triggered.triggeredBy()).isEqualTo("api-caller");
            awaitTerminal(client, triggered.id());
            JobExecution completedOriginal = client.findExecution(triggered.id()).orElseThrow();
            assertThat(completedOriginal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(completedOriginal.resultSummary()).isEqualTo("handled:manual-run");

            JobExecution rerun = client.rerunExecution(
                    RerunJobRequest.builder(triggered.id())
                            .triggeredBy("ops-rerun")
                            .bizKey("bk-dyn-rerun")
                            .build()
            );
            assertThat(rerun.id()).isNotEqualTo(triggered.id());
            assertThat(rerun.triggerSource()).isEqualTo(TriggerSource.RERUN);
            assertThat(rerun.triggeredBy()).isEqualTo("ops-rerun");
            assertThat(rerun.paramsSnapshot()).isEqualTo(completedOriginal.paramsSnapshot());
            awaitTerminal(client, rerun.id());

            // 原执行快照完全不可变
            JobExecution originalAfterRerun = client.findExecution(triggered.id()).orElseThrow();
            assertThat(originalAfterRerun).isEqualTo(completedOriginal);

            // 6. 活跃执行保护删除与重跑 bizKey 冲突
            JobExecution delayed = client.triggerDefinition(
                    TriggerJobRequest.builder("dyn-report")
                            .delay(Duration.ofMinutes(10))
                            .bizKey("bk-active-lock")
                            .build()
            );
            assertThatThrownBy(() -> client.rerunExecution(
                    RerunJobRequest.builder(triggered.id())
                            .bizKey("bk-active-lock")
                            .build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_BIZ_KEY_CONFLICT);

            assertThatThrownBy(() -> client.deleteDefinition("dyn-report"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_ACTIVE_EXECUTIONS_EXIST);

            client.cancelById(delayed.id());
            client.deleteDefinition("dyn-report");
            assertThat(client.findDefinition("dyn-report")).isEmpty();

            assertThatThrownBy(() -> client.deleteDefinition("dyn-report"))
                    .isInstanceOf(JobResourceNotFoundException.class);

            // 7. 6 位 Cron 预演（正常、非法表达式、非法时区）
            CronPreviewResult preview = client.previewCron(
                    "0 0 9 * * *",
                    ZoneId.of("Asia/Shanghai"),
                    3,
                    Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()
            );
            assertThat(preview.zoneId()).isEqualTo("Asia/Shanghai");
            assertThat(preview.nextTimes()).hasSize(3);
            assertThat(preview.nextTimes().get(0).isoTime()).startsWith("2026-12-28T09:00");

            assertThatThrownBy(() -> client.previewCron("not-a-cron", 3))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_CRON);

            assertThatThrownBy(() -> client.previewCron("0 0 9 * * *", "Invalid/Zone", 3, null))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_TIMEZONE);
        }
    }

    @Test
    void rejectsOversizedInputsBeforeDatabaseWrite() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-28T00:00:00Z"));
        try (JobEngine engine = createH2Engine(clock, false)) {
            engine.start();
            JobClient client = engine.client();

            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("k".repeat(129), "demo-handler").build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("ok-key", "h".repeat(129)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("ok-key", "demo-handler")
                    .tenantId("t".repeat(65)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("ok-key", "demo-handler")
                    .workerGroup("g".repeat(65)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("ok-key", "demo-handler")
                    .displayName("n".repeat(256)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("ok-key", "demo-handler")
                    .description("d".repeat(1025)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CreateJobDefinitionRequest.builder("ok-key", "demo-handler")
                    .calendarKey("c".repeat(129)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> EnqueueRequest.builder("ok-key").bizKey("b".repeat(256)).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.createDefinition(
                    CreateJobDefinitionRequest.builder("bad-json-def", "demo-handler")
                            .defaultParams("{invalid-json")
                            .build()))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_JSON);
        }

        // 纯 Java JobHandler 字段超长同样在 engine.start() 建档写库前被拦下
        try (JobEngine oversizedEngine = createH2Engine(clock, false)) {
            oversizedEngine.registerHandler(new JobHandler<Void>() {
                @Override
                public String name() {
                    return "h".repeat(129);
                }

                @Override
                public Class<Void> parameterType() {
                    return Void.class;
                }

                @Override
                public JobResult execute(JobContext context, Void params) {
                    return JobResult.ok();
                }
            });
            assertThatThrownBy(oversizedEngine::start)
                    .isInstanceOf(JobValidationException.class);
        }
    }

    @Test
    void rerunPreservesNullParamsSnapshotAndDetectsSameMillisecondBizKeyConflict() {
        // 使用固定不前进的时钟，验证同毫秒内并发 bizKey 冲突与空快照保留语义
        MutableClock frozenClock = new MutableClock(Instant.parse("2026-12-28T01:00:00Z"));
        try (JobEngine engine = createH2Engine(frozenClock, false)) {
            engine.start();
            JobClient client = engine.client();

            JobDefinition def = client.createDefinition(
                    CreateJobDefinitionRequest.builder("null-params-job", "demo-handler")
                            .manual()
                            .build()
            );
            JobExecution original = client.triggerDefinition(
                    TriggerJobRequest.builder("null-params-job")
                            .bizKey("bk-orig-null")
                            .build()
            );
            assertThat(original.paramsSnapshot()).isNull();
            client.cancelById(original.id());

            // 后续给定义追加 defaultParams，人工重跑无覆盖入参时仍须严格沿用原 null 快照而非误填 defaultParams
            client.updateDefinition(
                    UpdateJobDefinitionRequest.builder("null-params-job", def.version())
                            .defaultParams("{\"tag\":\"later-default\"}")
                            .build()
            );
            JobExecution rerun = client.rerunExecution(
                    RerunJobRequest.builder(original.id())
                            .bizKey("bk-rerun-null")
                            .build()
            );
            assertThat(rerun.id()).isNotEqualTo(original.id());
            assertThat(rerun.paramsSnapshot()).isNull();

            // 同毫秒内使用相同活跃 bizKey 再次重跑，必须显式报 BIZ_KEY_CONFLICT 而不静默复用
            assertThatThrownBy(() -> client.rerunExecution(
                    RerunJobRequest.builder(original.id())
                            .bizKey("bk-rerun-null")
                            .build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_BIZ_KEY_CONFLICT);
        }
    }

    private static JobEngine createH2Engine(Clock clock, boolean workerEnabled) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dyn_client_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        ConnectionProvider cp = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(cp);
        new JdbcSchemaMigrator(cp, dialect, clock).migrate();

        JobJsonCodec codec = new DefaultJobJsonCodec();
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(cp, dialect, codec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(cp, dialect, codec);
        JdbcJobLogStore logStore = JdbcJobLogStore.builder(cp).dialect(dialect).build();
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(cp, codec);
        DirectJdbcTransport transport = new DirectJdbcTransport(cp, dialect, logStore, codec);
        ScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();

        JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(JobEngineConfig.builder()
                        .nodeId("dyn-node-1")
                        .schedulerEnabled(false)
                        .workerEnabled(workerEnabled)
                        .consoleEnabled(false)
                        .pollMinBackoff(Duration.ofMillis(20))
                        .pollMaxBackoff(Duration.ofMillis(50))
                        .retentionEnabled(false)
                        .build())
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(nodeStore)
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .logStore(logStore)
                .jsonCodec(codec)
                .build();

        engine.registerHandler(new JobHandler<DemoPayload>() {
            @Override
            public String name() {
                return "demo-handler";
            }

            @Override
            public Class<DemoPayload> parameterType() {
                return DemoPayload.class;
            }

            @Override
            public JobResult execute(JobContext context, DemoPayload params) {
                return JobResult.ok("handled:" + (params == null ? "none" : params.tag()));
            }
        });
        return engine;
    }

    private static void awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElse(null);
            if (exec != null && !exec.status().isActive()) {
                return;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError("等待执行进入终态超时: " + executionId);
    }
}
