package io.github.atengk.job.admin.dto;

/**
 * 一键追加式回滚 {@code WorkflowDefinition} 响应体，返回生效后的最新工作流与末尾追加的 {@code ROLLBACK} 修订详情。
 *
 * @param rollbackFromRevision 被回滚的目标历史修订版本号
 * @param workflow             回滚生效后的最新 {@link WorkflowDefinitionResponse}
 * @param revision             本次回滚新追加的 {@code ROLLBACK} 修订详情
 * @author Ateng
 * @since 2026-12-30
 */
public record RollbackWorkflowResponse(
        long rollbackFromRevision,
        WorkflowDefinitionResponse workflow,
        WorkflowRevisionDetailResponse revision
) {
}
