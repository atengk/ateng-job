package io.github.atengk.job.plugin.event.rocketmq;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.event.NonRetryableEventDeliveryException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.apache.rocketmq.client.java.exception.ForbiddenException;
import org.apache.rocketmq.client.java.exception.InternalErrorException;
import org.apache.rocketmq.client.java.exception.UnauthorizedException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RocketMqExecutionEventSink} 契约与故障隔离单测：
 * 验证 JSON 载荷、事件类型 Tag 映射、消息 Key（{@code executionId}）与 5 项标准属性、
 * 瞬时异常重试、不可重试快速失败、队列满背压非阻塞降级与异常分类器。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RocketMqExecutionEventSinkTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void publishesJsonWithMappedTagExecutionIdKeyAndStandardProperties() throws Exception {
        record PublishedRecord(String topic, String tag, String key, Map<String, String> properties, byte[] body) {
        }
        List<PublishedRecord> records = new CopyOnWriteArrayList<>();
        AtomicBoolean closed = new AtomicBoolean(false);
        RocketMqPublisher stub = new RocketMqPublisher() {
            @Override
            public void publish(String topic, String tag, String key, Map<String, String> properties, byte[] body) {
                records.add(new PublishedRecord(topic, tag, key, Map.copyOf(properties), body));
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        RocketMqEventConfig config = RocketMqEventConfig.builder("127.0.0.1:8081")
                .topic("ateng-job-unit-events")
                .tagPrefix("evt_")
                .tagMapping(ExecutionEventType.ALERT_TRIGGERED, "alert_fire")
                .build();

        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                "exec-rmq5-01",
                "tenant-east",
                "billing-settle",
                "billing",
                "billingSettleHandler",
                1,
                1_735_400_123_000L,
                "触发连续失败告警",
                "GATEWAY_504",
                "结算通道超时",
                2,
                0
        );

        try (RocketMqExecutionEventSink sink = new RocketMqExecutionEventSink(
                config, stub, EventDeliveryMetrics.noop(), true)) {
            sink.onEvent(event);
            awaitCondition(() -> records.size() == 1 && sink.stats().deliveredCount() == 1L, Duration.ofSeconds(3));
        }

        assertThat(closed).isTrue();
        PublishedRecord sent = records.get(0);
        assertThat(sent.topic()).isEqualTo("ateng-job-unit-events");
        assertThat(sent.tag()).isEqualTo("alert_fire");
        assertThat(sent.key()).isEqualTo("exec-rmq5-01");
        assertThat(sent.properties())
                .containsEntry(RocketMqExecutionEventSink.PROPERTY_EVENT_TYPE, "ALERT_TRIGGERED")
                .containsEntry(RocketMqExecutionEventSink.PROPERTY_TENANT_ID, "tenant-east")
                .containsEntry(RocketMqExecutionEventSink.PROPERTY_WORKER_GROUP, "billing")
                .containsEntry(RocketMqExecutionEventSink.PROPERTY_DEFINITION_KEY, "billing-settle")
                .containsEntry(RocketMqExecutionEventSink.PROPERTY_EXECUTION_ID, "exec-rmq5-01");

        ExecutionEvent decoded = jsonCodec.fromJson(new String(sent.body(), StandardCharsets.UTF_8), ExecutionEvent.class);
        assertThat(decoded).isEqualTo(event);
    }

    @Test
    void retriesTransientErrorsFailsFastOnNonRetryableAndDropsWhenQueueFullWithoutBlocking() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        RocketMqPublisher flaky = new RocketMqPublisher() {
            @Override
            public void publish(String topic, String tag, String key, Map<String, String> properties, byte[] body)
                    throws Exception {
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    throw new IOException("模拟 Proxy 瞬时不可达");
                }
                if (n == 3) {
                    throw new NonRetryableEventDeliveryException("模拟 Unauthorized");
                }
            }

            @Override
            public void close() {
            }
        };

        RocketMqEventConfig config = RocketMqEventConfig.builder("127.0.0.1:8081")
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(8)
                        .maxRetries(2)
                        .retryInitialBackoff(Duration.ofMillis(20))
                        .retryMaxBackoff(Duration.ofMillis(50))
                        .shutdownTimeout(Duration.ofSeconds(2))
                        .build())
                .build();

        try (RocketMqExecutionEventSink sink = new RocketMqExecutionEventSink(
                config, flaky, EventDeliveryMetrics.noop(), false)) {
            sink.onEvent(sampleEvent("exec-retry-ok"));
            awaitCondition(() -> sink.stats().deliveredCount() == 1L, Duration.ofSeconds(3));
            assertThat(sink.stats().retryCount()).isEqualTo(1L);

            sink.onEvent(sampleEvent("exec-auth-denied"));
            awaitCondition(() -> sink.stats().failedCount() == 1L, Duration.ofSeconds(3));
            assertThat(sink.stats().retryCount()).isEqualTo(1L);
            assertThat(attempts.get()).isEqualTo(3);
        }

        // 队列打满时微秒级降级丢弃不阻塞主调度调用线程
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        RocketMqPublisher slow = new RocketMqPublisher() {
            @Override
            public void publish(String topic, String tag, String key, Map<String, String> properties, byte[] body)
                    throws Exception {
                entered.countDown();
                blocker.await(5, TimeUnit.SECONDS);
            }

            @Override
            public void close() {
                blocker.countDown();
            }
        };
        RocketMqEventConfig tinyQueue = RocketMqEventConfig.builder("127.0.0.1:8081")
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(2)
                        .maxRetries(0)
                        .shutdownTimeout(Duration.ofMillis(300))
                        .build())
                .build();

        try (RocketMqExecutionEventSink sink = new RocketMqExecutionEventSink(
                tinyQueue, slow, EventDeliveryMetrics.noop(), true)) {
            sink.onEvent(sampleEvent("exec-block-0"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            long startNs = System.nanoTime();
            for (int i = 1; i <= 10; i++) {
                sink.onEvent(sampleEvent("exec-burst-" + i));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertThat(elapsedMs).isLessThan(500L);
            assertThat(sink.stats().droppedQueueFullCount()).isGreaterThanOrEqualTo(8L);
        }
    }

    @Test
    void classifiesRocketMqClientExceptionsAccurately() {
        assertThat(DefaultRocketMqPublisher.isNonRetryableCause(
                new UnauthorizedException(40100, "req-1", "unauthorized"))).isTrue();
        assertThat(DefaultRocketMqPublisher.isNonRetryableCause(
                new ForbiddenException(40300, "req-2", "forbidden"))).isTrue();
        assertThat(DefaultRocketMqPublisher.isNonRetryableCause(
                new IOException("wrapped", new UnauthorizedException(40100, "req-3", "denied")))).isTrue();
        assertThat(DefaultRocketMqPublisher.isNonRetryableCause(
                new InternalErrorException(50000, "req-4", "broker busy"))).isFalse();
        // Guava Service 启动失败包裹瞬时异常时仍应保留可重试语义，包裹鉴权失败则快速失败
        assertThat(DefaultRocketMqPublisher.isNonRetryableCause(
                new IllegalStateException("Expected the service ProducerImpl [FAILED]",
                        new InternalErrorException(50000, "req-5", "proxy unavailable")))).isFalse();
        assertThat(DefaultRocketMqPublisher.isNonRetryableCause(
                new IllegalStateException("Expected the service ProducerImpl [FAILED]",
                        new UnauthorizedException(40100, "req-6", "invalid ak/sk")))).isTrue();
    }

    private static ExecutionEvent sampleEvent(String executionId) {
        return new ExecutionEvent(
                ExecutionEventType.EXECUTION_SUCCEEDED,
                executionId,
                "default",
                "demo-job",
                "default",
                "demo-job",
                1,
                System.currentTimeMillis(),
                "ok",
                null,
                null,
                0,
                0
        );
    }

    private static void awaitCondition(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
