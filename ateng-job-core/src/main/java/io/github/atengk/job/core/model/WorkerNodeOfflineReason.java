package io.github.atengk.job.core.model;

/**
 * {@code WorkerNode} 进入 {@link WorkerNodeStatus#OFFLINE} 状态的归因枚举。
 *
 * @author Ateng
 * @since 2027-01-02
 */
public enum WorkerNodeOfflineReason {

    /**
     * 节点在优雅停机阶段主动调用注销接口下线。
     */
    GRACEFUL_SHUTDOWN,

    /**
     * 节点在阈值窗口内未续报心跳，由调度器巡检判定超时离线。
     */
    HEARTBEAT_TIMEOUT
}
