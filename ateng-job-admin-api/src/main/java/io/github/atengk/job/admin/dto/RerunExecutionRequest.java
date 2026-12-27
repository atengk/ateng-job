package io.github.atengk.job.admin.dto;

/**
 * 人工重跑请求体（{@code POST /executions/{id}/rerun}）。
 *
 * @param params      可选覆盖参数（为空时严格沿用原执行实例的 {@code paramsSnapshot}）
 * @param delayMs     可选延迟毫秒数
 * @param scheduledAt 可选计划触发 UTC 毫秒时间戳
 * @param bizKey      可选新执行实例业务幂等键
 * @author Ateng
 * @since 2026-12-27
 */
public record RerunExecutionRequest(
        Object params,
        Long delayMs,
        Long scheduledAt,
        String bizKey
) {
}
