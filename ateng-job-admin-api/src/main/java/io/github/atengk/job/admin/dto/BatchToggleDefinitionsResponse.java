package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 批量启用或停用 {@code JobDefinition} 的结构化明细响应。
 *
 * @param enabled        本次目标启停状态（{@code true} 启用 / {@code false} 停用）
 * @param total          去重后的目标定义总数
 * @param succeededCount 成功数量
 * @param failedCount    失败数量
 * @param succeededKeys  成功处理的定义键列表
 * @param failed         失败项明细列表（含每项错误码与原因说明）
 * @author Ateng
 * @since 2026-12-28
 */
public record BatchToggleDefinitionsResponse(
        boolean enabled,
        int total,
        int succeededCount,
        int failedCount,
        List<String> succeededKeys,
        List<BatchFailureItem> failed
) {

    public BatchToggleDefinitionsResponse {
        succeededKeys = succeededKeys == null ? List.of() : List.copyOf(succeededKeys);
        failed = failed == null ? List.of() : List.copyOf(failed);
    }

    /**
     * 批量操作单条失败明细。
     *
     * @param definitionKey 目标定义键
     * @param code          结构化错误码（如 {@code NOT_FOUND}、{@code WORKER_GROUP_FORBIDDEN}）
     * @param message       可读中文失败原因
     */
    public record BatchFailureItem(
            String definitionKey,
            String code,
            String message
    ) {
    }
}
