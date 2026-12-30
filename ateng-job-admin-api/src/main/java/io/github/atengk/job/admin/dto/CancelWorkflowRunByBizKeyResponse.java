package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.CancelResult;

/**
 * 按活跃业务幂等键取消 {@code WorkflowRun} 响应体（{@code POST /workflow-runs/cancel-by-biz-key}）。
 *
 * @param tenantId    生效租户隔离域标识
 * @param workflowKey 目标工作流定义键
 * @param bizKey      活跃态业务幂等键
 * @param result      取消结果状态
 * @param operator    操作人标识
 * @author Ateng
 * @since 2026-12-30
 */
public record CancelWorkflowRunByBizKeyResponse(
        String tenantId,
        String workflowKey,
        String bizKey,
        CancelResult result,
        String operator
) {
}
