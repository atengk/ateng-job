package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@link DefinitionRevision} 单字段变更差异条目。
 *
 * @param field  受管配置字段名（与 {@link DefinitionRevisionSnapshot} 驼峰属性名一致）
 * @param before 变更前文本表示；{@code CREATE} 或原值为空时为 {@code null}
 * @param after  变更后文本表示；清空为空值时为 {@code null}
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevisionDiffItem(
        String field,
        String before,
        String after
) {

    public DefinitionRevisionDiffItem {
        Objects.requireNonNull(field, "field 不能为空");
    }
}
