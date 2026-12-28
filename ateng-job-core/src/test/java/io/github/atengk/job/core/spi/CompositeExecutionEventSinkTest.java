package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link CompositeExecutionEventSink} 多监听器聚合与异常隔离以及 {@link LoggingAlertExecutionEventSink} 契约测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class CompositeExecutionEventSinkTest {

    private static ExecutionEvent sampleEvent(ExecutionEventType type) {
        return new ExecutionEvent(
                type, "exec-1", "default", "daily-job", "orders", "daily-job",
                1, 1_700_000_000_000L, "连续失败 3 次触发告警（上一冷却窗口抑制 2 次）",
                "ERR_IO", "connection reset", 3, 2);
    }

    @Test
    void fansOutToAllSinksAndIsolatesIndividualFailures() {
        List<String> received = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger();

        ExecutionEventSink first = event -> {
            callCount.incrementAndGet();
            received.add("first:" + event.type());
        };
        ExecutionEventSink faulty = event -> {
            callCount.incrementAndGet();
            throw new IllegalStateException("downstream webhook down");
        };
        ExecutionEventSink third = event -> {
            callCount.incrementAndGet();
            received.add("third:" + event.type());
        };

        ExecutionEventSink composite = CompositeExecutionEventSink.of(List.of(first, faulty, third));
        assertThatCode(() -> composite.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED)))
                .doesNotThrowAnyException();

        assertThat(callCount.get()).isEqualTo(3);
        assertThat(received).containsExactly("first:ALERT_TRIGGERED", "third:ALERT_TRIGGERED");
        assertThatCode(() -> CompositeExecutionEventSink.of(List.of()).onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED)))
                .doesNotThrowAnyException();
    }

    @Test
    void loggingAlertSinkHandlesAlertAndNonAlertEventsSafely() {
        LoggingAlertExecutionEventSink sink = new LoggingAlertExecutionEventSink();
        assertThatCode(() -> {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED));
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_RECOVERED));
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED));
            sink.onEvent(null);
        }).doesNotThrowAnyException();
    }
}
