package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/retry} 退避重试回拨响应载荷。
 *
 * @param rescheduled      是否成功回拨为 {@code PENDING}（含同 {@code Idempotency-Key} 断网重放幂等命中）
 * @param idempotentReplay 本次是否为幂等重放命中
 * @param serverNowMs      服务端权威 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record RetryExecutionResponse(
        boolean rescheduled,
        boolean idempotentReplay,
        long serverNowMs
) {
}
