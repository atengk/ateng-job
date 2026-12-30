package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 取消 {@link WorkflowRun} 操作的原子裁决结果，携带待唤醒工作组与待旁路广播的领域事件列表。
 *
 * @param result             取消结果分类（{@link CancelResult#NOT_FOUND} / {@link CancelResult#CANCELLED_IMMEDIATELY} / {@link CancelResult#CANCEL_REQUESTED}）
 * @param wakeupWorkerGroups 取消或收口后需唤醒的下游工作组集合（例如归还槽位激活排队 Run 或广播/分片接力）
 * @param events             本次取消触发的旁路领域事件（含 {@code WORKFLOW_CANCELLED} 与即时取消子执行事件）
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowCancelOutcome(
        CancelResult result,
        Set<String> wakeupWorkerGroups,
        List<ExecutionEvent> events
) {

    public WorkflowCancelOutcome {
        Objects.requireNonNull(result, "result 不能为空");
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static WorkflowCancelOutcome notFound() {
        return new WorkflowCancelOutcome(CancelResult.NOT_FOUND, Set.of(), List.of());
    }

    public static WorkflowCancelOutcome of(CancelResult result,
                                           Set<String> wakeupWorkerGroups,
                                           List<ExecutionEvent> events) {
        return new WorkflowCancelOutcome(result, wakeupWorkerGroups, events);
    }
}
