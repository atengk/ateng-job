package io.github.atengk.job.plugin.event.rocketmq;

import io.github.atengk.job.core.event.AsyncExecutionEventSink;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.event.ExecutionEventJsonSerializer;
import io.github.atengk.job.core.model.ExecutionEvent;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 接缝四 Apache RocketMQ 5.x 旁路事件发布插件实现（基于官方 Shaded {@code rocketmq-client-java}，零 {@code synchronized}）。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li>继承 {@link AsyncExecutionEventSink}，确保 {@code onEvent} 在有界队列满或 RocketMQ 5.x Proxy 宕机时
 *       微秒级非阻塞降级返回，绝不阻塞核心调度与终态结算链路；</li>
 *   <li>后台派发线程将 {@link ExecutionEvent} 序列化为标准 UTF-8 JSON，将事件类型映射为消息 Tag、
 *       将 {@code executionId} 设为消息 Key，并附加 5 项规范消息属性（事件类型、租户、工作组、定义键与执行 ID）；</li>
 *   <li>底层默认由 {@link DefaultRocketMqPublisher} 面向 RocketMQ 5.x Proxy gRPC 端口完成懒建连与有界异步发送
 *       （不直连 RocketMQ 4.x NameServer），停机时安全释放底层资源。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RocketMqExecutionEventSink extends AsyncExecutionEventSink {

    /**
     * 指标与日志中的通道名称标识。
     */
    public static final String CHANNEL_NAME = "rocketmq";

    public static final String PROPERTY_EVENT_TYPE = "ateng-job-event-type";
    public static final String PROPERTY_TENANT_ID = "ateng-job-tenant-id";
    public static final String PROPERTY_WORKER_GROUP = "ateng-job-worker-group";
    public static final String PROPERTY_DEFINITION_KEY = "ateng-job-definition-key";
    public static final String PROPERTY_EXECUTION_ID = "ateng-job-execution-id";

    private final RocketMqEventConfig config;
    private final RocketMqPublisher publisher;
    private final boolean ownsPublisher;

    public RocketMqExecutionEventSink(RocketMqEventConfig config) {
        this(config, EventDeliveryMetrics.noop());
    }

    public RocketMqExecutionEventSink(RocketMqEventConfig config, EventDeliveryMetrics metrics) {
        this(config, new DefaultRocketMqPublisher(config), metrics, true);
    }

    /**
     * 使用自定义 {@link RocketMqPublisher} 构造事件发布器（适用于无网络单测或外部自定义传输实现）。
     *
     * @param config        RocketMQ 5.x 事件插件配置
     * @param publisher     底层发布接缝实现
     * @param metrics       指标回调（可为空，默认 {@link EventDeliveryMetrics#noop()}）
     * @param ownsPublisher 是否在 {@link #close()} 时关闭 {@code publisher}
     */
    public RocketMqExecutionEventSink(RocketMqEventConfig config,
                                      RocketMqPublisher publisher,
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

    public RocketMqEventConfig config() {
        return config;
    }

    @Override
    protected void deliver(ExecutionEvent event) throws Exception {
        byte[] body = ExecutionEventJsonSerializer.toJson(event).getBytes(StandardCharsets.UTF_8);
        String tag = config.resolveTag(event.type());
        String key = event.executionId();

        Map<String, String> properties = new LinkedHashMap<>(8);
        putIfPresent(properties, PROPERTY_EVENT_TYPE, event.type() == null ? null : event.type().name());
        putIfPresent(properties, PROPERTY_TENANT_ID, event.tenantId());
        putIfPresent(properties, PROPERTY_WORKER_GROUP, event.workerGroup());
        putIfPresent(properties, PROPERTY_DEFINITION_KEY, event.definitionKey());
        putIfPresent(properties, PROPERTY_EXECUTION_ID, event.executionId());

        publisher.publish(config.topic(), tag, key, properties, body);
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
            // 停机阶段兜底忽略底层关闭异常，避免拖慢容器关闭
        }
    }

    private static void putIfPresent(Map<String, String> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }
}
