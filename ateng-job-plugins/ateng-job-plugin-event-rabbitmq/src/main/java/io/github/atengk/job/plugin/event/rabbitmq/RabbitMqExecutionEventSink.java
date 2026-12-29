package io.github.atengk.job.plugin.event.rabbitmq;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import io.github.atengk.job.core.event.AsyncExecutionEventSink;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.event.ExecutionEventJsonSerializer;
import io.github.atengk.job.core.model.ExecutionEvent;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 接缝四 RabbitMQ 旁路事件发布插件实现（基于 {@code com.rabbitmq:amqp-client}，零 {@code synchronized}）。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li>继承 {@link AsyncExecutionEventSink}，确保 {@code onEvent} 仅执行过滤与有界队列非阻塞入队，
 *       Broker 宕机或队列满时立即安全降级，绝不阻塞核心调度与终态落库路径；</li>
 *   <li>后台派发线程将 {@link ExecutionEvent} 序列化为标准 UTF-8 JSON，按
 *       {@link RabbitMqRoutingKeyTemplate} 渲染 Routing Key，组装 {@code contentType=application/json}、
 *       持久化标志（{@code deliveryMode=2/1}）与 5 项规范 AMQP Headers 后经 {@link RabbitMqPublisher} 发出；</li>
 *   <li>底层默认由 {@link AmqpRabbitMqPublisher} 承担懒建连、自动重连、幂等 Exchange 声明与有界
 *       Publisher Confirm，优雅停机时在有界预算内释放通道与连接资源。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RabbitMqExecutionEventSink extends AsyncExecutionEventSink {

    /**
     * 指标与日志中的通道名称标识。
     */
    public static final String CHANNEL_NAME = "rabbitmq";

    public static final String HEADER_EVENT_TYPE = "ateng-job-event-type";
    public static final String HEADER_TENANT_ID = "ateng-job-tenant-id";
    public static final String HEADER_WORKER_GROUP = "ateng-job-worker-group";
    public static final String HEADER_DEFINITION_KEY = "ateng-job-definition-key";
    public static final String HEADER_EXECUTION_ID = "ateng-job-execution-id";

    private static final String APP_ID = "ateng-job";
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final int DELIVERY_MODE_TRANSIENT = 1;
    private static final int DELIVERY_MODE_PERSISTENT = 2;

    private final RabbitMqEventConfig config;
    private final RabbitMqPublisher publisher;
    private final boolean ownsPublisher;

    public RabbitMqExecutionEventSink(RabbitMqEventConfig config) {
        this(config, EventDeliveryMetrics.noop());
    }

    public RabbitMqExecutionEventSink(RabbitMqEventConfig config, EventDeliveryMetrics metrics) {
        this(config, Objects.requireNonNull(config, "config 不能为空").toConnectionFactory(), metrics);
    }

    /**
     * 使用自定义 {@link ConnectionFactory} 构造 RabbitMQ 旁路事件发布器（适用于复用宿主自定义 SSL/凭证工厂）。
     *
     * @param config            RabbitMQ 事件插件配置
     * @param connectionFactory AMQP 连接工厂
     * @param metrics           指标回调（可为空，默认 {@link EventDeliveryMetrics#noop()}）
     */
    public RabbitMqExecutionEventSink(RabbitMqEventConfig config,
                                      ConnectionFactory connectionFactory,
                                      EventDeliveryMetrics metrics) {
        this(config, new AmqpRabbitMqPublisher(config, connectionFactory), metrics, true);
    }

    /**
     * 使用自定义 {@link RabbitMqPublisher} 构造事件发布器（适用于无网络依赖单测或自定义传输适配）。
     *
     * @param config        RabbitMQ 事件插件配置
     * @param publisher     底层发布接缝实现
     * @param metrics       指标回调（可为空）
     * @param ownsPublisher 是否在 {@link #close()} 时释放 {@code publisher}
     */
    public RabbitMqExecutionEventSink(RabbitMqEventConfig config,
                                      RabbitMqPublisher publisher,
                                      EventDeliveryMetrics metrics,
                                      boolean ownsPublisher) {
        super(CHANNEL_NAME, Objects.requireNonNull(config, "config 不能为空").dispatchConfig(), metrics);
        this.config = config;
        this.publisher = Objects.requireNonNull(publisher, "publisher 不能为空");
        this.ownsPublisher = ownsPublisher;
        try {
            startDispatchers();
        } catch (RuntimeException | Error ex) {
            if (ownsPublisher) {
                closePublisherQuietly();
            }
            throw ex;
        }
    }

    public RabbitMqEventConfig config() {
        return config;
    }

    @Override
    protected void deliver(ExecutionEvent event) throws Exception {
        byte[] body = ExecutionEventJsonSerializer.toJson(event).getBytes(StandardCharsets.UTF_8);
        String routingKey = config.routingKeyTemplate().render(event);

        Map<String, Object> headers = new LinkedHashMap<>(8);
        putHeaderIfPresent(headers, HEADER_EVENT_TYPE, event.type() == null ? null : event.type().name());
        putHeaderIfPresent(headers, HEADER_TENANT_ID, event.tenantId());
        putHeaderIfPresent(headers, HEADER_WORKER_GROUP, event.workerGroup());
        putHeaderIfPresent(headers, HEADER_DEFINITION_KEY, event.definitionKey());
        putHeaderIfPresent(headers, HEADER_EXECUTION_ID, event.executionId());

        String messageId = buildMessageId(event);
        AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                .contentType(CONTENT_TYPE_JSON)
                .contentEncoding(StandardCharsets.UTF_8.name())
                .deliveryMode(config.persistent() ? DELIVERY_MODE_PERSISTENT : DELIVERY_MODE_TRANSIENT)
                .messageId(messageId)
                .timestamp(new Date(Math.max(0L, event.occurredAt())))
                .type(event.type() == null ? null : event.type().name())
                .appId(APP_ID)
                .headers(headers)
                .build();

        publisher.publish(config.exchange(), routingKey, properties, body);
    }

    @Override
    protected void closeResources() {
        if (ownsPublisher) {
            closePublisherQuietly();
        }
    }

    private void closePublisherQuietly() {
        try {
            publisher.close();
        } catch (RuntimeException ignored) {
            // 停机阶段兜底忽略底层关闭异常，确保宿主优雅退出
        }
    }

    private static String buildMessageId(ExecutionEvent event) {
        String execId = event.executionId() == null ? "" : event.executionId();
        String type = event.type() == null ? "" : event.type().name();
        return execId + ":" + type + ":" + event.attempt();
    }

    private static void putHeaderIfPresent(Map<String, Object> headers, String key, String value) {
        if (value != null && !value.isBlank()) {
            headers.put(key, value);
        }
    }
}
