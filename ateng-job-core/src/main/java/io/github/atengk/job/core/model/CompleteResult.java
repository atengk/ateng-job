package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Set;

/**
 * {@code ExecutionTransport.completeWithEvents} 终态结算结果，携带同事务判定的告警/恢复旁路事件与待唤醒工作组。
 *
 * @param settled            是否实际通过 Fencing 校验并完成终态落盘
 * @param followUpEvents     需由引擎在提交后旁路发布的衍生事件（如 {@code ALERT_TRIGGERED} / {@code ALERT_RECOVERED}）
 * @param wakeupWorkerGroups 同事务内因派发 {@code SHARD_REDUCE}、释放分片并发槽位或激活排队父实例而需立即唤醒的工作组集合
 * @author Ateng
 * @since 2026-12-27
 */
public record CompleteResult(
        boolean settled,
        List<ExecutionEvent> followUpEvents,
        Set<String> wakeupWorkerGroups
) {

    public CompleteResult {
        followUpEvents = followUpEvents == null ? List.of() : List.copyOf(followUpEvents);
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
    }

    /**
     * 向后兼容 2 参构造器（缺省 {@code wakeupWorkerGroups = Set.of()}）。
     */
    public CompleteResult(boolean settled, List<ExecutionEvent> followUpEvents) {
        this(settled, followUpEvents, Set.of());
    }

    public static CompleteResult notSettled() {
        return new CompleteResult(false, List.of(), Set.of());
    }

    public static CompleteResult accepted() {
        return new CompleteResult(true, List.of(), Set.of());
    }

    public static CompleteResult accepted(List<ExecutionEvent> followUpEvents) {
        return new CompleteResult(true, followUpEvents, Set.of());
    }

    public static CompleteResult accepted(List<ExecutionEvent> followUpEvents, Set<String> wakeupWorkerGroups) {
        return new CompleteResult(true, followUpEvents, wakeupWorkerGroups);
    }
}
