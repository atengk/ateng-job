package io.github.atengk.job.core.model;

/**
 * 结构化执行日志条目，对应 {@code ateng_job_execution_log} 复合主键 {@code (execution_id, attempt, seq)}。
 *
 * @param executionId 所属执行实例 ID
 * @param attempt     1-based 尝试序号
 * @param seq         同一尝试内单调递增序号（1-based）
 * @param tenantId    租户隔离域标识
 * @param level       日志级别
 * @param loggedAt    日志产生 UTC 毫秒时间戳
 * @param message     日志正文
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionLogEntry(
        String executionId,
        int attempt,
        long seq,
        String tenantId,
        LogLevel level,
        long loggedAt,
        String message
) {
}
