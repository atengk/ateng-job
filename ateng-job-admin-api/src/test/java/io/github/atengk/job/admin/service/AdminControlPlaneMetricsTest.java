package io.github.atengk.job.admin.service;

import io.github.atengk.job.admin.dto.OverviewMetricsResponse;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.AllowAllAtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 大盘窗口成功率聚合口径单测（Issue #154）：
 * 验证 {@code successRate} 严格按有效执行口径 {@code SUCCEEDED / (SUCCEEDED + FAILED)} 计算，
 * 排除非故障终态 {@code CANCELLED} 与 {@code DISCARDED}，且无有效样本时向后兼容返回 {@code 1.0}。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class AdminControlPlaneMetricsTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-31T14:00:00Z");

    @Test
    void excludesCancelledAndDiscardedFromSuccessRateDenominator() {
        AtomicReference<ExecutionMetricsSummary> summaryRef = new AtomicReference<>();
        AdminControlPlaneService service = createService(summaryRef);
        AdminRequestContext ctx = readContext();

        // 1. 电商支付后主动撤单与防重叠 SKIP 跳过均属于正常非故障终态，不应拉低成功率
        summaryRef.set(new ExecutionMetricsSummary(
                0L, 0L, 26L, 23L, 0L, 1L, 2L, 460L, 23L, List.of()));
        OverviewMetricsResponse noFailure = service.overviewMetrics(ctx, 1_000L, 2_000L, 4);
        assertThat(noFailure.successRate()).isCloseTo(1.0, within(1e-9));
        assertThat(noFailure.cancelledInWindow()).isEqualTo(1L);
        assertThat(noFailure.discardedInWindow()).isEqualTo(2L);

        // 2. 同时存在成功、失败、取消、丢弃时，仅以 SUCCEEDED + FAILED 为分母
        summaryRef.set(new ExecutionMetricsSummary(
                0L, 0L, 13L, 3L, 1L, 5L, 4L, 400L, 4L, List.of()));
        OverviewMetricsResponse mixed = service.overviewMetrics(ctx, 1_000L, 2_000L, 4);
        assertThat(mixed.successRate()).isCloseTo(0.75, within(1e-9));

        // 3. 窗口内全部被取消或策略丢弃（无有效成功/失败样本）时，保持 1.0 向后兼容
        summaryRef.set(new ExecutionMetricsSummary(
                0L, 0L, 5L, 0L, 0L, 3L, 2L, 0L, 0L, List.of()));
        OverviewMetricsResponse neutralOnly = service.overviewMetrics(ctx, 1_000L, 2_000L, 4);
        assertThat(neutralOnly.successRate()).isCloseTo(1.0, within(1e-9));

        // 4. 全部有效执行均失败时，即使夹杂取消记录，成功率仍为 0.0
        summaryRef.set(new ExecutionMetricsSummary(
                0L, 0L, 6L, 0L, 2L, 4L, 0L, 200L, 2L, List.of()));
        OverviewMetricsResponse allFailed = service.overviewMetrics(ctx, 1_000L, 2_000L, 4);
        assertThat(allFailed.successRate()).isCloseTo(0.0, within(1e-9));
    }

    private static AdminControlPlaneService createService(AtomicReference<ExecutionMetricsSummary> summaryRef) {
        JobDefinitionStore defStore = (JobDefinitionStore) Proxy.newProxyInstance(
                JobDefinitionStore.class.getClassLoader(),
                new Class<?>[]{JobDefinitionStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findAllByTenant", "findAll", "findDueDefinitions" -> List.of();
                    case "findByKey" -> Optional.empty();
                    case "insertIfAbsent", "advanceSchedule" -> false;
                    default -> null;
                }
        );

        JobExecutionStore execStore = new JobExecutionStore() {
            @Override
            public EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<JobExecution> findById(String executionId) {
                return Optional.empty();
            }

            @Override
            public boolean isActive(String executionId) {
                return false;
            }

            @Override
            public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
                return List.of();
            }

            @Override
            public ExecutionMetricsSummary aggregateMetrics(String tenantId,
                                                            Set<String> allowedWorkerGroups,
                                                            long fromMs,
                                                            long toMs,
                                                            int bucketCount) {
                return summaryRef.get();
            }
        };

        JobLogStore logStore = (JobLogStore) Proxy.newProxyInstance(
                JobLogStore.class.getClassLoader(),
                new Class<?>[]{JobLogStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "query" -> List.of();
                    case "tail" -> (AutoCloseable) () -> {};
                    default -> null;
                }
        );

        ExecutionTransport transport = (ExecutionTransport) Proxy.newProxyInstance(
                ExecutionTransport.class.getClassLoader(),
                new Class<?>[]{ExecutionTransport.class},
                (proxy, method, args) -> null
        );

        JobEngine engine = JobEngine.builder()
                .clock(Clock.fixed(FIXED_NOW, ZoneOffset.UTC))
                .config(JobEngineConfig.builder()
                        .schedulerEnabled(false)
                        .workerEnabled(false)
                        .consoleEnabled(true)
                        .build())
                .definitionStore(defStore)
                .executionStore(execStore)
                .logStore(logStore)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .build();

        AdminContextResolver resolver = new AdminContextResolver(
                new AllowAllAtengJobAuthProvider(), null, defStore);
        return new AdminControlPlaneService(engine, resolver, "/ateng-job", "0.3.0-SNAPSHOT");
    }

    private static AdminRequestContext readContext() {
        JobPrincipal principal = new JobPrincipal(
                "ops-1", "运维值班", EnumSet.of(JobPermission.READ), Set.of());
        return new AdminRequestContext(
                principal, TenantScope.DEFAULT, false, List.of(TenantScope.DEFAULT_ID), "test");
    }
}
