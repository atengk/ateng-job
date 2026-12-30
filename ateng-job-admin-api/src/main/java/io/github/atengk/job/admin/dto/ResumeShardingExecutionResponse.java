package io.github.atengk.job.admin.dto;

/**
 * 动态切片不可变「续跑失败分片」响应（{@code POST /executions/{id}/resume-failed-shards}），
 * 返回新派生的不可变父汇总 {@code JobExecution}（{@code resumedFromExecutionId = sourceExecutionId}）。
 *
 * @param sourceExecutionId 原终态动态切片父执行 ID
 * @param execution         新派生的不可变父汇总执行快照
 * @author Ateng
 * @since 2026-12-30
 */
public record ResumeShardingExecutionResponse(
        String sourceExecutionId,
        JobExecutionResponse execution
) {
}
