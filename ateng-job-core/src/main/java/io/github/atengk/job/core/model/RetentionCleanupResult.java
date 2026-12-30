package io.github.atengk.job.core.model;

/**
 * 单轮低冲击 Retention 自动清理结果统计。
 *
 * @param deletedExecutions          删除的超期终态 {@code JobExecution} 行数
 * @param deletedLogs                删除的超期非活跃日志行数
 * @param deletedWorkerNodes         删除的超期离线 {@code WorkerNode} 行数
 * @param deletedDefinitionRevisions 按每定义保留上限裁剪的超额 {@code DefinitionRevision} 行数
 * @param deletedWorkflowRuns        删除的超期终态 {@code WorkflowRun} 行数
 * @param deletedWorkflowNodeRuns    随超期终态 {@code WorkflowRun} 同步删除的 {@code WorkflowNodeRun} 行数
 * @param deletedWorkflowRevisions   按每工作流保留上限裁剪的超额 {@code WorkflowRevision} 行数
 * @param batchesExecuted            实际执行的清理批次数
 * @author Ateng
 * @since 2026-12-27
 */
public record RetentionCleanupResult(
        int deletedExecutions,
        int deletedLogs,
        int deletedWorkerNodes,
        int deletedDefinitionRevisions,
        int deletedWorkflowRuns,
        int deletedWorkflowNodeRuns,
        int deletedWorkflowRevisions,
        int batchesExecuted
) {

    /**
     * 向后兼容 M2 5 参构造器（缺省工作流清理计数均为 {@code 0}）。
     */
    public RetentionCleanupResult(int deletedExecutions,
                                  int deletedLogs,
                                  int deletedWorkerNodes,
                                  int deletedDefinitionRevisions,
                                  int batchesExecuted) {
        this(deletedExecutions, deletedLogs, deletedWorkerNodes, deletedDefinitionRevisions,
                0, 0, 0, batchesExecuted);
    }

    /**
     * 向后兼容 M1 4 参构造器（缺省修订与工作流清理计数均为 {@code 0}）。
     */
    public RetentionCleanupResult(int deletedExecutions,
                                  int deletedLogs,
                                  int deletedWorkerNodes,
                                  int batchesExecuted) {
        this(deletedExecutions, deletedLogs, deletedWorkerNodes, 0, 0, 0, 0, batchesExecuted);
    }

    public static RetentionCleanupResult empty() {
        return new RetentionCleanupResult(0, 0, 0, 0, 0, 0, 0, 0);
    }
}
