package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.Objects;

/**
 * 待与 {@link WorkflowDefinition} 写操作在同一数据库事务内原子追加的 {@link WorkflowRevision} 草稿载体。
 *
 * @param id                   UUIDv7 主键
 * @param action               变更动作类型
 * @param rollbackFromRevision 回滚源版本号（仅 {@link WorkflowRevisionAction#ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因，可为空
 * @param snapshotJson         完整受管配置与拓扑 JSON 快照
 * @param diffSummary          结构化字段与拓扑联合 Diff 摘要 JSON
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevisionDraft(
        String id,
        WorkflowRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        String snapshotJson,
        String diffSummary,
        long createdAt
) {

    public WorkflowRevisionDraft {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(action, "action 不能为空");
        Objects.requireNonNull(snapshotJson, "snapshotJson 不能为空");
    }

    /**
     * 基于变更前后 {@link WorkflowDefinition} 构建含字段与拓扑联合 Diff 的修订草稿。
     */
    public static WorkflowRevisionDraft of(String id,
                                           WorkflowRevisionAction action,
                                           Long rollbackFromRevision,
                                           String reason,
                                           String operator,
                                           WorkflowDefinition before,
                                           WorkflowDefinition after,
                                           long createdAt,
                                           JobJsonCodec jsonCodec) {
        Objects.requireNonNull(after, "after 工作流定义不能为空");
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        WorkflowRevisionSnapshot beforeSnap = before == null ? null : WorkflowRevisionSnapshot.from(before);
        WorkflowRevisionSnapshot afterSnap = WorkflowRevisionSnapshot.from(after);
        WorkflowRevisionDiff diff = WorkflowRevisionSnapshot.diff(beforeSnap, afterSnap, jsonCodec);
        return new WorkflowRevisionDraft(
                id,
                action,
                rollbackFromRevision,
                JobInputValidator.validateOptionalWithinLength(
                        reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH),
                JobInputValidator.validateOptionalWithinLength(
                        operator, "operator", JobInputValidator.MAX_ACTOR_LENGTH),
                jsonCodec.toJson(afterSnap),
                jsonCodec.toJson(diff),
                createdAt
        );
    }

    /**
     * 结合目标工作流与分配好的 {@code revisionNo} 物化为完整 {@link WorkflowRevision}。
     */
    public WorkflowRevision materialize(String tenantId,
                                        String workflowId,
                                        String workflowKey,
                                        long revisionNo) {
        return new WorkflowRevision(
                id,
                tenantId,
                workflowId,
                workflowKey,
                revisionNo,
                action,
                rollbackFromRevision,
                reason,
                operator,
                snapshotJson,
                diffSummary,
                createdAt
        );
    }
}
