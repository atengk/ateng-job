package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Set;

/**
 * 单批推进到期 {@code PENDING} 动态切片父汇总实例（延迟触发到期或排队等待槽位释放）后的调度结果汇总。
 *
 * @param dispatchedCount    本批成功获取定义槽位并派发 {@code SHARD_MAP} 的动态切片父实例数量
 * @param wakeupWorkerGroups 需唤醒拉取的工作组集合
 * @param events             需旁路发布的领域事件列表
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardingDispatchResult(
        int dispatchedCount,
        Set<String> wakeupWorkerGroups,
        List<ExecutionEvent> events
) {

    public ShardingDispatchResult {
        wakeupWorkerGroups = wakeupWorkerGroups == null ? Set.of() : Set.copyOf(wakeupWorkerGroups);
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static ShardingDispatchResult empty() {
        return new ShardingDispatchResult(0, Set.of(), List.of());
    }
}
