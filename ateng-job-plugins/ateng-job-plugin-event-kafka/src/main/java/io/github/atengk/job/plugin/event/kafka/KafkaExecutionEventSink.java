package io.github.atengk.job.plugin.event.kafka;

import io.github.atengk.job.core.event.AsyncExecutionEventSink;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.event.ExecutionEventJsonSerializer;
import io.github.atengk.job.core.event.NonRetryableEventDeliveryException;
import io.github.atengk.job.core.model.ExecutionEvent;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.InvalidRequiredAcksException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SecurityDisabledException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.UnsupportedVersionException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 接缝四 Apache Kafka 旁路事件发布插件实现（基于 Apache-2.0 {@code kafka-clients}，零 {@code synchronized}）。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li>继承 {@link AsyncExecutionEventSink}，保证 {@code onEvent} 在有界队列打满或 Kafka Broker 宕机时微秒级非阻塞降级返回，
 *       绝不反噬核心调度与终态结算链路；</li>
 *   <li>后台守护派发线程将 {@link ExecutionEvent} 序列化为标准 UTF-8 JSON，按配置的 {@link KafkaPartitionKeyStrategy}
 *       计算分区键并附加标准化 Kafka Record Headers，调用 {@link Producer#send(ProducerRecord)} 并在有界
 *       {@code sendTimeout} 内等待 Broker 确认；</li>
 *   <li>精确识别 Kafka {@link InterruptException} 转为标准 {@link InterruptedException}，不吞噬 JVM {@link Error}，
 *       沿因果链识别确定性不可重试异常（非法 Topic、鉴权/授权、消息超限、协议版本不兼容等）快速失败；</li>
 *   <li>停机时通过有界 {@code producer.close(Duration)} 释放网络线程与连接资源，防止 Broker 失联拖死 JVM 关闭。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class KafkaExecutionEventSink extends AsyncExecutionEventSink {

    /**
     * 指标与日志中的通道名称标识。
     */
    public static final String CHANNEL_NAME = "kafka";

    public static final String HEADER_EVENT_TYPE = "ateng-job-event-type";
    public static final String HEADER_TENANT_ID = "ateng-job-tenant-id";
    public static final String HEADER_WORKER_GROUP = "ateng-job-worker-group";
    public static final String HEADER_DEFINITION_KEY = "ateng-job-definition-key";
    public static final String HEADER_EXECUTION_ID = "ateng-job-execution-id";

    private static final Duration PRODUCER_CLOSE_TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_CAUSE_DEPTH = 8;

    private final KafkaEventConfig config;
    private final Producer<String, String> producer;
    private final boolean ownsProducer;

    public KafkaExecutionEventSink(KafkaEventConfig config) {
        this(config, EventDeliveryMetrics.noop());
    }

    public KafkaExecutionEventSink(KafkaEventConfig config, EventDeliveryMetrics metrics) {
        this(config, createDefaultProducer(config), metrics, true);
    }

    /**
     * 使用自定义 {@link Producer} 实例构造事件发布器（适用于单元测试注入 {@code MockProducer} 或复用外部客户端）。
     *
     * @param config       Kafka 事件插件配置
     * @param producer     Kafka 生产者实例
     * @param metrics      指标回调（可为空，默认 {@link EventDeliveryMetrics#noop()}）
     * @param ownsProducer 是否在 {@link #close()} 时由本实例负责关闭 {@code producer}
     */
    public KafkaExecutionEventSink(KafkaEventConfig config,
                                   Producer<String, String> producer,
                                   EventDeliveryMetrics metrics,
                                   boolean ownsProducer) {
        super(CHANNEL_NAME, Objects.requireNonNull(config, "config 不能为空").dispatchConfig(), metrics);
        this.config = config;
        this.producer = Objects.requireNonNull(producer, "producer 不能为空");
        this.ownsProducer = ownsProducer;
        try {
            startDispatchers();
        } catch (RuntimeException | Error ex) {
            if (ownsProducer) {
                closeProducerQuietly();
            }
            throw ex;
        }
    }

    public KafkaEventConfig config() {
        return config;
    }

    @Override
    protected void deliver(ExecutionEvent event) throws Exception {
        String payload = ExecutionEventJsonSerializer.toJson(event);
        String key = config.partitionKeyStrategy().resolveKey(event);
        ProducerRecord<String, String> record = new ProducerRecord<>(config.topic(), key, payload);
        addHeaderIfPresent(record, HEADER_EVENT_TYPE, event.type() == null ? null : event.type().name());
        addHeaderIfPresent(record, HEADER_TENANT_ID, event.tenantId());
        addHeaderIfPresent(record, HEADER_WORKER_GROUP, event.workerGroup());
        addHeaderIfPresent(record, HEADER_DEFINITION_KEY, event.definitionKey());
        addHeaderIfPresent(record, HEADER_EXECUTION_ID, event.executionId());

        Future<RecordMetadata> future;
        try {
            future = producer.send(record);
        } catch (InterruptException ex) {
            // Kafka 客户端在元数据阻塞期收到中断时抛出非受检 InterruptException，需显式转为 InterruptedException 通知基座
            InterruptedException interrupted = new InterruptedException(
                    "Kafka 发送元数据等待被中断 [topic=" + config.topic() + "]: " + ex.getMessage());
            interrupted.initCause(ex);
            throw interrupted;
        } catch (RuntimeException ex) {
            if (isNonRetryableCause(ex)) {
                throw new NonRetryableEventDeliveryException(
                        "Kafka 投递参数或权限不可重试失败 [topic=" + config.topic() + "]: " + ex.getMessage(), ex);
            }
            throw ex;
        }

        try {
            future.get(config.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new IOException(
                    "Kafka 发送确认超时 [topic=" + config.topic() + ", timeout=" + config.sendTimeout() + "]", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (cause instanceof Error err) {
                throw err;
            }
            if (cause instanceof InterruptException || cause instanceof InterruptedException) {
                InterruptedException interrupted = new InterruptedException(
                        "Kafka 发送确认被中断 [topic=" + config.topic() + "]: " + cause.getMessage());
                interrupted.initCause(cause);
                throw interrupted;
            }
            if (isNonRetryableCause(cause)) {
                throw new NonRetryableEventDeliveryException(
                        "Kafka Broker 返回不可重试错误 [topic=" + config.topic() + "]: " + cause.getMessage(), cause);
            }
            throw new IOException("Kafka 发送失败 [topic=" + config.topic() + "]: " + cause.getMessage(), cause);
        }
    }

    @Override
    protected void closeResources() {
        if (ownsProducer) {
            closeProducerQuietly();
        }
    }

    private void closeProducerQuietly() {
        try {
            producer.close(PRODUCER_CLOSE_TIMEOUT);
        } catch (RuntimeException ignored) {
            // 停机阶段兜底吞吐关闭异常，避免阻塞上层容器退出
        }
    }

    private static Producer<String, String> createDefaultProducer(KafkaEventConfig config) {
        Objects.requireNonNull(config, "config 不能为空");
        return new KafkaProducer<>(config.toKafkaProducerProperties());
    }

    private static void addHeaderIfPresent(ProducerRecord<String, String> record, String key, String value) {
        if (value != null && !value.isBlank()) {
            record.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static boolean isNonRetryableCause(Throwable cause) {
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth < MAX_CAUSE_DEPTH) {
            if (cursor instanceof InvalidTopicException
                    || cursor instanceof RecordTooLargeException
                    || cursor instanceof SerializationException
                    || cursor instanceof AuthorizationException
                    || cursor instanceof AuthenticationException
                    || cursor instanceof UnsupportedVersionException
                    || cursor instanceof InvalidRequiredAcksException
                    || cursor instanceof SecurityDisabledException
                    || cursor instanceof IllegalArgumentException
                    || cursor instanceof IllegalStateException) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }
}
