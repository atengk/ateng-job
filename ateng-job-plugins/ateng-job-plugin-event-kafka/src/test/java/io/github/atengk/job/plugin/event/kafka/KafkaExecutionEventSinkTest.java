package io.github.atengk.job.plugin.event.kafka;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link KafkaExecutionEventSink} 基于 {@link MockProducer} 与可控故障桩的单元测试。
 *
 * <p>验证 5 种分区键策略、标准 JSON 载荷与 Kafka Headers、事件白名单过滤、
 * Kafka {@link InterruptException} 精准归类为中断、不可重试异常快速失败、瞬时 Broker 异常退避重试及队列满非阻塞降级。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class KafkaExecutionEventSinkTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void publishesStandardJsonAndHeadersWithConfiguredPartitionKeyStrategies() throws Exception {
        ExecutionEvent sample = new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                "exec-k-01",
                "tenant-fin",
                "settle-daily",
                "finance-group",
                "settleHandler",
                2,
                1735459200500L,
                "连续失败 2 次",
                "SETTLE_ERR",
                "账务对账差异",
                2,
                5
        );

        for (KafkaPartitionKeyStrategy strategy : KafkaPartitionKeyStrategy.values()) {
            MockProducer<String, String> mockProducer = new MockProducer<>(
                    true, new StringSerializer(), new StringSerializer());
            KafkaEventConfig config = KafkaEventConfig.builder("127.0.0.1:9092")
                    .topic("ateng.job.events.test")
                    .partitionKeyStrategy(strategy)
                    .build();

            try (KafkaExecutionEventSink sink = new KafkaExecutionEventSink(
                    config, mockProducer, EventDeliveryMetrics.noop(), true)) {
                sink.onEvent(sample);
                awaitCondition(() -> sink.stats().deliveredCount() == 1L);

                List<ProducerRecord<String, String>> history = mockProducer.history();
                assertThat(history).hasSize(1);
                ProducerRecord<String, String> record = history.get(0);
                assertThat(record.topic()).isEqualTo("ateng.job.events.test");
                assertThat(record.key()).isEqualTo(strategy.resolveKey(sample));
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_EVENT_TYPE)).isEqualTo("ALERT_TRIGGERED");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_TENANT_ID)).isEqualTo("tenant-fin");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_WORKER_GROUP)).isEqualTo("finance-group");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_DEFINITION_KEY)).isEqualTo("settle-daily");
                assertThat(headerValue(record, KafkaExecutionEventSink.HEADER_EXECUTION_ID)).isEqualTo("exec-k-01");

                ExecutionEvent decoded = jsonCodec.fromJson(record.value(), ExecutionEvent.class);
                assertThat(decoded).isEqualTo(sample);
            }
            assertThat(mockProducer.closed()).isTrue();
        }
    }

    @Test
    void retriesTransientBrokerErrorsFailsFastOnAuthErrorAndMapsKafkaInterruptException() throws Exception {
        // 1. 瞬时 TimeoutException 应按指数退避重试直至成功
        AtomicInteger sendCalls = new AtomicInteger(0);
        Producer<String, String> flakyProducer = createStubProducer((record, callback) -> {
            int attempt = sendCalls.incrementAndGet();
            if (attempt < 3) {
                return CompletableFuture.failedFuture(new TimeoutException("模拟 Broker 临时抖动"));
            }
            RecordMetadata metadata = new RecordMetadata(
                    new TopicPartition(record.topic(), 0), 0L, 1, System.currentTimeMillis(), 0, 0);
            return CompletableFuture.completedFuture(metadata);
        });

        KafkaEventConfig retryConfig = KafkaEventConfig.builder("127.0.0.1:9092")
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .maxRetries(3)
                        .retryInitialBackoff(Duration.ofMillis(20))
                        .retryMaxBackoff(Duration.ofMillis(100))
                        .build())
                .build();

        try (KafkaExecutionEventSink sink = new KafkaExecutionEventSink(
                retryConfig, flakyProducer, EventDeliveryMetrics.noop(), false)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "k-retry"));
            awaitCondition(() -> sink.stats().deliveredCount() == 1L);
            assertThat(sendCalls.get()).isEqualTo(3);
            assertThat(sink.stats().retryCount()).isEqualTo(2L);
        }

        // 2. AuthorizationException 属不可重试错误，必须立刻快速失败不消耗重试预算
        AtomicInteger authCalls = new AtomicInteger(0);
        Producer<String, String> authDeniedProducer = createStubProducer((record, callback) -> {
            authCalls.incrementAndGet();
            return CompletableFuture.failedFuture(new AuthorizationException("Topic 写权限被拒绝"));
        });

        KafkaEventConfig authConfig = KafkaEventConfig.builder("127.0.0.1:9092")
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .maxRetries(4)
                        .retryInitialBackoff(Duration.ofSeconds(1))
                        .errorLogInterval(Duration.ZERO)
                        .build())
                .build();

        try (KafkaExecutionEventSink sink = new KafkaExecutionEventSink(
                authConfig, authDeniedProducer, EventDeliveryMetrics.noop(), false)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "k-auth"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(authCalls.get()).isEqualTo(1);
            assertThat(sink.stats().retryCount()).isZero();
        }

        // 3. Kafka 客户端在元数据阻塞期抛出非受检 InterruptException 时必须映射为 FAIL_REASON_INTERRUPTED 且不重试
        List<String> failedReasons = new CopyOnWriteArrayList<>();
        EventDeliveryMetrics reasonRecorder = new EventDeliveryMetrics() {
            @Override
            public void onFailed(String channel, ExecutionEventType eventType, String reason) {
                failedReasons.add(reason);
            }
        };
        Producer<String, String> interruptedProducer = createStubProducer((record, callback) -> {
            throw new InterruptException(new InterruptedException("simulated metadata interrupt"));
        });
        try (KafkaExecutionEventSink sink = new KafkaExecutionEventSink(
                authConfig, interruptedProducer, reasonRecorder, false)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "k-interrupt"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(sink.stats().retryCount()).isZero();
            assertThat(failedReasons).containsExactly(EventDeliveryMetrics.FAIL_REASON_INTERRUPTED);
        }
    }

    @Test
    void degradesWithoutBlockingCallerWhenBrokerHangsAndQueueFillsUp() throws Exception {
        CountDownLatch enteredSend = new CountDownLatch(1);
        Producer<String, String> hangingProducer = createStubProducer((record, callback) -> {
            enteredSend.countDown();
            return new CompletableFuture<>();
        });

        KafkaEventConfig config = KafkaEventConfig.builder("127.0.0.1:9092")
                .sendTimeout(Duration.ofMillis(120))
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(4)
                        .maxRetries(0)
                        .shutdownTimeout(Duration.ofMillis(300))
                        .errorLogInterval(Duration.ofSeconds(10))
                        .build())
                .build();

        try (KafkaExecutionEventSink sink = new KafkaExecutionEventSink(
                config, hangingProducer, EventDeliveryMetrics.noop(), false)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "k-stall-0"));
            assertThat(enteredSend.await(5, TimeUnit.SECONDS)).isTrue();

            long startNanos = System.nanoTime();
            for (int i = 1; i <= 100; i++) {
                sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "k-stall-" + i));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(elapsedMs).isLessThan(300L);
            assertThat(sink.stats().droppedQueueFullCount()).isGreaterThan(90L);
        }
    }

    @SuppressWarnings("unchecked")
    private static Producer<String, String> createStubProducer(SendStub stub) {
        return (Producer<String, String>) Proxy.newProxyInstance(
                KafkaExecutionEventSinkTest.class.getClassLoader(),
                new Class<?>[]{Producer.class},
                (proxy, method, args) -> {
                    if ("send".equals(method.getName())) {
                        ProducerRecord<String, String> record = (ProducerRecord<String, String>) args[0];
                        Callback callback = args.length > 1 ? (Callback) args[1] : null;
                        return stub.send(record, callback);
                    }
                    if ("close".equals(method.getName()) || "flush".equals(method.getName())) {
                        return null;
                    }
                    return null;
                }
        );
    }

    @FunctionalInterface
    private interface SendStub {
        CompletableFuture<RecordMetadata> send(ProducerRecord<String, String> record, Callback callback);
    }

    private static String headerValue(ProducerRecord<String, String> record, String key) {
        Header header = record.headers().lastHeader(key);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static ExecutionEvent sampleEvent(ExecutionEventType type, String executionId) {
        return new ExecutionEvent(
                type, executionId, "default", "order-sync", "default", "orderSyncHandler",
                1, 1735459200000L, "summary", null, null
        );
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(15L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
