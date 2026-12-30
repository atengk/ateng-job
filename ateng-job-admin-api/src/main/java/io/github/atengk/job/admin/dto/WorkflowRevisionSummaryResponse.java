package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRevisionDiff;
import io.github.atengk.job.core.spi.JobJsonCodec;

/**
 * {@code WorkflowRevision} 分页列表摘要响应体（{@code GET /workflows/{key}/revisions}），
 * 包含受管配置标量字段与 DAG 拓扑联合 Diff。
 *
 * @param id                   修订 UUIDv7 主键
 * @param tenantId             租户隔离域标识
 * @param workflowId           所属工作流 ID
 * @param workflowKey          工作流业务键
 * @param revisionNo           工作流内 1-based 单调版本号
 * @param action               变更动作（{@code CREATE}/{@code UPDATE}/{@code ENABLE}/{@code DISABLE}/{@code ROLLBACK}）
 * @param rollbackFromRevision 回滚源版本号（仅 {@code ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因
 * @param diff                 结构化字段与 DAG 拓扑联合变更差异
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevisionSummaryResponse(
        String id,
        String tenantId,
        String workflowId,
        String workflowKey,
        long revisionNo,
        WorkflowRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        WorkflowRevisionDiff diff,
        long createdAt
) {

    public static WorkflowRevisionSummaryResponse from(WorkflowRevision revision, JobJsonCodec jsonCodec) {
        return new WorkflowRevisionSummaryResponse(
                revision.id(),
                revision.tenantId(),
                revision.workflowId(),
                revision.workflowKey(),
                revision.revisionNo(),
                revision.action(),
                revision.rollbackFromRevision(),
                revision.reason(),
                revision.operator(),
                revision.parseDiff(jsonCodec),
                revision.createdAt()
        );
    }
}
