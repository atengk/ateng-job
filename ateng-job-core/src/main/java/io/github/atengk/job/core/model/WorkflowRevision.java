package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.Objects;

/**
 * {@link WorkflowDefinition} 受管配置与拓扑 Append-Only 变更审计版本记录（对应 {@code ateng_job_workflow_revision}）。
 *
 * @param id                   UUIDv7 主键
 * @param tenantId             租户隔离域标识
 * @param workflowId           所属 {@link WorkflowDefinition#id()}
 * @param workflowKey          所属 {@link WorkflowDefinition#workflowKey()}
 * @param revisionNo           工作流内 1-based 单调递增版本号
 * @param action               变更动作类型
 * @param rollbackFromRevision 回滚源版本号（仅 {@link WorkflowRevisionAction#ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因，可为空
 * @param snapshotJson         完整受管配置与拓扑 JSON 快照（对应 {@link WorkflowRevisionSnapshot}）
 * @param diffSummary          结构化字段与拓扑联合 Diff 摘要 JSON（对应 {@link WorkflowRevisionDiff}），可为空
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevision(
        String id,
        String tenantId,
        String workflowId,
        String workflowKey,
        long revisionNo,
        WorkflowRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        String snapshotJson,
        String diffSummary,
        long createdAt
) {

    public WorkflowRevision {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(workflowId, "workflowId 不能为空");
        Objects.requireNonNull(workflowKey, "workflowKey 不能为空");
        if (revisionNo < 1L) {
            throw new IllegalArgumentException("revisionNo 必须 >= 1");
        }
        Objects.requireNonNull(action, "action 不能为空");
        Objects.requireNonNull(snapshotJson, "snapshotJson 不能为空");
    }

    /**
     * 解析 {@code snapshotJson} 为强类型 {@link WorkflowRevisionSnapshot}。
     */
    public WorkflowRevisionSnapshot parseSnapshot(JobJsonCodec jsonCodec) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        return jsonCodec.fromJson(snapshotJson, WorkflowRevisionSnapshot.class);
    }

    /**
     * 解析 {@code diffSummary} 为强类型 {@link WorkflowRevisionDiff}；为空白时返回空差异。
     */
    public WorkflowRevisionDiff parseDiff(JobJsonCodec jsonCodec) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        if (diffSummary == null || diffSummary.isBlank()) {
            return WorkflowRevisionDiff.empty();
        }
        WorkflowRevisionDiff parsed = jsonCodec.fromJson(diffSummary, WorkflowRevisionDiff.class);
        return parsed != null ? parsed : WorkflowRevisionDiff.empty();
    }
}
