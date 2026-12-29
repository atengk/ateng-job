package io.github.atengk.job.admin.dto;

/**
 * 一键追加式回滚 {@code JobDefinition} 响应体，同时返回生效后的最新定义快照与新追加的 {@code ROLLBACK} 修订详情。
 *
 * @param rollbackFromRevision 被回滚的目标历史修订版本号
 * @param definition           回滚生效后的最新 {@code JobDefinition}
 * @param revision             本次回滚在审计链末尾新追加的 {@code ROLLBACK} 修订详情
 * @author Ateng
 * @since 2026-12-29
 */
public record RollbackDefinitionResponse(
        long rollbackFromRevision,
        JobDefinitionResponse definition,
        DefinitionRevisionDetailResponse revision
) {
}
