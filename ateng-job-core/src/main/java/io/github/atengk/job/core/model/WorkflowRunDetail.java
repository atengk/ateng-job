package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link WorkflowRun} 全景详情快照，聚合运行实例主记录与全量 {@link WorkflowNodeRun} 节点状态列表。
 *
 * @param run   工作流运行实例主快照
 * @param nodes 全量节点运行快照列表
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRunDetail(
        WorkflowRun run,
        List<WorkflowNodeRun> nodes
) {

    public WorkflowRunDetail {
        Objects.requireNonNull(run, "run 不能为空");
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }

    /**
     * 按逻辑节点 ID 查找对应节点运行快照。
     */
    public Optional<WorkflowNodeRun> findNode(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            return Optional.empty();
        }
        for (WorkflowNodeRun node : nodes) {
            if (nodeId.equals(node.nodeId())) {
                return Optional.of(node);
            }
        }
        return Optional.empty();
    }
}
