package io.github.atengk.job.worker.spring.observability;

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
 * 面向跨库远程 Worker 的 {@code Micrometer} 软依赖观测监听器。
 *
 * <p>实例字段 {@code engineRef} 强持有绑定后的 {@link JobEngine}，避免 {@link Gauge} 弱引用在
 * Minor GC 后永久回落 {@code NaN}；完成上报严格遵循先记录 {@link Timer} 再累加 {@link Counter} 顺序。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerMicrometerObservationListener implements JobObservationListener {

    private final MeterRegistry meterRegistry;
    private final AtomicReference<JobEngine> engineRef = new AtomicReference<>();

    public WorkerMicrometerObservationListener(MeterRegistry meterRegistry) {
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry 不能为空");
    }

    /**
     * 绑定纯远程 Worker {@link JobEngine} 并注册实时在途执行与可用槽位水位 {@link Gauge}。
     */
    public void bindEngine(JobEngine jobEngine) {
        if (jobEngine != null && engineRef.compareAndSet(null, jobEngine)) {
            String nodeId = jobEngine.config().nodeId();
            String workerGroup = jobEngine.config().workerGroup();
            Gauge.builder("ateng.job.worker.active", engineRef,
                            ref -> {
                                JobEngine engine = ref.get();
                                return engine == null ? 0.0d : engine.activeExecutionCount();
                            })
                    .description("当前远程 Worker 节点在途执行的任务数量")
                    .tag("node_id", nodeId)
                    .tag("worker_group", workerGroup)
                    .register(meterRegistry);
            Gauge.builder("ateng.job.worker.slots.available", engineRef,
                            ref -> {
                                JobEngine engine = ref.get();
                                return engine == null ? 0.0d : engine.availableConcurrencySlots();
                            })
                    .description("当前远程 Worker 节点剩余可用并发槽位数")
                    .tag("node_id", nodeId)
                    .tag("worker_group", workerGroup)
                    .register(meterRegistry);
        }
    }

    @Override
    public void onClaimed(String workerGroup, int count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("ateng.job.claimed")
                .description("远程 Worker 节点认领任务总数")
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

        // 先上报耗时分布 Timer 再递增完成 Counter，保证外部观测到计数变化时分布已就绪
        Timer.builder("ateng.job.execution.duration")
                .description("远程 Worker 任务单次执行耗时分布")
                .tag("tenant", tenantTag)
                .tag("definition", defTag)
                .tag("worker_group", groupTag)
                .tag("status", statusTag)
                .register(meterRegistry)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);

        Counter.builder("ateng.job.completed")
                .description("远程 Worker 任务到达终态总数")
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
                .description("远程 Worker 任务异常回拨重试总数")
                .tag("tenant", safeTag(tenantId))
                .tag("definition", safeTag(definitionKey))
                .tag("worker_group", safeTag(workerGroup))
                .register(meterRegistry)
                .increment();
    }

    private static String safeTag(String value) {
        return (value == null || value.isBlank()) ? "default" : value;
    }
}
