package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeOfflineReason;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;

import java.util.ArrayList;
import java.util.List;

/**
 * 集群 {@code WorkerNode} 健康状态、通信模式、运行环境与容量观测响应视图（{@code GET /nodes}）。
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
        long lastHeartbeatAt,
        WorkerNodeOfflineReason offlineReason,
        String runtimeMetadata,
        long serverTimeMs
) {

    public WorkerNodeResponse {
        roles = roles == null ? List.of() : List.copyOf(roles);
        registeredHandlers = registeredHandlers == null ? List.of() : List.copyOf(registeredHandlers);
        transportMode = transportMode != null ? transportMode : WorkerTransportMode.DIRECT_JDBC;
    }

    /**
     * 向后兼容 13 参构造器（缺省 {@code offlineReason = null}、{@code runtimeMetadata = null}、{@code serverTimeMs = 0L}）。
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
            WorkerTransportMode transportMode,
            long startedAt,
            long lastHeartbeatAt
    ) {
        this(
                nodeId, workerGroup, hostName, ipAddress,
                rolesMask, roles, registeredHandlers,
                maxConcurrency, activeCount, status,
                transportMode, startedAt, lastHeartbeatAt,
                null, null, 0L
        );
    }

    /**
     * 向后兼容 12 参构造器（默认 {@link WorkerTransportMode#DIRECT_JDBC}）。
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
                startedAt, lastHeartbeatAt,
                null, null, 0L
        );
    }

    public static WorkerNodeResponse from(WorkerNodeInfo info) {
        return from(info, 0L);
    }

    public static WorkerNodeResponse from(WorkerNodeInfo info, long serverTimeMs) {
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
                info.startedAt(), info.lastHeartbeatAt(),
                info.offlineReason(), info.runtimeMetadata(), serverTimeMs
        );
    }
}
