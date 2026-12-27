package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 按 {@link OverlappingPolicy} 原子推进调度计划后的结果对象。
 *
 * @param advanced   乐观锁 CAS 是否成功推进定义计划
 * @param dispatched 是否实际向活跃热表派发了新的 {@code PENDING} 执行实例（需唤醒拉取）
 * @param events     需旁路发布的领域事件列表（如 {@code EXECUTION_DISCARDED}、{@code EXECUTION_CANCELLED}）
 * @author Ateng
 * @since 2026-12-27
 */
public record AdvanceScheduleResult(
        boolean advanced,
        boolean dispatched,
        List<ExecutionEvent> events
) {

    public AdvanceScheduleResult {
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static AdvanceScheduleResult notAdvanced() {
        return new AdvanceScheduleResult(false, false, List.of());
    }

    public static AdvanceScheduleResult advancedNoDispatch() {
        return new AdvanceScheduleResult(true, false, List.of());
    }

    public static AdvanceScheduleResult dispatched(List<ExecutionEvent> events) {
        return new AdvanceScheduleResult(true, true, events);
    }

    public static AdvanceScheduleResult discarded(ExecutionEvent event) {
        return new AdvanceScheduleResult(true, false, event == null ? List.of() : List.of(event));
    }
}
