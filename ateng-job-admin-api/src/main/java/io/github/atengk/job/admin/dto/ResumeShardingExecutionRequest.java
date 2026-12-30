package io.github.atengk.job.admin.dto;

/**
 * 动态切片不可变「续跑失败分片」请求体（{@code POST /executions/{id}/resume-failed-shards}）。
 *
 * @param delayMs     可选相对延迟毫秒数（与 {@code scheduledAt} 互斥）
 * @param scheduledAt 可选计划触发 UTC 毫秒时间戳（与 {@code delayMs} 互斥）
 * @param bizKey      可选新父执行实例业务幂等键
 * @author Ateng
 * @since 2026-12-30
 */
public record ResumeShardingExecutionRequest(
        Long delayMs,
        Long scheduledAt,
        String bizKey
) {
}
