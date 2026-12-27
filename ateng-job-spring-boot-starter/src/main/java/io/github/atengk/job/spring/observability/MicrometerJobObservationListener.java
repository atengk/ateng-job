package io.github.atengk.job.spring.observability;

import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.engine.JobEngine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 {@code Micrometer} 的 {@link JobObservationListener} 软依赖实现。
 *
 * <p>注册核心调度计数器、执行耗时分布 Timer 与活跃/可用槽位 Gauge。
 * W3C {@code traceparent} 的执行线程 MDC 透传已解耦至核心自动配置的轻量监听器，
 * 确保关闭指标或移除 {@code micrometer-core} 时追踪透传仍独立可用。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class MicrometerJobObservationListener implements JobObservationListener {

    private final MeterRegistry meterRegistry;
    private final AtomicReference<JobEngine> engineRef = new AtomicReference<>();

    public MicrometerJobObservationListener(MeterRegistry meterRegistry) {
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry 不能为空");
    }

    /**
     * 绑定 {@link JobEngine} 实例并注册实时并发水位 Gauge。
     *
     * @param jobEngine 调度引擎
     */
    public void bindEngine(JobEngine jobEngine) {
        if (jobEngine != null && engineRef.compareAndSet(null, jobEngine)) {
            String nodeId = jobEngine.config().nodeId();
            String workerGroup = jobEngine.config().workerGroup();
            Gauge.builder("ateng.job.worker.active", jobEngine, JobEngine::activeExecutionCount)
                    .description("当前节点在途执行的任务数量")
                    .tag("node_id", nodeId)
                    .tag("worker_group", workerGroup)
                    .register(meterRegistry);
            Gauge.builder("ateng.job.worker.slots.available", jobEngine, JobEngine::availableConcurrencySlots)
                    .description("当前节点剩余可用并发槽位数")
                    .tag("node_id", nodeId)
                    .tag("worker_group", workerGroup)
                    .register(meterRegistry);
        }
    }

    @Override
    public void onEnqueue(String tenantId, String definitionKey, String workerGroup, boolean wakeupNeeded) {
        Counter.builder("ateng.job.enqueued")
                .description("任务入队总数")
                .tag("tenant", safeTag(tenantId))
                .tag("definition", safeTag(definitionKey))
                .tag("worker_group", safeTag(workerGroup))
                .register(meterRegistry)
                .increment();
    }

    @Override
    public void onClaimed(String workerGroup, int count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("ateng.job.claimed")
                .description("Worker 节点认领任务总数")
                .tag("worker_group", safeTag(workerGroup))
                .register(meterRegistry)
                .increment(count);
    }

    @Override
    public void onCompleted(String tenantId,
                            String definitionKey,
                            String workerGroup,
                            JobExecutionStatus status,
                            long durationMs) {
        String tenantTag = safeTag(tenantId);
        String defTag = safeTag(definitionKey);
        String groupTag = safeTag(workerGroup);
        String statusTag = status != null ? status.name() : "UNKNOWN";

        // 先记录耗时 Timer 再累加完成 Counter，确保外部按 completed 计数观测时耗时分布已就绪
        Timer.builder("ateng.job.execution.duration")
                .description("任务单次执行耗时分布")
                .tag("tenant", tenantTag)
                .tag("definition", defTag)
                .tag("worker_group", groupTag)
                .tag("status", statusTag)
                .register(meterRegistry)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);

        Counter.builder("ateng.job.completed")
                .description("任务到达终态总数")
                .tag("tenant", tenantTag)
                .tag("definition", defTag)
                .tag("worker_group", groupTag)
                .tag("status", statusTag)
                .register(meterRegistry)
                .increment();
    }

    @Override
    public void onRetried(String tenantId, String definitionKey, String workerGroup) {
        Counter.builder("ateng.job.retried")
                .description("任务异常回拨重试总数")
                .tag("tenant", safeTag(tenantId))
                .tag("definition", safeTag(definitionKey))
                .tag("worker_group", safeTag(workerGroup))
                .register(meterRegistry)
                .increment();
    }

    @Override
    public void onScheduleScan(int advancedCount) {
        if (advancedCount <= 0) {
            return;
        }
        Counter.builder("ateng.job.schedule.dispatched")
                .description("周期调度推进到期定义总数")
                .register(meterRegistry)
                .increment(advancedCount);
    }

    @Override
    public void onLeaseSweep(int recoveredCount, int failedCount, int cancelledCount) {
        recordSweep("RECOVERED", recoveredCount);
        recordSweep("FAILED", failedCount);
        recordSweep("CANCELLED", cancelledCount);
    }

    private void recordSweep(String outcome, int count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("ateng.job.lease.sweep")
                .description("过期租约回收巡检计数")
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment(count);
    }

    private static String safeTag(String value) {
        return (value == null || value.isBlank()) ? "default" : value;
    }
}
