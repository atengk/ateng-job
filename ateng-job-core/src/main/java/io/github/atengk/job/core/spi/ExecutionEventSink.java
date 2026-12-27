package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionEvent;

/**
 * 接缝四：只读旁路执行与告警事件发布契约。
 *
 * <p>仅单向广播状态与告警事件，实现方严禁回写核心调度状态。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface ExecutionEventSink {

    void onEvent(ExecutionEvent event);

    static ExecutionEventSink noop() {
        return event -> {
        };
    }
}
