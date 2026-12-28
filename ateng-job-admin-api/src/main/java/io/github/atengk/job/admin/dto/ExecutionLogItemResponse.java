package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;

/**
 * 单条结构化执行日志输出视图（同时用于游标分页接口与 SSE {@code event: log} 帧负载）。
 *
 * @param attempt 1-based 执行尝试序号
 * @param seq     同一尝试内单调递增行序号（1-based）
 * @param ts      日志产生 UTC 毫秒时间戳
 * @param level   日志级别
 * @param message 日志正文
 * @author Ateng
 * @since 2026-12-28
 */
public record ExecutionLogItemResponse(
        int attempt,
        long seq,
        long ts,
        LogLevel level,
        String message
) {

    public static ExecutionLogItemResponse from(ExecutionLogEntry entry) {
        return new ExecutionLogItemResponse(
                entry.attempt(),
                entry.seq(),
                entry.loggedAt(),
                entry.level(),
                entry.message() == null ? "" : entry.message()
        );
    }
}
