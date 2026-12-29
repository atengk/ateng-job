package io.github.atengk.job.core.event;

/**
 * 异步旁路事件通道运行态统计快照（不可变对象）。
 *
 * @param enqueuedCount         成功进入有界内存队列的事件总数
 * @param deliveredCount        成功投递至下游的事件总数
 * @param droppedQueueFullCount 因有界队列打满而非阻塞降级丢弃的事件总数
 * @param droppedFilteredCount  因未命中事件类型白名单被过滤的事件总数
 * @param droppedClosedCount    因通道已关闭或停机排空超时丢弃的事件总数
 * @param retryCount            后台派发线程执行退避重试的总次数
 * @param failedCount           投递最终失败放弃的事件总数（含重试耗尽、不可重试及中断）
 * @param currentQueueSize      快照采样瞬间队列中待派发的事件数量
 * @param queueCapacity         有界内存队列容量上限
 * @author Ateng
 * @since 2026-12-29
 */
public record EventDeliveryStats(
        long enqueuedCount,
        long deliveredCount,
        long droppedQueueFullCount,
        long droppedFilteredCount,
        long droppedClosedCount,
        long retryCount,
        long failedCount,
        int currentQueueSize,
        int queueCapacity
) {
}
