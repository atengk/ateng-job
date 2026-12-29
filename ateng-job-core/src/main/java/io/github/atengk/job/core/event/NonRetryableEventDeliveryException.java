package io.github.atengk.job.core.event;

/**
 * 标示旁路事件投递遭遇确定性不可重试故障的异常。
 *
 * <p>适用于防 SSRF 护栏拦截、Webhook 目标返回非 408/429 的 4xx 拒绝响应、
 * Kafka 非法 Topic/鉴权失败/消息超限等即使重试也必然失败的场景。
 * {@link AsyncExecutionEventSink} 捕获该异常后会立即终止重试并记为失败，避免无效退避阻塞有界队列。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public class NonRetryableEventDeliveryException extends Exception {

    private static final long serialVersionUID = 1L;

    public NonRetryableEventDeliveryException(String message) {
        super(message);
    }

    public NonRetryableEventDeliveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
