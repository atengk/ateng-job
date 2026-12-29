package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 取消活跃执行实例后的完整结果对象（含同步收口广播父实例时产生的领域/告警事件及待唤醒工作组）。
 *
 * @param result             取消结果分类
 * @param events             需在事务提交后旁路发布的衍生领域事件（含父汇总终态与防风暴告警）
 * @param wakeupWorkerGroups 取消释放槽位后若当场激活了排队中的广播父实例，需在事务提交后唤醒的工作组集合
 * @author Ateng
 * @since 2026-12-29
 */
public record CancelOutcome(
        CancelResult result,
        List<ExecutionEvent> events,
        Set<String> wakeupWorkerGroups
) {

    public CancelOutcome {
        Objects.requireNonNull(result, "CancelOutcome.result 不能为空");
        events = events == null ? List.of() : List.copyOf(events);
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
    }

    public static CancelOutcome of(CancelResult result) {
        return new CancelOutcome(result, List.of(), Set.of());
    }

    public static CancelOutcome of(CancelResult result, List<ExecutionEvent> events) {
        return new CancelOutcome(result, events, Set.of());
    }
}
