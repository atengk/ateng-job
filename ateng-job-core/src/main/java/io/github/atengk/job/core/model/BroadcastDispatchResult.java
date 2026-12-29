package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Set;

/**
 * 单批推进到期 {@code PENDING} 广播父实例（延迟广播到期或排队等待槽位释放）后的调度结果汇总。
 *
 * @param dispatchedCount    本批成功获取定义槽位并完成 1 父 N 子扇出的广播轮次数
 * @param failedCount        本批因 0 在线可执行节点而直转 {@code FAILED (NO_ONLINE_WORKERS)} 的广播轮次数
 * @param wakeupWorkerGroups 需唤醒拉取的工作组集合
 * @param events             需旁路发布的领域事件列表（含 0 节点失败事件与定义级防风暴告警）
 * @author Ateng
 * @since 2026-12-29
 */
public record BroadcastDispatchResult(
        int dispatchedCount,
        int failedCount,
        Set<String> wakeupWorkerGroups,
        List<ExecutionEvent> events
) {

    public BroadcastDispatchResult {
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static BroadcastDispatchResult empty() {
        return new BroadcastDispatchResult(0, 0, Set.of(), List.of());
    }
}
