package io.github.atengk.job.transport.http.protocol.client;

import io.github.atengk.job.core.model.WorkerNodeInfo;

import java.util.List;

/**
 * {@code /internal/worker/client/*} 集群 {@code WorkerNode} 快照查询 Wire DTO 协议集合。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class ClientNodeProtocol {

    private ClientNodeProtocol() {
    }

    /**
     * 按节点 ID 查询 {@code WorkerNode} 快照请求。
     */
    public record WorkerNodeIdPayload(String nodeId) {
    }

    /**
     * 单节点快照查询响应。
     */
    public record WorkerNodeLookupResponse(boolean found, WorkerNodeInfo node) {
    }

    /**
     * 列出集群节点快照请求（包含非空属性字段以兼容 Jackson {@code FAIL_ON_EMPTY_BEANS}）。
     */
    public record ListWorkerNodesPayload(String workerGroupFilter) {
    }

    /**
     * 节点快照列表响应。
     */
    public record WorkerNodeListResponse(List<WorkerNodeInfo> nodes) {
        public WorkerNodeListResponse {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
        }
    }
}
