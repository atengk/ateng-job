package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@code WorkerNode} 心跳存活登记载荷，对应 {@code ateng_job_worker_node}。
 *
 * @param nodeId             节点唯一标识
 * @param workerGroup        所属工作组
 * @param hostName           主机名，可为空
 * @param ipAddress          IP 地址，可为空
 * @param rolesMask          三正交角色位掩码
 * @param registeredHandlers 本节点已注册的 {@code JobHandler} 名称列表
 * @param maxConcurrency     节点级并发执行槽位上限
 * @param activeCount        当前在途执行数
 * @param startedAt          节点启动 UTC 毫秒时间戳
 * @param lastHeartbeatAt    本次心跳 UTC 毫秒时间戳
 * @param transportMode      节点通信接入模式（默认 {@link WorkerTransportMode#DIRECT_JDBC}）
 * @author Ateng
 * @since 2026-12-27
 */
public record WorkerNodeHeartbeat(
        String nodeId,
        String workerGroup,
        String hostName,
        String ipAddress,
        int rolesMask,
        List<String> registeredHandlers,
        int maxConcurrency,
        int activeCount,
        long startedAt,
        long lastHeartbeatAt,
        WorkerTransportMode transportMode
) {

    public WorkerNodeHeartbeat {
        transportMode = transportMode != null ? transportMode : WorkerTransportMode.DIRECT_JDBC;
    }

    /**
     * 向后兼容构造器（默认 {@link WorkerTransportMode#DIRECT_JDBC}）。
     */
    public WorkerNodeHeartbeat(
            String nodeId,
            String workerGroup,
            String hostName,
            String ipAddress,
            int rolesMask,
            List<String> registeredHandlers,
            int maxConcurrency,
            int activeCount,
            long startedAt,
            long lastHeartbeatAt
    ) {
        this(
                nodeId, workerGroup, hostName, ipAddress, rolesMask,
                registeredHandlers, maxConcurrency, activeCount,
                startedAt, lastHeartbeatAt,
                WorkerTransportMode.DIRECT_JDBC
        );
    }
}
