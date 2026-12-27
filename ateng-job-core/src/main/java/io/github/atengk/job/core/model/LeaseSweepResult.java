package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Set;

/**
 * 单批次过期 {@code ExecutionLease} 扫描与裁决结果汇总。
 *
 * @param recoveredCount     因仍有 {@code failoverMaxRetries} 额度而被回收至 {@code PENDING} 等待接管的数量
 * @param failedCount        因宕机自愈额度耗尽而进入终态 {@code FAILED} 的数量
 * @param cancelledCount     因已标记 {@code cancel_requested=1} 而直接进入终态 {@code CANCELLED} 的数量
 * @param wakeupWorkerGroups 需通知唤醒拉取的工作组集合
 * @param terminalEvents     进入终态需由引擎旁路发布的领域事件列表
 * @author Ateng
 * @since 2026-12-27
 */
public record LeaseSweepResult(
        int recoveredCount,
        int failedCount,
        int cancelledCount,
        Set<String> wakeupWorkerGroups,
        List<ExecutionEvent> terminalEvents
) {

    public static LeaseSweepResult empty() {
        return new LeaseSweepResult(0, 0, 0, Set.of(), List.of());
    }
}
