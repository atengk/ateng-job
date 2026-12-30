package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 周期 {@link WorkflowDefinition} 按 {@code OverlappingPolicy} 原子推进计划的裁决结果。
 *
 * @param advanced   是否成功抢占乐观锁并推进 {@code next_fire_at}
 * @param dispatched 是否生成了待运行的 {@link WorkflowRun}
 * @param discarded  是否因重叠策略（{@code SKIP}/{@code QUEUE}）丢弃并落盘 {@code DISCARDED} 实例
 * @param runId      生成的 {@link WorkflowRun} ID（未生成时为空）
 * @param events     衍生领域事件列表
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowScheduleAdvanceResult(
        boolean advanced,
        boolean dispatched,
        boolean discarded,
        String runId,
        List<ExecutionEvent> events
) {

    public WorkflowScheduleAdvanceResult {
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static WorkflowScheduleAdvanceResult notAdvanced() {
        return new WorkflowScheduleAdvanceResult(false, false, false, null, List.of());
    }

    public static WorkflowScheduleAdvanceResult advancedNoDispatch() {
        return new WorkflowScheduleAdvanceResult(true, false, false, null, List.of());
    }

    public static WorkflowScheduleAdvanceResult dispatched(String runId, List<ExecutionEvent> events) {
        return new WorkflowScheduleAdvanceResult(true, true, false, runId, events);
    }

    public static WorkflowScheduleAdvanceResult discarded(String runId, List<ExecutionEvent> events) {
        return new WorkflowScheduleAdvanceResult(true, false, true, runId, events);
    }
}
