package io.github.atengk.job.plugin.event.rabbitmq;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ShutdownSignalException;
import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.event.NonRetryableEventDeliveryException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RabbitMqExecutionEventSink} 契约与故障隔离单测：
 * 验证 JSON 序列化、Routing Key 模板渲染、持久化标志与 5 项 AMQP Headers、瞬时异常重试、
 * 不可重试快速失败、队列满背压非阻塞降级与资源关闭。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RabbitMqExecutionEventSinkTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void publishesJsonWithRenderedRoutingKeyHeadersAndPersistenceOption() throws Exception {
        record PublishedMessage(String exchange, String routingKey, AMQP.BasicProperties props, byte[] body) {
        }
        List<PublishedMessage> published = new CopyOnWriteArrayList<>();
        AtomicBoolean closed = new AtomicBoolean(false);
        RabbitMqPublisher stub = new RabbitMqPublisher() {
            @Override
            public void publish(String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body) {
                published.add(new PublishedMessage(exchange, routingKey, properties, body));
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        RabbitMqEventConfig config = RabbitMqEventConfig.builder()
                .exchange("ateng.custom.events")
                .routingKeyTemplate("events.{tenantId}.{workerGroup}.{eventType}")
                .persistent(true)
                .build();

        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                "exec-rmq-1",
                "tenant-a",
                "order-reconcile",
                "orders",
                "orderReconcileHandler",
                2,
                1_735_400_000_000L,
                "连续失败触发告警",
                "ERR_502",
                "上游网关异常",
                3,
                1
        );

        try (RabbitMqExecutionEventSink sink = new RabbitMqExecutionEventSink(
                config, stub, EventDeliveryMetrics.noop(), true)) {
            sink.onEvent(event);
            awaitCondition(() -> published.size() == 1 && sink.stats().deliveredCount() == 1L, Duration.ofSeconds(3));
        }

        assertThat(closed).isTrue();
        PublishedMessage msg = published.get(0);
        assertThat(msg.exchange()).isEqualTo("ateng.custom.events");
        assertThat(msg.routingKey()).isEqualTo("events.tenant-a.orders.ALERT_TRIGGERED");
        assertThat(msg.props().getContentType()).isEqualTo("application/json");
        assertThat(msg.props().getContentEncoding()).isEqualTo("UTF-8");
        assertThat(msg.props().getDeliveryMode()).isEqualTo(2);
        assertThat(msg.props().getType()).isEqualTo("ALERT_TRIGGERED");
        assertThat(msg.props().getAppId()).isEqualTo("ateng-job");
        assertThat(msg.props().getHeaders())
                .containsEntry(RabbitMqExecutionEventSink.HEADER_EVENT_TYPE, "ALERT_TRIGGERED")
                .containsEntry(RabbitMqExecutionEventSink.HEADER_TENANT_ID, "tenant-a")
                .containsEntry(RabbitMqExecutionEventSink.HEADER_WORKER_GROUP, "orders")
                .containsEntry(RabbitMqExecutionEventSink.HEADER_DEFINITION_KEY, "order-reconcile")
                .containsEntry(RabbitMqExecutionEventSink.HEADER_EXECUTION_ID, "exec-rmq-1");

        ExecutionEvent decoded = jsonCodec.fromJson(new String(msg.body(), StandardCharsets.UTF_8), ExecutionEvent.class);
        assertThat(decoded).isEqualTo(event);
    }

    @Test
    void retriesTransientErrorsFailsFastOnNonRetryableAndDropsWhenQueueFullWithoutBlocking() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        RabbitMqPublisher flaky = new RabbitMqPublisher() {
            @Override
            public void publish(String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body)
                    throws Exception {
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    throw new IOException("模拟网络闪断");
                }
                if (n == 3) {
                    throw new NonRetryableEventDeliveryException("模拟 403 ACCESS_REFUSED");
                }
            }

            @Override
            public void close() {
            }
        };

        RabbitMqEventConfig config = RabbitMqEventConfig.builder()
                .persistent(false)
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(8)
                        .maxRetries(2)
                        .retryInitialBackoff(Duration.ofMillis(20))
                        .retryMaxBackoff(Duration.ofMillis(50))
                        .shutdownTimeout(Duration.ofSeconds(2))
                        .build())
                .build();

        try (RabbitMqExecutionEventSink sink = new RabbitMqExecutionEventSink(
                config, flaky, EventDeliveryMetrics.noop(), false)) {
            sink.onEvent(sampleEvent("exec-retry-ok"));
            awaitCondition(() -> sink.stats().deliveredCount() == 1L, Duration.ofSeconds(3));
            assertThat(sink.stats().retryCount()).isEqualTo(1L);

            sink.onEvent(sampleEvent("exec-non-retryable"));
            awaitCondition(() -> sink.stats().failedCount() == 1L, Duration.ofSeconds(3));
            // 不可重试异常必须零重试快速失败
            assertThat(sink.stats().retryCount()).isEqualTo(1L);
            assertThat(attempts.get()).isEqualTo(3);
        }

        // 慢下游占满队列时 onEvent 必须微秒级非阻塞返回并计入 droppedQueueFullCount
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        RabbitMqPublisher slow = new RabbitMqPublisher() {
            @Override
            public void publish(String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body)
                    throws Exception {
                entered.countDown();
                blocker.await(5, TimeUnit.SECONDS);
            }

            @Override
            public void close() {
                blocker.countDown();
            }
        };
        RabbitMqEventConfig tinyQueue = RabbitMqEventConfig.builder()
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(2)
                        .maxRetries(0)
                        .shutdownTimeout(Duration.ofMillis(300))
                        .build())
                .build();

        try (RabbitMqExecutionEventSink sink = new RabbitMqExecutionEventSink(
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
    void extractsAmqpReplyCodeFromNestedShutdownSignalException() {
        AMQP.Channel.Close closeMethod = new AMQP.Channel.Close.Builder()
                .replyCode(AMQP.NOT_FOUND)
                .replyText("NOT_FOUND - no exchange")
                .build();
        ShutdownSignalException signal = new ShutdownSignalException(false, false, closeMethod, null);
        IOException wrapped = new IOException("channel closed", signal);

        assertThat(AmqpRabbitMqPublisher.extractAmqpReplyCode(wrapped)).isEqualTo(AMQP.NOT_FOUND);
        assertThat(AmqpRabbitMqPublisher.extractAmqpReplyCode(new IOException("plain network error"))).isNull();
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
