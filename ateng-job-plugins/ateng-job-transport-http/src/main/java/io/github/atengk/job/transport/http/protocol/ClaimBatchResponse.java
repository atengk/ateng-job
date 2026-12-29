package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ClaimedExecution;

import java.util.List;

/**
 * {@code POST /internal/worker/claim} 批量认领响应载荷。
 *
 * @param executions  成功获得租约的执行实例列表（超时无任务时为空列表）
 * @param serverNowMs 服务端权威 {@code DatabaseSyncedClock} UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record ClaimBatchResponse(
        List<ClaimedExecution> executions,
        long serverNowMs
) {
    public ClaimBatchResponse {
        executions = executions == null ? List.of() : List.copyOf(executions);
    }

    public static ClaimBatchResponse empty(long serverNowMs) {
        return new ClaimBatchResponse(List.of(), serverNowMs);
    }
}
