package io.github.atengk.job.core.model;

/**
 * 单批清理超期终态 {@link WorkflowRun} 及其关联 {@link WorkflowNodeRun} 的删除统计结果。
 *
 * @param deletedRuns     本批实际删除的终态 {@code WorkflowRun} 行数
 * @param deletedNodeRuns 本批随主记录同步删除的 {@code WorkflowNodeRun} 行数
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRunCleanupBatch(
        int deletedRuns,
        int deletedNodeRuns
) {

    public static WorkflowRunCleanupBatch empty() {
        return new WorkflowRunCleanupBatch(0, 0);
    }
}
