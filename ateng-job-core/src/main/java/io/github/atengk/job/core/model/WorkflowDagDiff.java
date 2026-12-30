package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@link WorkflowDag} 拓扑级结构差异摘要，精确记录增删改节点与增删有向边。
 *
 * @param addedNodes    新增的节点 ID 列表
 * @param removedNodes  删除的节点 ID 列表
 * @param modifiedNodes 属性发生变化的既有节点 ID 列表
 * @param addedEdges    新增的有向边列表（格式 {@code from->to}）
 * @param removedEdges  删除的有向边列表（格式 {@code from->to}）
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDagDiff(
        List<String> addedNodes,
        List<String> removedNodes,
        List<String> modifiedNodes,
        List<String> addedEdges,
        List<String> removedEdges
) {

    public WorkflowDagDiff {
        addedNodes = addedNodes == null ? List.of() : List.copyOf(addedNodes);
        removedNodes = removedNodes == null ? List.of() : List.copyOf(removedNodes);
        modifiedNodes = modifiedNodes == null ? List.of() : List.copyOf(modifiedNodes);
        addedEdges = addedEdges == null ? List.of() : List.copyOf(addedEdges);
        removedEdges = removedEdges == null ? List.of() : List.copyOf(removedEdges);
    }

    /**
     * 返回空拓扑差异实例。
     */
    public static WorkflowDagDiff empty() {
        return new WorkflowDagDiff(List.of(), List.of(), List.of(), List.of(), List.of());
    }

    /**
     * 判断本次变更是否无任何拓扑增删改。
     */
    public boolean isEmpty() {
        return addedNodes.isEmpty()
                && removedNodes.isEmpty()
                && modifiedNodes.isEmpty()
                && addedEdges.isEmpty()
                && removedEdges.isEmpty();
    }
}
