package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@code ateng_job_worker_node} 持久化节点存活快照。
 *
 * @param nodeId             节点唯一标识
 * @param workerGroup        所属工作组
 * @param hostName           主机名，可为空
 * @param ipAddress          IP 地址，可为空
 * @param rolesMask          三正交角色位掩码
 * @param registeredHandlers 本节点已注册的 {@code JobHandler} 名称列表
 * @param maxConcurrency     节点级并发槽位上限
 * @param activeCount        最近一次心跳上报的在途执行数
 * @param status             节点当前在线/离线状态
 * @param startedAt          节点启动 UTC 毫秒时间戳
 * @param lastHeartbeatAt    最后心跳 UTC 毫秒时间戳
 * @param transportMode      节点通信接入模式（默认 {@link WorkerTransportMode#DIRECT_JDBC}）
 * @author Ateng
 * @since 2026-12-27
 */
public record WorkerNodeInfo(
        String nodeId,
        String workerGroup,
        String hostName,
        String ipAddress,
        int rolesMask,
        List<String> registeredHandlers,
        int maxConcurrency,
        int activeCount,
        WorkerNodeStatus status,
        long startedAt,
        long lastHeartbeatAt,
        WorkerTransportMode transportMode
) {

    public WorkerNodeInfo {
        transportMode = transportMode != null ? transportMode : WorkerTransportMode.DIRECT_JDBC;
    }

    /**
     * 向后兼容构造器（默认 {@link WorkerTransportMode#DIRECT_JDBC}）。
     */
    public WorkerNodeInfo(
            String nodeId,
            String workerGroup,
            String hostName,
            String ipAddress,
            int rolesMask,
            List<String> registeredHandlers,
            int maxConcurrency,
            int activeCount,
            WorkerNodeStatus status,
            long startedAt,
            long lastHeartbeatAt
    ) {
        this(
                nodeId, workerGroup, hostName, ipAddress, rolesMask,
                registeredHandlers, maxConcurrency, activeCount, status,
                startedAt, lastHeartbeatAt,
                WorkerTransportMode.DIRECT_JDBC
        );
    }
}
