package io.github.atengk.job.admin.dto;

/**
 * 人工重跑响应（{@code POST /executions/{id}/rerun}），返回新派生的不可变 {@code JobExecution}。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record RerunExecutionResponse(
        String sourceExecutionId,
        JobExecutionResponse execution
) {
}
