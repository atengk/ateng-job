package io.github.atengk.job.admin.dto;

/**
 * 不可变派生式工作流断点续跑响应体（{@code POST /workflow-runs/{runId}/resume}），
 * 返回新派生的 {@link WorkflowRunResponse}（{@code resumedFromRunId = sourceRunId}）。
 *
 * @param sourceRunId 来源终态 {@code WorkflowRun} 主键 ID
 * @param run         新派生的不可变 {@code WorkflowRun} 快照
 * @author Ateng
 * @since 2026-12-30
 */
public record ResumeWorkflowRunResponse(
        String sourceRunId,
        WorkflowRunResponse run
) {
}
