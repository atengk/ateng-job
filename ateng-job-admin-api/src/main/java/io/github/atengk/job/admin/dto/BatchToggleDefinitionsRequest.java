package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 批量启用或停用 {@code JobDefinition} 的请求载荷。
 *
 * @param definitionKeys 待操作定义键列表（非空，单次最多 100 项）
 * @author Ateng
 * @since 2026-12-28
 */
public record BatchToggleDefinitionsRequest(
        List<String> definitionKeys
) {
}
