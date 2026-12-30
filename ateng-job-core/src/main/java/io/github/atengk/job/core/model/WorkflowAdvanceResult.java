package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Set;

/**
 * 单次 {@link WorkflowRun} 状态机推进结果，携带需唤醒的下游工作组集合与衍生领域事件。
 *
 * @param advanced           是否发生至少一次状态变更、节点派发或终态收敛
 * @param terminal           推进结束后该 {@link WorkflowRun} 是否已进入不可变终态
 * @param wakeupWorkerGroups 本轮新派发 {@code TASK} 节点所属的待唤醒 {@code WorkerGroup} 集合
 * @param events             本轮产生的旁路工作流或子任务衍生领域事件
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowAdvanceResult(
        boolean advanced,
        boolean terminal,
        Set<String> wakeupWorkerGroups,
        List<ExecutionEvent> events
) {

    public WorkflowAdvanceResult {
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static WorkflowAdvanceResult idle() {
        return new WorkflowAdvanceResult(false, false, Set.of(), List.of());
    }
}
