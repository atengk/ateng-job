package io.github.atengk.job.admin.dto;

/**
 * 按活跃业务幂等键取消 {@code WorkflowRun} 请求体（{@code POST /workflow-runs/cancel-by-biz-key}）。
 *
 * @param workflowKey 目标工作流定义键（必填）
 * @param bizKey      活跃态业务幂等键（必填）
 * @author Ateng
 * @since 2026-12-30
 */
public record CancelWorkflowRunByBizKeyRequest(
        String workflowKey,
        String bizKey
) {
}
