package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * 集群 {@code WorkerNode} 健康状态与容量观测响应视图（{@code GET /nodes}）。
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
        long startedAt,
        long lastHeartbeatAt
) {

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
                info.startedAt(), info.lastHeartbeatAt()
        );
    }
}
