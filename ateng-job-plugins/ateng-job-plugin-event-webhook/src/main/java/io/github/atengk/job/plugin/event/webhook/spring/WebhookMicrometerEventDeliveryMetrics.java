package io.github.atengk.job.plugin.event.webhook.spring;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ListableBeanFactory;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * Webhook 旁路事件通道脱离 Starter 独立使用时的 {@code Micrometer} 软依赖指标兜底桥接。
 *
 * <p>仅当容器中尚未注册共享 {@link EventDeliveryMetrics}（如未引入 {@code ateng-job-spring-boot-starter}）
 * 且类路径存在 {@code MeterRegistry} 时才由 {@link AtengJobWebhookEventAutoConfiguration} 通过静态入口按需触发加载，
 * 避免向容器注册多余 {@code EventDeliveryMetrics} Bean 引发多插件冲突或阻断宿主自定义覆盖。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class WebhookMicrometerEventDeliveryMetrics implements EventDeliveryMetrics {

    private final MeterRegistry meterRegistry;

    private WebhookMicrometerEventDeliveryMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry 不能为空");
    }

    static EventDeliveryMetrics resolveFromBeanFactory(ListableBeanFactory beanFactory) {
        MeterRegistry registry = beanFactory.getBeanProvider(MeterRegistry.class).getIfAvailable();
        return registry != null ? new WebhookMicrometerEventDeliveryMetrics(registry) : EventDeliveryMetrics.noop();
    }

    @Override
    public void registerQueueDepth(String channel, IntSupplier queueSizeSupplier) {
        if (queueSizeSupplier == null) {
            return;
        }
        Gauge.builder("ateng.job.event.queue.size", queueSizeSupplier, IntSupplier::getAsInt)
                .description("旁路事件异步有界队列当前排队深度")
                .tag("channel", safeTag(channel))
                .register(meterRegistry);
    }

    @Override
    public void onEnqueued(String channel, ExecutionEventType eventType) {
        Counter.builder("ateng.job.event.enqueued")
                .description("旁路事件成功入队总数")
                .tag("channel", safeTag(channel))
                .tag("event_type", safeEventType(eventType))
                .register(meterRegistry)
                .increment();
    }

    @Override
    public void onDelivered(String channel, ExecutionEventType eventType, long durationMs) {
        String channelTag = safeTag(channel);
        String typeTag = safeEventType(eventType);
        Timer.builder("ateng.job.event.delivery.duration")
                .description("旁路事件单次成功投递耗时分布")
                .tag("channel", channelTag)
                .tag("event_type", typeTag)
                .register(meterRegistry)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
        Counter.builder("ateng.job.event.delivered")
                .description("旁路事件成功投递总数")
                .tag("channel", channelTag)
                .tag("event_type", typeTag)
                .register(meterRegistry)
                .increment();
    }

    @Override
    public void onDroppedQueueFull(String channel, ExecutionEventType eventType) {
        recordDrop(channel, eventType, DROP_REASON_QUEUE_FULL);
    }

    @Override
    public void onDroppedFiltered(String channel, ExecutionEventType eventType) {
        recordDrop(channel, eventType, DROP_REASON_FILTERED);
    }

    @Override
    public void onDroppedClosed(String channel, ExecutionEventType eventType) {
        recordDrop(channel, eventType, DROP_REASON_CLOSED);
    }

    @Override
    public void onRetry(String channel, ExecutionEventType eventType, int attempt) {
        Counter.builder("ateng.job.event.retried")
                .description("旁路事件退避重试总次数")
                .tag("channel", safeTag(channel))
                .tag("event_type", safeEventType(eventType))
                .register(meterRegistry)
                .increment();
    }

    @Override
    public void onFailed(String channel, ExecutionEventType eventType, String reason) {
        Counter.builder("ateng.job.event.failed")
                .description("旁路事件最终投递失败总数")
                .tag("channel", safeTag(channel))
                .tag("event_type", safeEventType(eventType))
                .tag("reason", safeTag(reason))
                .register(meterRegistry)
                .increment();
    }

    private void recordDrop(String channel, ExecutionEventType eventType, String reason) {
        Counter.builder("ateng.job.event.dropped")
                .description("旁路事件降级或过滤丢弃总数")
                .tag("channel", safeTag(channel))
                .tag("event_type", safeEventType(eventType))
                .tag("reason", safeTag(reason))
                .register(meterRegistry)
                .increment();
    }

    private static String safeTag(String value) {
        return (value == null || value.isBlank()) ? "unknown" : value;
    }

    private static String safeEventType(ExecutionEventType type) {
        return type != null ? type.name() : "UNKNOWN";
    }
}
