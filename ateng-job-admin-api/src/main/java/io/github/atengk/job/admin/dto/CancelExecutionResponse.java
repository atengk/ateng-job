package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.CancelResult;

/**
 * 取消执行实例响应（{@code POST /executions/{id}/cancel}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record CancelExecutionResponse(
        String executionId,
        CancelResult result,
        String cancelledBy
) {
}
