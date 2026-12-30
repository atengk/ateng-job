package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.WorkflowRunCleanupBatch;

/**
 * 低冲击小批量 Retention 过期数据清理存储接口。
 *
 * <p>实现方必须在 SQL 层二次限定终态/离线/非活跃条件，严禁误删活跃 {@code PENDING}/{@code RUNNING} 记录。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface RetentionStore {

    /**
     * 单批删除进入终态时间严格早于 {@code finishedBeforeMs} 的 {@code JobExecution} 记录。
     *
     * @param finishedBeforeMs 终态时间截止点（UTC 毫秒）
     * @param batchSize        单批删除上限
     * @return 实际删除行数
     */
    int deleteExpiredTerminalExecutions(long finishedBeforeMs, int batchSize);

    /**
     * 单批删除记录时间严格早于 {@code loggedBeforeMs} 且不归属活跃热表任务的日志记录。
     *
     * @param loggedBeforeMs 日志时间截止点（UTC 毫秒）
     * @param batchSize      单批删除上限
     * @return 实际删除行数
     */
    int deleteExpiredLogs(long loggedBeforeMs, int batchSize);

    /**
     * 单批删除状态为 {@code OFFLINE} 且最后心跳严格早于 {@code lastHeartbeatBeforeMs} 的节点记录。
     *
     * @param lastHeartbeatBeforeMs 最后心跳时间截止点（UTC 毫秒）
     * @param batchSize             单批删除上限
     * @return 实际删除行数
     */
    int deleteExpiredOfflineWorkerNodes(long lastHeartbeatBeforeMs, int batchSize);

    /**
     * 按单个定义保留最新 {@code maxRevisionsPerDefinition} 条修订的策略，小批量优先裁剪最旧超额
     * {@code DefinitionRevision} 审计记录。
     *
     * @param maxRevisionsPerDefinition 单个定义保留的最新版本条数上限（{@code <= 0} 时不删除）
     * @param batchSize                 单批删除上限（{@code <= 0} 时不删除）
     * @return 实际删除行数
     */
    default int deleteExcessDefinitionRevisions(int maxRevisionsPerDefinition, int batchSize) {
        return 0;
    }

    /**
     * 单批删除进入终态时间严格早于 {@code finishedBeforeMs} 的 {@code WorkflowRun} 及其关联 {@code WorkflowNodeRun}；
     * 严禁误删处于 {@code PENDING}/{@code RUNNING} 的活跃工作流运行实例。
     *
     * @param finishedBeforeMs 终态时间截止点（UTC 毫秒）
     * @param batchSize        单批删除的 {@code WorkflowRun} 上限（{@code <= 0} 时不删除）
     * @return 本批删除的运行实例与节点行数统计
     */
    default WorkflowRunCleanupBatch deleteExpiredTerminalWorkflowRuns(long finishedBeforeMs, int batchSize) {
        return WorkflowRunCleanupBatch.empty();
    }

    /**
     * 按单个工作流保留最新 {@code maxRevisionsPerWorkflow} 条修订的策略，小批量优先裁剪最旧超额
     * {@code WorkflowRevision} 审计记录。
     *
     * @param maxRevisionsPerWorkflow 单个工作流保留的最新版本条数上限（{@code <= 0} 时不删除）
     * @param batchSize               单批删除上限（{@code <= 0} 时不删除）
     * @return 实际删除行数
     */
    default int deleteExcessWorkflowRevisions(int maxRevisionsPerWorkflow, int batchSize) {
        return 0;
    }

    /**
     * 返回无副作用的空清理实现（供纯内存接缝测试与默认配置使用）。
     *
     * @return 空操作存储实现
     */
    static RetentionStore noop() {
        return new RetentionStore() {
            @Override
            public int deleteExpiredTerminalExecutions(long finishedBeforeMs, int batchSize) {
                return 0;
            }

            @Override
            public int deleteExpiredLogs(long loggedBeforeMs, int batchSize) {
                return 0;
            }

            @Override
            public int deleteExpiredOfflineWorkerNodes(long lastHeartbeatBeforeMs, int batchSize) {
                return 0;
            }
        };
    }
}
