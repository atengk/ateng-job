package io.github.atengk.job.core.model;

/**
 * 单轮低冲击 Retention 自动清理结果统计。
 *
 * @param deletedExecutions         删除的超期终态 {@code JobExecution} 行数
 * @param deletedLogs               删除的超期非活跃日志行数
 * @param deletedWorkerNodes        删除的超期离线 {@code WorkerNode} 行数
 * @param deletedDefinitionRevisions 按每定义保留上限裁剪的超额 {@code DefinitionRevision} 行数
 * @param batchesExecuted           实际执行的清理批次数
 * @author Ateng
 * @since 2026-12-27
 */
public record RetentionCleanupResult(
        int deletedExecutions,
        int deletedLogs,
        int deletedWorkerNodes,
        int deletedDefinitionRevisions,
        int batchesExecuted
) {

    /**
     * 向后兼容 4 参构造器（缺省 {@code deletedDefinitionRevisions = 0}）。
     */
    public RetentionCleanupResult(int deletedExecutions,
                                  int deletedLogs,
                                  int deletedWorkerNodes,
                                  int batchesExecuted) {
        this(deletedExecutions, deletedLogs, deletedWorkerNodes, 0, batchesExecuted);
    }

    public static RetentionCleanupResult empty() {
        return new RetentionCleanupResult(0, 0, 0, 0, 0);
    }
}
