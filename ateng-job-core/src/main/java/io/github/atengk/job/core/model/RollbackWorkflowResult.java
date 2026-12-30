package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@link WorkflowDefinition} 追加式历史版本回滚结果。
 *
 * @param workflow 回滚写回后的最新持久化 {@link WorkflowDefinition} 快照
 * @param revision 本次回滚新追加的 {@link WorkflowRevision}（{@code action = ROLLBACK}，携带 {@code rollbackFromRevision}）
 * @author Ateng
 * @since 2026-12-30
 */
public record RollbackWorkflowResult(
        WorkflowDefinition workflow,
        WorkflowRevision revision
) {

    public RollbackWorkflowResult {
        Objects.requireNonNull(workflow, "workflow 不能为空");
        Objects.requireNonNull(revision, "revision 不能为空");
    }
}
