package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ExecutionEvent;

import java.util.List;

/**
 * {@code POST /internal/worker/complete} 执行终态结算响应载荷。
 *
 * @param settled          是否成功落盘（含断网重放命中冷表同一 {@code (leaseOwner, attempt, terminalStatus)} 幂等成功）
 * @param idempotentReplay 本次是否为断网重放幂等命中
 * @param followUpEvents   首次结算时同事务判定的衍生旁路事件列表（幂等重放时为空）
 * @param serverNowMs      服务端权威 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record CompleteExecutionResponse(
        boolean settled,
        boolean idempotentReplay,
        List<ExecutionEvent> followUpEvents,
        long serverNowMs
) {
    public CompleteExecutionResponse {
        followUpEvents = followUpEvents == null ? List.of() : List.copyOf(followUpEvents);
    }
}
