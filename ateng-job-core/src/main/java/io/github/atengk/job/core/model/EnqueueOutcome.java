package io.github.atengk.job.core.model;

/**
 * 存储层执行入队后的返回值对象。
 *
 * @param executionId  新建或命中的已有活跃执行实例 ID
 * @param wakeupNeeded 是否需要在事务提交后触发 {@code ScheduleWakeupNotifier}；
 *                     新建实例与重排 {@code PENDING} 实例为 {@code true}，
 *                     {@link BizKeyConflictPolicy#IGNORE_EXISTING} 幂等命中时为 {@code false}
 * @author Ateng
 * @since 2026-12-27
 */
public record EnqueueOutcome(String executionId, boolean wakeupNeeded) {

    public EnqueueOutcome {
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("EnqueueOutcome.executionId 不能为空");
        }
    }
}
