package io.github.atengk.job.engine;

import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcExclusionCalendarStore;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 {@code ExclusionCalendar} 真实数据库集成测试。
 *
 * <p>覆盖：{@code CRON}/{@code FIXED_RATE}/{@code FIXED_DELAY} 周期调度遇排除窗口自动跳过并推进、
 * 人工手动触发/重跑/业务 {@code ONE_SHOT} 入队不受排除日历阻拦、{@code TenantScope} 租户优先于 {@code global} 复用、
 * 删除在用日历返回 {@code CALENDAR_IN_USE} 以及日历变更联动重算受影响启用中定义 {@code next_fire_at}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class ExclusionCalendarIntegrationTest {

    @Test
    void periodicCronFixedRateAndFixedDelaySkipExclusionWindowsWhileManualRerunAndOneShotProceed() {
        // 基准时刻：2026-04-30T23:59:00Z（紧邻 2026-05-01 全天假期与 05-02 00:00~00:05 封窗）
        TestEnv env = TestEnv.create(Instant.parse("2026-04-30T23:59:00Z"));
        try (JobEngine engine = env.createSchedulerEngine()) {
            engine.client().createCalendar(CreateExclusionCalendarRequest.builder("may-holiday")
                    .displayName("五一假期与发布封窗")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(
                            List.of("2026-05-01"),
                            List.of(new ExclusionCalendarRules.DateTimeRange(
                                    "2026-05-02T00:00:00Z", "2026-05-02T00:05:00Z")),
                            List.of(),
                            List.of()
                    ))
                    .build());

            // 1. CRON 每天 09:00 UTC：2026-05-01 被排除 -> 初始 nextFireAt 应直接落到 2026-05-02T09:00:00Z
            JobDefinition cronDef = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("daily-report", "report-handler")
                            .cron("0 0 9 * * *", ZoneId.of("UTC"))
                            .calendarKey("may-holiday")
                            .build()
            );
            assertThat(cronDef.nextFireAt()).isEqualTo(Instant.parse("2026-05-02T09:00:00Z").toEpochMilli());

            // 2. FIXED_RATE 每 60s：23:59 + 60s = 05-01 00:00（被排除）-> 直接推进至 05-02 00:05:00Z
            JobDefinition rateDef = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("heartbeat-rate", "rate-handler")
                            .fixedRate(Duration.ofSeconds(60))
                            .calendarKey("may-holiday")
                            .build()
            );
            assertThat(rateDef.nextFireAt()).isEqualTo(Instant.parse("2026-05-02T00:05:00Z").toEpochMilli());

            // 3. FIXED_DELAY 每 30s：23:59:00 + 30s = 23:59:30（合法），运行并于 23:59:40 完成 -> +30s=05-01 00:00:10（排除）-> 回填 05-02 00:05:00Z
            JobDefinition delayDef = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("sync-delay", "delay-handler")
                            .fixedDelay(Duration.ofSeconds(30))
                            .calendarKey("may-holiday")
                            .build()
            );
            assertThat(delayDef.nextFireAt()).isEqualTo(Instant.parse("2026-04-30T23:59:30Z").toEpochMilli());

            env.clock.set(Instant.parse("2026-04-30T23:59:35Z"));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(engine.client().findDefinition("sync-delay").orElseThrow().nextFireAt()).isNull();

            long claimAt = env.clock.millis();
            var claimed = env.transport.claimBatch("w1", "default", List.of("delay-handler"), claimAt, claimAt + 5_000L, 4);
            assertThat(claimed).hasSize(1);
            long finishedAt = Instant.parse("2026-04-30T23:59:40Z").toEpochMilli();
            assertThat(env.transport.completeWithEvents(new ExecutionCompletion(
                    claimed.get(0).id(), "w1", 1, JobExecutionStatus.SUCCEEDED, finishedAt, "ok", null, null, null
            )).settled()).isTrue();

            assertThat(engine.client().findDefinition("sync-delay").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-05-02T00:05:00Z").toEpochMilli());

            // 4. 将时钟推进至 2026-05-01 12:00Z（严格处于排除日内）：
            //    自动周期扫描不派发任何任务，但手动触发、人工重跑与业务 ONE_SHOT 显式入队均不受阻拦！
            env.clock.set(Instant.parse("2026-05-01T12:00:00Z"));
            assertThat(engine.scanDueDefinitionsOnce()).isZero();

            JobExecution manualExec = engine.client().triggerDefinition("daily-report");
            assertThat(manualExec.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(engine.client().isExecutionActive(manualExec.id())).isTrue();

            JobExecution rerunExec = engine.client().rerunExecution(claimed.get(0).id());
            assertThat(rerunExec.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(engine.client().isExecutionActive(rerunExec.id())).isTrue();

            String oneShotId = engine.client().enqueue(EnqueueRequest.immediate("daily-report", null));
            assertThat(engine.client().findExecution(oneShotId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.PENDING);

            // 5. 推进至 2026-05-02 09:00:00Z：CRON、FIXED_RATE、FIXED_DELAY 全部按预期合法派发
            env.clock.set(Instant.parse("2026-05-02T09:00:00Z"));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(3);
            assertThat(engine.client().findDefinition("daily-report").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-05-03T09:00:00Z").toEpochMilli());
        }
    }

    @Test
    void tenantCalendarOverridesGlobalCalendarForSameKeyAndBothPreviewAndScheduleHonorPrecedence() {
        TestEnv env = TestEnv.create(Instant.parse("2026-09-30T00:00:00Z"));
        try (JobEngine engine = env.createSchedulerEngine()) {
            // global 域排除 2026-10-01
            engine.client().createCalendar(CreateExclusionCalendarRequest.builder("cn-holidays")
                    .global()
                    .displayName("平台公共法定节假日")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(List.of("2026-10-01"), List.of(), List.of(), List.of()))
                    .build());

            // tenant-a 同键覆盖为排除 2026-10-01 与 2026-10-02
            engine.client().createCalendar(CreateExclusionCalendarRequest.builder("cn-holidays")
                    .tenantId("tenant-a")
                    .displayName("租户 A 扩展假期")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(
                            List.of("2026-10-01", "2026-10-02"), List.of(), List.of(), List.of()))
                    .build());

            // tenant-a 走租户覆盖日历 -> 跳过 10-01 与 10-02，落至 10-03 09:00Z
            JobDefinition defA = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("settle-a", "settle")
                            .tenantId("tenant-a")
                            .cron("0 0 9 * * *", ZoneId.of("UTC"))
                            .calendarKey("cn-holidays")
                            .build()
            );
            // tenant-b 未建同名覆盖日历 -> 自动回落 global 日历，仅跳过 10-01，落至 10-02 09:00Z
            JobDefinition defB = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("settle-b", "settle")
                            .tenantId("tenant-b")
                            .cron("0 0 9 * * *", ZoneId.of("UTC"))
                            .calendarKey("cn-holidays")
                            .build()
            );

            // 注意基准时刻 09-30 00:00Z 首次触发均为 09-30 09:00Z，推进 1 天后验证跳过差异
            assertThat(defA.nextFireAt()).isEqualTo(Instant.parse("2026-09-30T09:00:00Z").toEpochMilli());
            assertThat(defB.nextFireAt()).isEqualTo(Instant.parse("2026-09-30T09:00:00Z").toEpochMilli());

            env.clock.set(Instant.parse("2026-09-30T09:00:00Z"));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(2);

            assertThat(engine.client().findDefinition("tenant-a", "settle-a").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-10-03T09:00:00Z").toEpochMilli());
            assertThat(engine.client().findDefinition("tenant-b", "settle-b").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-10-02T09:00:00Z").toEpochMilli());

            // Cron 预演同样严格遵循租户优先于 global
            long from = Instant.parse("2026-09-30T10:00:00Z").toEpochMilli();
            CronPreviewResult previewA = engine.client().previewCron(
                    "tenant-a", "0 0 9 * * *", "UTC", 2, from, "cn-holidays");
            CronPreviewResult previewB = engine.client().previewCron(
                    "tenant-b", "0 0 9 * * *", "UTC", 2, from, "cn-holidays");

            assertThat(previewA.nextTimes()).extracting(CronPreviewResult.FireTime::epochMs).containsExactly(
                    Instant.parse("2026-10-03T09:00:00Z").toEpochMilli(),
                    Instant.parse("2026-10-04T09:00:00Z").toEpochMilli()
            );
            assertThat(previewB.nextTimes()).extracting(CronPreviewResult.FireTime::epochMs).containsExactly(
                    Instant.parse("2026-10-02T09:00:00Z").toEpochMilli(),
                    Instant.parse("2026-10-03T09:00:00Z").toEpochMilli()
            );
        }
    }

    @Test
    void enforcesCalendarInUseDeleteProtectionAndRecomputesEnabledDefinitionsOnRuleUpdate() {
        TestEnv env = TestEnv.create(Instant.parse("2026-06-01T00:00:00Z"));
        try (JobEngine engine = env.createSchedulerEngine()) {
            ExclusionCalendar globalCal = engine.client().createCalendar(
                    CreateExclusionCalendarRequest.builder("release-window")
                            .global()
                            .displayName("平台发布窗口")
                            .zoneId("UTC")
                            .rules(new ExclusionCalendarRules(List.of("2026-06-01"), List.of(), List.of(), List.of()))
                            .build()
            );
            ExclusionCalendar tenantACal = engine.client().createCalendar(
                    CreateExclusionCalendarRequest.builder("release-window")
                            .tenantId("tenant-a")
                            .displayName("租户 A 覆盖窗口")
                            .zoneId("UTC")
                            .rules(new ExclusionCalendarRules(List.of("2026-06-01"), List.of(), List.of(), List.of()))
                            .build()
            );

            // tenant-b（启用）与 tenant-b（停用）引用 global；tenant-a（启用）引用自有覆盖日历
            JobDefinition defBEnabled = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("b-enabled", "h")
                            .tenantId("tenant-b")
                            .cron("0 0 9 * * *", ZoneId.of("UTC"))
                            .calendarKey("release-window")
                            .build()
            );
            JobDefinition defBDisabled = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("b-disabled", "h")
                            .tenantId("tenant-b")
                            .cron("0 0 9 * * *", ZoneId.of("UTC"))
                            .calendarKey("release-window")
                            .enabled(false)
                            .build()
            );
            JobDefinition defAEnabled = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("a-enabled", "h")
                            .tenantId("tenant-a")
                            .cron("0 0 9 * * *", ZoneId.of("UTC"))
                            .calendarKey("release-window")
                            .build()
            );
            assertThat(defBEnabled.nextFireAt()).isEqualTo(Instant.parse("2026-06-02T09:00:00Z").toEpochMilli());
            assertThat(defBDisabled.nextFireAt()).isNull();
            assertThat(defAEnabled.nextFireAt()).isEqualTo(Instant.parse("2026-06-02T09:00:00Z").toEpochMilli());

            // 1. 删除仍在用的租户日历与被跨租户引用的 global 日历均必须抛 409 CALENDAR_IN_USE
            assertThatThrownBy(() -> engine.client().deleteCalendar("tenant-a", "release-window"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_CALENDAR_IN_USE);
            assertThatThrownBy(() -> engine.client().deleteCalendar(TenantScope.GLOBAL_ID, "release-window"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_CALENDAR_IN_USE);

            // 2. 更新 global 日历增加排除 2026-06-02、2026-06-03：
            //    仅受 global 生效影响的 tenant-b 启用定义立即重算至 06-04；停用定义保持 null；已被覆盖的 tenant-a 保持 06-02！
            ExclusionCalendar updatedGlobal = engine.client().updateCalendar(
                    UpdateExclusionCalendarRequest.builder("release-window", globalCal.version())
                            .global()
                            .rules(new ExclusionCalendarRules(
                                    List.of("2026-06-01", "2026-06-02", "2026-06-03"), List.of(), List.of(), List.of()))
                            .updatedBy("platform-ops")
                            .build()
            );
            assertThat(updatedGlobal.version()).isEqualTo(1L);
            assertThat(engine.client().findDefinition("tenant-b", "b-enabled").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-06-04T09:00:00Z").toEpochMilli());
            assertThat(engine.client().findDefinition("tenant-b", "b-disabled").orElseThrow().nextFireAt())
                    .isNull();
            assertThat(engine.client().findDefinition("tenant-a", "a-enabled").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-06-02T09:00:00Z").toEpochMilli());

            // 3. 更新 tenant-a 日历为全周 7 天排除（触发 366 天熔断）-> a-enabled 自动暂停（nextFireAt=null）；
            //    修正 tenant-a 日历恢复正常规则后 -> a-enabled 自动恢复并重算 nextFireAt！
            ExclusionCalendar allBlocked = engine.client().updateCalendar(
                    UpdateExclusionCalendarRequest.builder("release-window", tenantACal.version())
                            .tenantId("tenant-a")
                            .rules(new ExclusionCalendarRules(
                                    List.of(), List.of(),
                                    List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"),
                                    List.of()))
                            .build()
            );
            assertThat(engine.client().findDefinition("tenant-a", "a-enabled").orElseThrow().nextFireAt()).isNull();

            engine.client().updateCalendar(
                    UpdateExclusionCalendarRequest.builder("release-window", allBlocked.version())
                            .tenantId("tenant-a")
                            .rules(new ExclusionCalendarRules(List.of("2026-06-01"), List.of(), List.of(), List.of()))
                            .build()
            );
            assertThat(engine.client().findDefinition("tenant-a", "a-enabled").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-06-02T09:00:00Z").toEpochMilli());

            // 4. 解绑 tenant-b 全部引用后（仅剩已由 tenant-a 自有覆盖的引用），允许安全删除 global 日历
            JobDefinition latestBEnabled = engine.client().findDefinition("tenant-b", "b-enabled").orElseThrow();
            engine.client().updateDefinition(UpdateJobDefinitionRequest.builder("b-enabled", latestBEnabled.version())
                    .tenantId("tenant-b")
                    .calendarKey("")
                    .build());
            engine.client().updateDefinition(UpdateJobDefinitionRequest.builder("b-disabled", defBDisabled.version())
                    .tenantId("tenant-b")
                    .calendarKey("")
                    .build());

            engine.client().deleteCalendar(TenantScope.GLOBAL_ID, "release-window");
            assertThat(engine.client().findCalendar(TenantScope.GLOBAL_ID, "release-window")).isEmpty();
            // tenant-a 的自有日历不受影响
            assertThat(engine.client().findCalendar("tenant-a", "release-window")).isPresent();
        }
    }

    @Test
    void metadataOnlyCalendarUpdatePreservesFixedRateAndPausedFixedDelayWakesDespiteActiveManualExecution() {
        TestEnv env = TestEnv.create(Instant.parse("2026-07-01T00:00:00Z"));
        try (JobEngine engine = env.createSchedulerEngine()) {
            ExclusionCalendar cal = engine.client().createCalendar(
                    CreateExclusionCalendarRequest.builder("ops-cal")
                            .tenantId("tenant-m")
                            .zoneId("UTC")
                            .rules(new ExclusionCalendarRules(List.of("2026-07-02"), List.of(), List.of(), List.of()))
                            .build()
            );

            // 1. FIXED_RATE 每 1 小时触发：初始 next_fire_at = 01:00:00Z；推进时钟至 00:30:00Z 后仅改 displayName/description，
            //    不应无故把 next_fire_at 重置为 01:30:00Z
            JobDefinition rateDef = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("rate-keep-cycle", "h-rate")
                            .tenantId("tenant-m")
                            .fixedRate(Duration.ofHours(1))
                            .calendarKey("ops-cal")
                            .build()
            );
            assertThat(rateDef.nextFireAt()).isEqualTo(Instant.parse("2026-07-01T01:00:00Z").toEpochMilli());

            env.clock.set(Instant.parse("2026-07-01T00:30:00Z"));
            ExclusionCalendar metaUpdated = engine.client().updateCalendar(
                    UpdateExclusionCalendarRequest.builder("ops-cal", cal.version())
                            .tenantId("tenant-m")
                            .displayName("仅更新展示名")
                            .description("不应重置周期")
                            .build()
            );
            assertThat(engine.client().findDefinition("tenant-m", "rate-keep-cycle").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-07-01T01:00:00Z").toEpochMilli());

            // 2. FIXED_DELAY 定义先因全周 7 天排除暂停（next_fire_at = null），期间人工触发一条活跃 MANUAL 执行；
            //    随后放宽日历规则 -> 由于活跃的不是 SCHEDULED 执行，FIXED_DELAY 必须立即被重算唤醒而非永久停摆！
            ExclusionCalendar allBlocked = engine.client().updateCalendar(
                    UpdateExclusionCalendarRequest.builder("ops-cal", metaUpdated.version())
                            .tenantId("tenant-m")
                            .rules(new ExclusionCalendarRules(
                                    List.of(), List.of(),
                                    List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"),
                                    List.of()))
                            .build()
            );
            JobDefinition delayDef = engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("delay-manual-active", "h-delay")
                            .tenantId("tenant-m")
                            .fixedDelay(Duration.ofMinutes(10))
                            .calendarKey("ops-cal")
                            .build()
            );
            assertThat(delayDef.nextFireAt()).isNull();

            // 人工手动触发一条活跃 PENDING 执行（trigger_source = MANUAL）
            JobExecution manualExec = engine.client().triggerDefinition(
                    TriggerJobRequest.builder("delay-manual-active")
                            .tenantId("tenant-m")
                            .triggeredBy("ops-manual")
                            .build()
            );
            assertThat(manualExec.status()).isEqualTo(JobExecutionStatus.PENDING);

            // 放宽排除规则 -> 立即唤醒 FIXED_DELAY（00:30 + 10m = 00:40:00Z）
            engine.client().updateCalendar(
                    UpdateExclusionCalendarRequest.builder("ops-cal", allBlocked.version())
                            .tenantId("tenant-m")
                            .rules(ExclusionCalendarRules.empty())
                            .build()
            );
            assertThat(engine.client().findDefinition("tenant-m", "delay-manual-active").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-07-01T00:40:00Z").toEpochMilli());
        }
    }

    private static final class TestEnv {
        final MutableClock clock;
        final DataSourceConnectionProvider provider;
        final SqlDialect dialect = new H2Dialect();
        final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        final JdbcJobDefinitionStore definitionStore;
        final JdbcJobExecutionStore executionStore;
        final JdbcJobLogStore logStore;
        final JdbcWorkerNodeStore workerNodeStore;
        final JdbcExclusionCalendarStore calendarStore;
        final DirectJdbcTransport transport;

        private TestEnv(MutableClock clock, DataSourceConnectionProvider provider) {
            this.clock = clock;
            this.provider = provider;
            this.definitionStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock);
            this.executionStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock);
            this.logStore = new JdbcJobLogStore(provider, dialect);
            this.workerNodeStore = new JdbcWorkerNodeStore(provider, jsonCodec);
            this.calendarStore = new JdbcExclusionCalendarStore(provider, dialect);
            this.transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        }

        static TestEnv create(Instant initialInstant) {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:cal_it_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            MutableClock clock = new MutableClock(initialInstant.toEpochMilli());
            DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
            new JdbcSchemaMigrator(provider, new H2Dialect(), clock, new SchemaMigrationConfig(true)).migrate();
            return new TestEnv(clock, provider);
        }

        JobEngine createSchedulerEngine() {
            return JobEngine.builder()
                    .clock(clock)
                    .config(JobEngineConfig.builder()
                            .nodeId("cal-sched-1")
                            .schedulerEnabled(true)
                            .workerEnabled(false)
                            .consoleEnabled(false)
                            .retentionEnabled(false)
                            .build())
                    .definitionStore(definitionStore)
                    .executionStore(executionStore)
                    .workerNodeStore(workerNodeStore)
                    .calendarStore(calendarStore)
                    .executionTransport(transport)
                    .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                    .logStore(logStore)
                    .jsonCodec(jsonCodec)
                    .build();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMs) {
            this.millis = new AtomicLong(initialMs);
        }

        void set(Instant instant) {
            millis.set(instant.toEpochMilli());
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
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
