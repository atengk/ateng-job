package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 聚合多个只读旁路 {@link ExecutionEventSink} 并逐个隔离回调异常的组合分发器。
 *
 * <p>单个监听器抛出异常时仅记录告警日志并继续派发剩余监听器，避免任一外部通道故障影响其余监听或核心调度主循环。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class CompositeExecutionEventSink implements ExecutionEventSink {

    private static final Logger log = LoggerFactory.getLogger(CompositeExecutionEventSink.class);

    private final List<ExecutionEventSink> delegates;

    private CompositeExecutionEventSink(List<ExecutionEventSink> delegates) {
        this.delegates = delegates;
    }

    /**
     * 将零个或多个事件监听器合并为单一 {@link ExecutionEventSink}。
     *
     * @param sinks 候选监听器集合（自动忽略空元素）
     * @return 空集合返回 {@link ExecutionEventSink#noop()}，单元素直接返回，多元素返回故障隔离组合器
     */
    public static ExecutionEventSink of(Collection<? extends ExecutionEventSink> sinks) {
        if (sinks == null || sinks.isEmpty()) {
            return ExecutionEventSink.noop();
        }
        List<ExecutionEventSink> filtered = new ArrayList<>(sinks.size());
        for (ExecutionEventSink sink : sinks) {
            if (sink != null) {
                filtered.add(sink);
            }
        }
        if (filtered.isEmpty()) {
            return ExecutionEventSink.noop();
        }
        if (filtered.size() == 1) {
            return filtered.get(0);
        }
        return new CompositeExecutionEventSink(List.copyOf(filtered));
    }

    @Override
    public void onEvent(ExecutionEvent event) {
        for (ExecutionEventSink delegate : delegates) {
            try {
                delegate.onEvent(event);
            } catch (RuntimeException ex) {
                log.warn("旁路 ExecutionEventSink 回调异常，已隔离并继续派发其余监听器: sink={}, type={}, executionId={}",
                        delegate.getClass().getName(),
                        event == null ? null : event.type(),
                        event == null ? null : event.executionId(),
                        ex);
            }
        }
    }
}
