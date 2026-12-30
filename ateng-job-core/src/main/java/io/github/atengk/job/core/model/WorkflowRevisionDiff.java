package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@link WorkflowRevision} 的结构化字段与 DAG 拓扑联合 Diff 摘要。
 *
 * @param changes 受管标量/配置字段级差异项列表
 * @param dagDiff 节点与有向边级别的拓扑差异摘要
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevisionDiff(
        List<DefinitionRevisionDiffItem> changes,
        WorkflowDagDiff dagDiff
) {

    public WorkflowRevisionDiff {
        changes = changes == null ? List.of() : List.copyOf(changes);
        dagDiff = dagDiff != null ? dagDiff : WorkflowDagDiff.empty();
    }

    /**
     * 返回空变更差异。
     */
    public static WorkflowRevisionDiff empty() {
        return new WorkflowRevisionDiff(List.of(), WorkflowDagDiff.empty());
    }

    /**
     * 判断字段与拓扑均无任何变更。
     */
    public boolean isEmpty() {
        return changes.isEmpty() && dagDiff.isEmpty();
    }
}
