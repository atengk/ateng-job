package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/retry} 业务异常退避重试请求载荷。
 *
 * <p>仅传递相对退避时长 {@code retryDelayMs}，由服务端按 {@code serverNowMs + retryDelayMs} 计算下次触发时间。</p>
 *
 * @param executionId  执行实例 ID
 * @param workerGroup  执行所属工作组
 * @param leaseOwner   当前持有租约的节点 ID
 * @param attempt      本次失败的 1-based 尝试序号
 * @param retryDelayMs 期望退避延迟毫秒数（{@code >= 0}）
 * @param errorCode    失败错误码，可为空
 * @param errorMessage 失败简短原因，可为空
 * @param errorStack   失败异常堆栈，可为空
 * @author Ateng
 * @since 2026-12-29
 */
public record RetryExecutionPayload(
        String executionId,
        String workerGroup,
        String leaseOwner,
        int attempt,
        long retryDelayMs,
        String errorCode,
        String errorMessage,
        String errorStack
) {
}
