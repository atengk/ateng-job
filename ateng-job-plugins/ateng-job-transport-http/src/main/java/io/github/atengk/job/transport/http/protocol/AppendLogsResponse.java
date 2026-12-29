package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/logs} 批量日志上报响应载荷。
 *
 * @param acceptedCount 服务端受理写入（含幂等去重）的日志条数
 * @author Ateng
 * @since 2026-12-29
 */
public record AppendLogsResponse(
        int acceptedCount
) {
}
