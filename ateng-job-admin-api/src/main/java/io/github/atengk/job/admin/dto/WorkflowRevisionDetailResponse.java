package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRevisionDiff;
import io.github.atengk.job.core.model.WorkflowRevisionSnapshot;
import io.github.atengk.job.core.spi.JobJsonCodec;

/**
 * {@code WorkflowRevision} 单版本完整详情响应体（{@code GET /workflows/{key}/revisions/{revisionNo}}），
 * 包含 16 项受管配置与拓扑快照以及字段/DAG 联合 Diff。
 *
 * @param id                   修订 UUIDv7 主键
 * @param tenantId             租户隔离域标识
 * @param workflowId           所属工作流 ID
 * @param workflowKey          工作流业务键
 * @param revisionNo           工作流内 1-based 单调版本号
 * @param action               变更动作
 * @param rollbackFromRevision 回滚源版本号（仅 {@code ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因
 * @param snapshot             完整受管配置与 DAG 拓扑快照
 * @param diff                 结构化字段与 DAG 拓扑联合变更差异
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevisionDetailResponse(
        String id,
        String tenantId,
        String workflowId,
        String workflowKey,
        long revisionNo,
        WorkflowRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        WorkflowRevisionSnapshot snapshot,
        WorkflowRevisionDiff diff,
        long createdAt
) {

    public static WorkflowRevisionDetailResponse from(WorkflowRevision revision, JobJsonCodec jsonCodec) {
        return new WorkflowRevisionDetailResponse(
                revision.id(),
                revision.tenantId(),
                revision.workflowId(),
                revision.workflowKey(),
                revision.revisionNo(),
                revision.action(),
                revision.rollbackFromRevision(),
                revision.reason(),
                revision.operator(),
                revision.parseSnapshot(jsonCodec),
                revision.parseDiff(jsonCodec),
                revision.createdAt()
        );
    }
}
