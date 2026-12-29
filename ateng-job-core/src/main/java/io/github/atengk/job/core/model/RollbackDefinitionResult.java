package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@link JobDefinition} 追加式回滚操作结果，同时返回生效后的最新定义快照与新追加的 {@code ROLLBACK} 修订记录。
 *
 * @param definition 回滚生效后的最新 {@link JobDefinition}
 * @param revision   本次回滚追加生成的 {@link DefinitionRevision}（{@code action = ROLLBACK}）
 * @author Ateng
 * @since 2026-12-29
 */
public record RollbackDefinitionResult(
        JobDefinition definition,
        DefinitionRevision revision
) {

    public RollbackDefinitionResult {
        Objects.requireNonNull(definition, "definition 不能为空");
        Objects.requireNonNull(revision, "revision 不能为空");
    }
}
