package io.github.atengk.job.core.model;

/**
 * 工作节点经 {@code ExecutionTransport.complete} 上报的终态结算指令。
 *
 * <p>携带 {@code leaseOwner} 与 {@code attempt} 作为 Fencing 护栏，防止失权僵尸节点覆写已被接管的执行实例。</p>
 *
 * @param executionId    执行实例 ID
 * @param leaseOwner     当前持有租约的节点 ID
 * @param attempt        本次尝试序号
 * @param terminalStatus 目标终态，必须满足 {@link JobExecutionStatus#isTerminal()}
 * @param finishedAt     终态 UTC 毫秒时间戳
 * @param resultSummary  成功结果摘要，可为空
 * @param errorCode      失败错误码，可为空
 * @param errorMessage   失败简短信息，可为空
 * @param errorStack     失败异常堆栈，可为空
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionCompletion(
        String executionId,
        String leaseOwner,
        int attempt,
        JobExecutionStatus terminalStatus,
        long finishedAt,
        String resultSummary,
        String errorCode,
        String errorMessage,
        String errorStack
) {

    public ExecutionCompletion {
        if (terminalStatus == null || !terminalStatus.isTerminal()) {
            throw new IllegalArgumentException("ExecutionCompletion.terminalStatus 必须为终态: " + terminalStatus);
        }
    }
}
