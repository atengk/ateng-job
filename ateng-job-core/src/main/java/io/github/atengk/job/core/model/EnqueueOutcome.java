package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 存储层执行入队后的返回值对象。
 *
 * @param executionId  新建或命中的已有活跃执行实例 ID
 * @param wakeupNeeded 是否需要在事务提交后触发 {@code ScheduleWakeupNotifier}；
 *                     新建实例与重排 {@code PENDING} 实例为 {@code true}，
 *                     {@link BizKeyConflictPolicy#IGNORE_EXISTING} 幂等命中或 0 节点广播直接终态失败时为 {@code false}
 * @param events       需在事务提交后旁路发布的衍生领域事件（例如 0 节点广播直转 {@code FAILED (NO_ONLINE_WORKERS)} 及告警事件）
 * @author Ateng
 * @since 2026-12-27
 */
public record EnqueueOutcome(
        String executionId,
        boolean wakeupNeeded,
        List<ExecutionEvent> events
) {

    public EnqueueOutcome {
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("EnqueueOutcome.executionId 不能为空");
        }
        events = events == null ? List.of() : List.copyOf(events);
    }

    /**
     * 向后兼容构造器（无衍生旁路事件）。
     *
     * @param executionId  新建或命中的执行实例 ID
     * @param wakeupNeeded 是否需要提交后唤醒拉取
     */
    public EnqueueOutcome(String executionId, boolean wakeupNeeded) {
        this(executionId, wakeupNeeded, List.of());
    }
}
