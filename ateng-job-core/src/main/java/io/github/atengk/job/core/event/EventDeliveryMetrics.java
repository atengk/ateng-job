package io.github.atengk.job.core.event;

import io.github.atengk.job.core.model.ExecutionEventType;

import java.util.function.IntSupplier;

/**
 * 接缝四旁路事件通道可观测指标回调 SPI（纯 JDK 零第三方监控依赖）。
 *
 * <p>内核层与各旁路事件插件通过本接口上报入队、成功投递、耗时、重试、降级丢弃与失败计数，
 * 以及有界内存队列实时水位；Spring Boot 宿主存在 {@code Micrometer} 时由插件自动装配层
 * 软桥接至 {@code MeterRegistry}，无监控依赖时默认回落至 {@link #noop()}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public interface EventDeliveryMetrics {

    /**
     * 队列满导致的背压降级丢弃原因标签。
     */
    String DROP_REASON_QUEUE_FULL = "queue_full";

    /**
     * 未命中事件类型白名单被过滤丢弃原因标签。
     */
    String DROP_REASON_FILTERED = "filtered";

    /**
     * 通道已关闭或停机排空超时丢弃原因标签。
     */
    String DROP_REASON_CLOSED = "closed";

    /**
     * 重试耗尽失败原因标签。
     */
    String FAIL_REASON_EXHAUSTED = "exhausted";

    /**
     * 确定性不可重试失败（如 SSRF 拦截、HTTP 4xx 非 408/429、Topic 非法）原因标签。
     */
    String FAIL_REASON_NON_RETRYABLE = "non_retryable";

    /**
     * 派发线程在关停阶段被中断的失败原因标签。
     */
    String FAIL_REASON_INTERRUPTED = "interrupted";

    /**
     * 返回空操作指标实现。
     *
     * @return 无副作用的默认指标实现
     */
    static EventDeliveryMetrics noop() {
        return NoopEventDeliveryMetrics.INSTANCE;
    }

    /**
     * 注册指定事件通道的有界内存队列当前水位观测器。
     *
     * @param channel           通道名称（如 {@code webhook}、{@code kafka}）
     * @param queueSizeSupplier 返回当前排队事件数的非阻塞提供器
     */
    default void registerQueueDepth(String channel, IntSupplier queueSizeSupplier) {
    }

    /**
     * 事件成功进入有界异步队列时触发。
     *
     * @param channel   通道名称
     * @param eventType 事件类型
     */
    default void onEnqueued(String channel, ExecutionEventType eventType) {
    }

    /**
     * 事件成功投递至下游目标时触发。
     *
     * @param channel    通道名称
     * @param eventType  事件类型
     * @param durationMs 单次成功投递耗时（毫秒，不小于 0）
     */
    default void onDelivered(String channel, ExecutionEventType eventType, long durationMs) {
    }

    /**
     * 队列已满触发非阻塞降级丢弃时触发。
     *
     * @param channel   通道名称
     * @param eventType 事件类型
     */
    default void onDroppedQueueFull(String channel, ExecutionEventType eventType) {
    }

    /**
     * 事件未命中类型白名单被过滤时触发。
     *
     * @param channel   通道名称
     * @param eventType 事件类型
     */
    default void onDroppedFiltered(String channel, ExecutionEventType eventType) {
    }

    /**
     * 通道处于关闭态或停机排空超时丢弃事件时触发。
     *
     * @param channel   通道名称
     * @param eventType 事件类型
     */
    default void onDroppedClosed(String channel, ExecutionEventType eventType) {
    }

    /**
     * 下游投递遇到可重试异常并准备进入退避重试时触发。
     *
     * @param channel   通道名称
     * @param eventType 事件类型
     * @param attempt   当前失败的 1-based 尝试序号
     */
    default void onRetry(String channel, ExecutionEventType eventType, int attempt) {
    }

    /**
     * 事件投递最终失败放弃时触发。
     *
     * @param channel   通道名称
     * @param eventType 事件类型
     * @param reason    失败分类标签（{@code exhausted} / {@code non_retryable} / {@code interrupted}）
     */
    default void onFailed(String channel, ExecutionEventType eventType, String reason) {
    }

    /**
     * 无副作用默认单例实现。
     */
    enum NoopEventDeliveryMetrics implements EventDeliveryMetrics {
        INSTANCE
    }
}
