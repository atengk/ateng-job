package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.JobExecutionStatus;

/**
 * {@code POST /internal/worker/complete} 执行终态结算请求载荷。
 *
 * <p>服务端忽略任何客户端本地结束时间，严格以 {@code DatabaseSyncedClock} 落盘 {@code finished_at}。</p>
 *
 * @param executionId    执行实例 ID
 * @param workerGroup    执行所属工作组
 * @param leaseOwner     持有租约的节点 ID
 * @param attempt        1-based 当前尝试序号
 * @param terminalStatus 目标终态
 * @param resultSummary  成功结果摘要，可为空
 * @param errorCode      失败错误码，可为空
 * @param errorMessage   失败简短信息，可为空
 * @param errorStack     失败异常堆栈，可为空
 * @author Ateng
 * @since 2026-12-29
 */
public record CompleteExecutionPayload(
        String executionId,
        String workerGroup,
        String leaseOwner,
        int attempt,
        JobExecutionStatus terminalStatus,
        String resultSummary,
        String errorCode,
        String errorMessage,
        String errorStack
) {
}
