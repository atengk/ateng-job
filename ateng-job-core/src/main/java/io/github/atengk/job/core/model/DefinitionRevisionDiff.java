package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@link DefinitionRevision} 结构化字段级 Diff 摘要容器，用于持久化至 {@code diff_summary} 列与接口传输。
 *
 * @param changes 发生变化的受管配置字段差异列表（顺序确定，不可变，永不为 {@code null}）
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevisionDiff(
        List<DefinitionRevisionDiffItem> changes
) {

    public DefinitionRevisionDiff {
        changes = changes == null ? List.of() : List.copyOf(changes);
    }

    /**
     * 返回空差异摘要。
     *
     * @return 无变更差异实例
     */
    public static DefinitionRevisionDiff empty() {
        return new DefinitionRevisionDiff(List.of());
    }
}
