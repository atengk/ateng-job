package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.CancelResult;

/**
 * 人工中止单次 {@code WorkflowRun} 响应体（{@code POST /workflow-runs/{runId}/cancel}）。
 *
 * @param runId    目标运行实例 ID
 * @param result   取消结果状态（{@code CANCELLED_IMMEDIATELY} / {@code CANCEL_REQUESTED} / {@code NOT_FOUND}）
 * @param operator 操作人标识
 * @author Ateng
 * @since 2026-12-30
 */
public record CancelWorkflowRunResponse(
        String runId,
        CancelResult result,
        String operator
) {
}
