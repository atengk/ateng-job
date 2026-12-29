package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionRevisionDiffItem;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.util.List;

/**
 * {@code DefinitionRevision} 分页列表摘要响应体（{@code GET /definitions/{key}/revisions}）。
 *
 * @param id                   修订 UUIDv7 主键
 * @param tenantId             租户隔离域标识
 * @param definitionId         所属定义 ID
 * @param definitionKey        定义键
 * @param revisionNo           定义内 1-based 单调版本号
 * @param action               变更动作（{@code CREATE}/{@code UPDATE}/{@code ENABLE}/{@code DISABLE}/{@code ROLLBACK}）
 * @param rollbackFromRevision 回滚源版本号（仅 {@code ROLLBACK} 时非空）
 * @param reason               可选变更原因
 * @param operator             操作人归因
 * @param diff                 结构化字段级变更差异列表
 * @param createdAt            创建 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevisionSummaryResponse(
        String id,
        String tenantId,
        String definitionId,
        String definitionKey,
        long revisionNo,
        DefinitionRevisionAction action,
        Long rollbackFromRevision,
        String reason,
        String operator,
        List<DefinitionRevisionDiffItem> diff,
        long createdAt
) {

    public static DefinitionRevisionSummaryResponse from(DefinitionRevision revision, JobJsonCodec jsonCodec) {
        return new DefinitionRevisionSummaryResponse(
                revision.id(),
                revision.tenantId(),
                revision.definitionId(),
                revision.definitionKey(),
                revision.revisionNo(),
                revision.action(),
                revision.rollbackFromRevision(),
                revision.reason(),
                revision.operator(),
                revision.parseDiff(jsonCodec).changes(),
                revision.createdAt()
        );
    }
}
