package io.github.atengk.job.core.event;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝四共享异步背压与故障隔离基座确定性压力与混沌单测。
 *
 * <p>覆盖事件类型白名单过滤、下游阻塞打满有界队列后 {@code onEvent} 非阻塞微秒级返回、
 * 限频告警日志精准次数与抑制汇总（含并发首次不双打）、指数退避重试成功与重试耗尽（{@code exhausted}）、
 * 不可重试异常快速失败、指标回调异常隔离、{@code onEvent}/{@code close} 并发无滞留、
 * 优雅停机排空与零线程泄漏，以及虚拟线程模式。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AsyncExecutionEventSinkTest {

    @Test
    void filtersEventsOutsideAllowlistAndDeliversMatchingEventsInOrder() throws Exception {
        List<ExecutionEvent> delivered = new CopyOnWriteArrayList<>();
        CountDownLatch deliveredLatch = new CountDownLatch(2);
        RecordingMetrics metrics = new RecordingMetrics();

        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(32)
                .includedEvents(AsyncEventDispatchConfig.ALERT_ONLY_EVENTS)
                .build();

        try (StubAsyncSink sink = new StubAsyncSink("test-filter", config, metrics, event -> {
            delivered.add(event);
            deliveredLatch.countDown();
        })) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_STARTED, "e-1"));
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "e-2"));
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "e-3"));
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_RECOVERED, "e-4"));
            sink.onEvent(null);

            assertThat(deliveredLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delivered).extracting(ExecutionEvent::executionId).containsExactly("e-3", "e-4");

            EventDeliveryStats stats = sink.stats();
            assertThat(stats.enqueuedCount()).isEqualTo(2L);
            assertThat(stats.deliveredCount()).isEqualTo(2L);
            assertThat(stats.droppedFilteredCount()).isEqualTo(2L);
            assertThat(stats.droppedQueueFullCount()).isZero();
            assertThat(metrics.enqueued.get()).isEqualTo(2);
            assertThat(metrics.delivered.get()).isEqualTo(2);
            assertThat(metrics.droppedFiltered.get()).isEqualTo(2);
            assertThat(metrics.queueDepthSupplier.get()).isNotNull();
        }
    }

    @Test
    void dropsImmediatelyWithoutBlockingAndRateLimitsWarningsUnderConcurrentBurst() throws Exception {
        CountDownLatch enteredFirstDelivery = new CountDownLatch(1);
        CountDownLatch releaseDelivery = new CountDownLatch(1);
        RecordingMetrics metrics = new RecordingMetrics();

        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(4)
                .workerThreads(1)
                .maxRetries(0)
                .shutdownTimeout(Duration.ofMillis(300))
                .errorLogInterval(Duration.ofMillis(120))
                .build();

        StubAsyncSink sink = new StubAsyncSink("test-backpressure", config, metrics, event -> {
            enteredFirstDelivery.countDown();
            releaseDelivery.await(10, TimeUnit.SECONDS);
        });

        ExecutorService producers = Executors.newFixedThreadPool(4);
        try {
            // 第一条进入派发线程并阻塞在下游慢速 I/O，再填满容量为 4 的队列
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "blocked-0"));
            assertThat(enteredFirstDelivery.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 1; i <= 4; i++) {
                sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "queued-" + i));
            }

            // 多线程并发灌入 200 条超载事件：验证非阻塞返回、精准丢弃计数，以及窗口内严格只放行 1 次 WARN（无并发双打）
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch burstDone = new CountDownLatch(4);
            long startNanos = System.nanoTime();
            for (int t = 0; t < 4; t++) {
                int workerIdx = t;
                producers.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < 50; i++) {
                            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "burst-" + workerIdx + "-" + i));
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        burstDone.countDown();
                    }
                });
            }
            startGate.countDown();
            assertThat(burstDone.await(5, TimeUnit.SECONDS)).isTrue();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(elapsedMs).isLessThan(500L);
            EventDeliveryStats stats = sink.stats();
            assertThat(stats.enqueuedCount()).isEqualTo(5L); // 1 在途 + 4 排队
            assertThat(stats.droppedQueueFullCount()).isEqualTo(200L);
            assertThat(stats.currentQueueSize()).isEqualTo(4);
            assertThat(metrics.droppedQueueFull.get()).isEqualTo(200);
            // 限频窗（120ms）内 200 次并发丢弃严格只输出 1 次 WARN
            assertThat(sink.queueFullWarnEmitCount()).isEqualTo(1L);
            assertThat(sink.lastQueueFullWarnSuppressed()).isZero();

            // 跨过限频窗（120ms）后再触发 1 次丢弃：应输出第 2 次 WARN 且上报期间抑制的 199 条
            Thread.sleep(160L);
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "after-window"));
            assertThat(sink.stats().droppedQueueFullCount()).isEqualTo(201L);
            assertThat(sink.queueFullWarnEmitCount()).isEqualTo(2L);
            assertThat(sink.lastQueueFullWarnSuppressed()).isEqualTo(199L);
        } finally {
            producers.shutdownNow();
            releaseDelivery.countDown();
            sink.close();
        }
        assertThat(sink.resourcesClosed.get()).isTrue();
    }

    @Test
    void retriesTransientFailuresWithExponentialBackoffAndSucceeds() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        List<Long> attemptTimesNanos = new CopyOnWriteArrayList<>();
        CountDownLatch succeededLatch = new CountDownLatch(1);
        RecordingMetrics metrics = new RecordingMetrics();

        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(16)
                .maxRetries(3)
                .retryInitialBackoff(Duration.ofMillis(30))
                .retryMaxBackoff(Duration.ofMillis(200))
                .build();

        try (StubAsyncSink sink = new StubAsyncSink("test-retry", config, metrics, event -> {
            attemptTimesNanos.add(System.nanoTime());
            if (attempts.incrementAndGet() < 3) {
                throw new IOException("模拟下游瞬时 503 抖动");
            }
            succeededLatch.countDown();
        })) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "retry-ok"));
            assertThat(succeededLatch.await(5, TimeUnit.SECONDS)).isTrue();

            awaitStats(() -> sink.stats().deliveredCount() == 1L);
            EventDeliveryStats stats = sink.stats();
            assertThat(attempts.get()).isEqualTo(3);
            assertThat(stats.deliveredCount()).isEqualTo(1L);
            assertThat(stats.retryCount()).isEqualTo(2L);
            assertThat(stats.failedCount()).isZero();
            assertThat(metrics.retried.get()).isEqualTo(2);
            long gap1Ms = TimeUnit.NANOSECONDS.toMillis(attemptTimesNanos.get(1) - attemptTimesNanos.get(0));
            long gap2Ms = TimeUnit.NANOSECONDS.toMillis(attemptTimesNanos.get(2) - attemptTimesNanos.get(1));
            assertThat(gap1Ms).isGreaterThanOrEqualTo(20L);
            assertThat(gap2Ms).isGreaterThanOrEqualTo(40L);
        }
    }

    @Test
    void exhaustsRetriesRecordsExhaustedReasonAndRateLimitsFailureWarnings() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        RecordingMetrics metrics = new RecordingMetrics();

        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(32)
                .maxRetries(2)
                .retryInitialBackoff(Duration.ofMillis(10))
                .retryMaxBackoff(Duration.ofMillis(30))
                .errorLogInterval(Duration.ofSeconds(10))
                .build();

        try (StubAsyncSink sink = new StubAsyncSink("test-exhausted", config, metrics, event -> {
            attempts.incrementAndGet();
            throw new IOException("模拟下游持续不可达");
        })) {
            // 连续发送 3 条，均耗尽 1+2=3 次尝试后落入 exhausted
            for (int i = 1; i <= 3; i++) {
                sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "ex-" + i));
            }
            awaitStats(() -> sink.stats().failedCount() == 3L);

            assertThat(attempts.get()).isEqualTo(9);
            assertThat(sink.stats().retryCount()).isEqualTo(6L);
            assertThat(sink.stats().deliveredCount()).isZero();
            assertThat(metrics.failedReasons).containsExactly(
                    EventDeliveryMetrics.FAIL_REASON_EXHAUSTED,
                    EventDeliveryMetrics.FAIL_REASON_EXHAUSTED,
                    EventDeliveryMetrics.FAIL_REASON_EXHAUSTED
            );
            // 3 条连续失败在 10s 限频窗内严格仅输出 1 条 WARN 日志
            assertThat(sink.failureWarnEmitCount()).isEqualTo(1L);
        }
    }

    @Test
    void failsFastOnNonRetryableExceptionWithoutWastingRetries() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        RecordingMetrics metrics = new RecordingMetrics();

        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .maxRetries(5)
                .retryInitialBackoff(Duration.ofSeconds(1))
                .errorLogInterval(Duration.ZERO)
                .build();

        try (StubAsyncSink sink = new StubAsyncSink("test-non-retryable", config, metrics, event -> {
            attempts.incrementAndGet();
            throw new NonRetryableEventDeliveryException("SSRF 拦截");
        })) {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "ssrf-blocked"));
            awaitStats(() -> sink.stats().failedCount() == 1L);

            assertThat(attempts.get()).isEqualTo(1);
            assertThat(sink.stats().retryCount()).isZero();
            assertThat(metrics.failedReasons).containsExactly(EventDeliveryMetrics.FAIL_REASON_NON_RETRYABLE);
        }
    }

    @Test
    void gracefulCloseDrainsQueuedEventsAndExitsWithoutThreadLeak() throws Exception {
        List<String> deliveredIds = new CopyOnWriteArrayList<>();
        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(64)
                .workerThreads(1)
                .shutdownTimeout(Duration.ofSeconds(3))
                .build();

        StubAsyncSink sink = new StubAsyncSink("test-drain-unique", config, EventDeliveryMetrics.noop(), event -> {
            Thread.sleep(10L);
            deliveredIds.add(event.executionId());
        });

        for (int i = 0; i < 10; i++) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "drain-" + i));
        }

        sink.close();
        sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "after-close"));
        sink.close();

        assertThat(deliveredIds).hasSize(10);
        assertThat(sink.stats().deliveredCount()).isEqualTo(10L);
        assertThat(sink.stats().droppedClosedCount()).isEqualTo(1L);
        assertThat(sink.stats().currentQueueSize()).isZero();
        assertThat(sink.isClosed()).isTrue();
        assertThat(sink.resourcesClosed.get()).isTrue();

        boolean anyAlive = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.isAlive() && t.getName().startsWith("ateng-job-event-test-drain-unique-"));
        assertThat(anyAlive).isFalse();
    }

    @Test
    void closeInterruptsHungDownstreamWithinBoundedShutdownTimeoutAndLeavesZeroStrandedQueueItems() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(16)
                .workerThreads(1)
                .maxRetries(0)
                .shutdownTimeout(Duration.ofMillis(150))
                .build();

        StubAsyncSink sink = new StubAsyncSink("test-hung-close", config, EventDeliveryMetrics.noop(), event -> {
            entered.countDown();
            Thread.sleep(60_000L);
        });

        sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "hung-1"));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "hung-2"));
        sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "hung-3"));

        long startNanos = System.nanoTime();
        sink.close();
        long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertThat(closeMs).isLessThan(2_000L);
        assertThat(sink.stats().droppedClosedCount()).isEqualTo(2L);
        assertThat(sink.stats().failedCount()).isEqualTo(1L);
        assertThat(sink.stats().currentQueueSize()).isZero();
        assertThat(sink.resourcesClosed.get()).isTrue();
        boolean anyAlive = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.isAlive() && t.getName().startsWith("ateng-job-event-test-hung-close-"));
        assertThat(anyAlive).isFalse();
    }

    @Test
    void concurrentOnEventAndCloseNeverLeavesStrandedEventsInClosedQueue() throws Exception {
        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .queueCapacity(1024)
                .workerThreads(1)
                .shutdownTimeout(Duration.ofMillis(200))
                .build();

        StubAsyncSink sink = new StubAsyncSink("test-race-close", config, EventDeliveryMetrics.noop(), event -> {
            // 快速返回
        });
        AtomicBoolean keepProducing = new AtomicBoolean(true);
        Thread producer = new Thread(() -> {
            int seq = 0;
            while (keepProducing.get()) {
                sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "race-" + (seq++)));
            }
        });
        producer.start();
        Thread.sleep(20L);
        sink.close();
        Thread.sleep(20L);
        keepProducing.set(false);
        producer.join(2_000L);

        assertThat(sink.stats().currentQueueSize()).isZero();
    }

    @Test
    void isolatesFaultyMetricsCallbacksAndSupportsVirtualThreadMode() throws Exception {
        CountDownLatch delivered = new CountDownLatch(2);
        EventDeliveryMetrics throwingMetrics = new EventDeliveryMetrics() {
            @Override
            public void onEnqueued(String channel, ExecutionEventType eventType) {
                throw new IllegalStateException("模拟指标回调异常");
            }

            @Override
            public void onDelivered(String channel, ExecutionEventType eventType, long durationMs) {
                throw new IllegalStateException("模拟指标回调异常");
            }
        };

        AsyncEventDispatchConfig config = AsyncEventDispatchConfig.builder()
                .workerThreads(2)
                .virtualThreads(true)
                .build();

        try (StubAsyncSink sink = new StubAsyncSink("test-vt", config, throwingMetrics, event -> delivered.countDown())) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "vt-1"));
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "vt-2"));
            assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
            awaitStats(() -> sink.stats().deliveredCount() == 2L);
        }
    }

    @Test
    void validatesConfigBoundsAndDurationUpperLimitsStrictly() {
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder().queueCapacity(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder().includedEvents(Set.of()).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder().workerThreads(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder().maxRetries(11).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder()
                .retryInitialBackoff(Duration.ofSeconds(2))
                .retryMaxBackoff(Duration.ofSeconds(1))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder()
                .shutdownTimeout(Duration.ofDays(999999))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncEventDispatchConfig.builder()
                .errorLogInterval(Duration.ofHours(2))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ExecutionEvent sampleEvent(ExecutionEventType type, String executionId) {
        return new ExecutionEvent(
                type, executionId, "default", "order-sync", "default", "orderSyncHandler",
                1, 1735459200000L, "ok", null, null
        );
    }

    private static void awaitStats(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @FunctionalInterface
    private interface DeliveryAction {
        void accept(ExecutionEvent event) throws Exception;
    }

    private static final class StubAsyncSink extends AsyncExecutionEventSink {

        private final DeliveryAction action;
        private final AtomicBoolean resourcesClosed = new AtomicBoolean(false);

        private StubAsyncSink(String channelName,
                              AsyncEventDispatchConfig config,
                              EventDeliveryMetrics metrics,
                              DeliveryAction action) {
            super(channelName, config, metrics);
            this.action = action;
            startDispatchers();
        }

        @Override
        protected void deliver(ExecutionEvent event) throws Exception {
            action.accept(event);
        }

        @Override
        protected void closeResources() {
            resourcesClosed.set(true);
        }
    }

    private static final class RecordingMetrics implements EventDeliveryMetrics {

        private final AtomicReference<IntSupplier> queueDepthSupplier = new AtomicReference<>();
        private final AtomicInteger enqueued = new AtomicInteger();
        private final AtomicInteger delivered = new AtomicInteger();
        private final AtomicInteger droppedQueueFull = new AtomicInteger();
        private final AtomicInteger droppedFiltered = new AtomicInteger();
        private final AtomicInteger retried = new AtomicInteger();
        private final List<String> failedReasons = new CopyOnWriteArrayList<>();

        @Override
        public void registerQueueDepth(String channel, IntSupplier supplier) {
            queueDepthSupplier.set(supplier);
        }

        @Override
        public void onEnqueued(String channel, ExecutionEventType eventType) {
            enqueued.incrementAndGet();
        }

        @Override
        public void onDelivered(String channel, ExecutionEventType eventType, long durationMs) {
            delivered.incrementAndGet();
        }

        @Override
        public void onDroppedQueueFull(String channel, ExecutionEventType eventType) {
            droppedQueueFull.incrementAndGet();
        }

        @Override
        public void onDroppedFiltered(String channel, ExecutionEventType eventType) {
            droppedFiltered.incrementAndGet();
        }

        @Override
        public void onRetry(String channel, ExecutionEventType eventType, int attempt) {
            retried.incrementAndGet();
        }

        @Override
        public void onFailed(String channel, ExecutionEventType eventType, String reason) {
            failedReasons.add(reason);
        }
    }
}
