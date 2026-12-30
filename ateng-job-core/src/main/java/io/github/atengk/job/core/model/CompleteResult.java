package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Set;

/**
 * {@code ExecutionTransport.completeWithEvents} 终态结算结果，携带同事务判定的告警/恢复旁路事件、
 * 待唤醒工作组以及可选的受影响 {@code WorkflowRun} ID（供引擎提交后无死锁零延迟推进工作流状态机）。
 *
 * @param settled               是否实际通过 Fencing 校验并完成终态落盘
 * @param followUpEvents        需由引擎在提交后旁路发布的衍生事件（如 {@code ALERT_TRIGGERED} / {@code ALERT_RECOVERED}）
 * @param wakeupWorkerGroups    同事务内因派发 {@code SHARD_REDUCE}、释放分片并发槽位或激活排队父实例而需立即唤醒的工作组集合
 * @param affectedWorkflowRunId 若本次终态结算（或同事务收口的父汇总实例）归属某个 {@code WorkflowRun}，返回其运行实例 ID；否则为空
 * @author Ateng
 * @since 2026-12-27
 */
public record CompleteResult(
        boolean settled,
        List<ExecutionEvent> followUpEvents,
        Set<String> wakeupWorkerGroups,
        String affectedWorkflowRunId
) {

    public CompleteResult {
        followUpEvents = followUpEvents == null ? List.of() : List.copyOf(followUpEvents);
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
    }

    /**
     * 向后兼容 3 参构造器（缺省 {@code affectedWorkflowRunId = null}）。
     */
    public CompleteResult(boolean settled,
                          List<ExecutionEvent> followUpEvents,
                          Set<String> wakeupWorkerGroups) {
        this(settled, followUpEvents, wakeupWorkerGroups, null);
    }

    /**
     * 向后兼容 2 参构造器（缺省 {@code wakeupWorkerGroups = Set.of()} 与 {@code affectedWorkflowRunId = null}）。
     */
    public CompleteResult(boolean settled, List<ExecutionEvent> followUpEvents) {
        this(settled, followUpEvents, Set.of(), null);
    }

    public static CompleteResult notSettled() {
        return new CompleteResult(false, List.of(), Set.of(), null);
    }

    public static CompleteResult accepted() {
        return new CompleteResult(true, List.of(), Set.of(), null);
    }

    public static CompleteResult accepted(List<ExecutionEvent> followUpEvents) {
        return new CompleteResult(true, followUpEvents, Set.of(), null);
    }

    public static CompleteResult accepted(List<ExecutionEvent> followUpEvents, Set<String> wakeupWorkerGroups) {
        return new CompleteResult(true, followUpEvents, wakeupWorkerGroups, null);
    }

    public static CompleteResult accepted(List<ExecutionEvent> followUpEvents,
                                          Set<String> wakeupWorkerGroups,
                                          String affectedWorkflowRunId) {
        return new CompleteResult(true, followUpEvents, wakeupWorkerGroups, affectedWorkflowRunId);
    }
}
