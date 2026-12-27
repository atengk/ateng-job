package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@code ExecutionTransport.completeWithEvents} 终态结算结果，携带同事务判定的告警/恢复旁路事件。
 *
 * @param settled        是否实际通过 Fencing 校验并完成终态落盘
 * @param followUpEvents 需由引擎在提交后旁路发布的衍生事件（如 {@code ALERT_TRIGGERED} / {@code ALERT_RECOVERED}）
 * @author Ateng
 * @since 2026-12-27
 */
public record CompleteResult(
        boolean settled,
        List<ExecutionEvent> followUpEvents
) {

    public CompleteResult {
        followUpEvents = followUpEvents == null ? List.of() : List.copyOf(followUpEvents);
    }

    public static CompleteResult notSettled() {
        return new CompleteResult(false, List.of());
    }

    public static CompleteResult accepted() {
        return new CompleteResult(true, List.of());
    }

    public static CompleteResult accepted(List<ExecutionEvent> followUpEvents) {
        return new CompleteResult(true, followUpEvents);
    }
}
