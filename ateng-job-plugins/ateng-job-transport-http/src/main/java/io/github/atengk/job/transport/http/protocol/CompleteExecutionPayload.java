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
 * @param outputJson     成功时的受控结构化 JSON 输出（默认上限 64 KiB），可为空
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
        String errorStack,
        String outputJson
) {

    /**
     * 向后兼容 9 参构造器（缺省 {@code outputJson = null}）。
     */
    public CompleteExecutionPayload(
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
        this(executionId, workerGroup, leaseOwner, attempt, terminalStatus,
                resultSummary, errorCode, errorMessage, errorStack, null);
    }
}
