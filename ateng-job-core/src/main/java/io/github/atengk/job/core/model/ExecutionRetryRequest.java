package io.github.atengk.job.core.model;

/**
 * 工作节点经 {@code ExecutionTransport.retry} 提交的业务退避重试请求。
 *
 * <p>复用同一条 {@code JobExecution} 并携带 {@code (leaseOwner, attempt)} Fencing 护栏；
 * 仅当当前热表仍由本节点持有且尝试序号匹配时才将状态回拨为 {@code PENDING} 并递增 {@code attempt}。</p>
 *
 * @param executionId     执行实例 ID
 * @param leaseOwner      当前持有租约的节点 ID
 * @param attempt         本次失败的 1-based 尝试序号（服务端原子递增至 {@code attempt + 1}）
 * @param nextScheduledAt 下一次重试计划触发 UTC 毫秒时间戳
 * @param failedAt        本次失败发生 UTC 毫秒时间戳
 * @param errorCode       本次失败错误码，可为空
 * @param errorMessage    本次失败简短信息，可为空
 * @param errorStack      本次失败堆栈，可为空
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionRetryRequest(
        String executionId,
        String leaseOwner,
        int attempt,
        long nextScheduledAt,
        long failedAt,
        String errorCode,
        String errorMessage,
        String errorStack
) {
}
