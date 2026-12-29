package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;

import java.util.ArrayList;
import java.util.List;

/**
 * 集群 {@code WorkerNode} 健康状态、通信模式与容量观测响应视图（{@code GET /nodes}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record WorkerNodeResponse(
        String nodeId,
        String workerGroup,
        String hostName,
        String ipAddress,
        int rolesMask,
        List<String> roles,
        List<String> registeredHandlers,
        int maxConcurrency,
        int activeCount,
        WorkerNodeStatus status,
        WorkerTransportMode transportMode,
        long startedAt,
        long lastHeartbeatAt
) {

    public WorkerNodeResponse {
        roles = roles == null ? List.of() : List.copyOf(roles);
        registeredHandlers = registeredHandlers == null ? List.of() : List.copyOf(registeredHandlers);
        transportMode = transportMode != null ? transportMode : WorkerTransportMode.DIRECT_JDBC;
    }

    /**
     * 向后兼容构造器（默认 {@link WorkerTransportMode#DIRECT_JDBC}）。
     *
     * @param nodeId             节点唯一标识
     * @param workerGroup        所属工作组
     * @param hostName           主机名
     * @param ipAddress          IP 地址
     * @param rolesMask          三正交角色位掩码
     * @param registeredHandlers 已注册处理器名称列表
     * @param maxConcurrency     最大并发槽位数
     * @param activeCount        当前在途执行数
     * @param status             节点在线/离线状态
     * @param startedAt          节点启动时间戳（毫秒）
     * @param lastHeartbeatAt    最近心跳时间戳（毫秒）
     * @since 2026-12-30
     */
    public WorkerNodeResponse(
            String nodeId,
            String workerGroup,
            String hostName,
            String ipAddress,
            int rolesMask,
            List<String> roles,
            List<String> registeredHandlers,
            int maxConcurrency,
            int activeCount,
            WorkerNodeStatus status,
            long startedAt,
            long lastHeartbeatAt
    ) {
        this(
                nodeId, workerGroup, hostName, ipAddress,
                rolesMask, roles, registeredHandlers,
                maxConcurrency, activeCount, status,
                WorkerTransportMode.DIRECT_JDBC,
                startedAt, lastHeartbeatAt
        );
    }

    public static WorkerNodeResponse from(WorkerNodeInfo info) {
        List<String> roles = new ArrayList<>(3);
        for (NodeRole role : NodeRole.values()) {
            if ((info.rolesMask() & role.bit()) != 0) {
                roles.add(role.name());
            }
        }
        return new WorkerNodeResponse(
                info.nodeId(), info.workerGroup(), info.hostName(), info.ipAddress(),
                info.rolesMask(), List.copyOf(roles), info.registeredHandlers(),
                info.maxConcurrency(), info.activeCount(), info.status(),
                info.transportMode(),
                info.startedAt(), info.lastHeartbeatAt()
        );
    }
}
