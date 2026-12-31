package io.github.atengk.job.plugin.log.es;

import java.util.function.Supplier;

/**
 * {@link EsJobLogStore} 零硬依赖异步批刷与降级可观测指标回调接口。
 *
 * <p>核心实现零 Micrometer 硬依赖；Spring Boot 环境中若存在 {@code MeterRegistry}，
 * 自动装配层将按需桥接暴露 {@code ateng.job.log.es.*} 指标，缺失 {@code micrometer-core}
 * 时自动回退为 {@link #noop()}。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
public interface EsLogStoreMetrics {

    EsLogStoreMetrics NOOP = new EsLogStoreMetrics() {
    };

    static EsLogStoreMetrics noop() {
        return NOOP;
    }

    /** 绑定当前异步刷写缓冲队列水位 Gauge。 */
    default void bindQueueSizeGauge(Supplier<Number> queueSizeSupplier) {
    }

    /** 记录成功入队待刷写的日志条数。 */
    default void onEnqueued(int docs) {
    }

    /** 记录单次 {@code _bulk} 成功写入的文档数与耗时（纳秒）。 */
    default void onBulkSuccess(int docs, long latencyNanos) {
    }

    /** 记录单次 {@code _bulk} 触发瞬态退避重试。 */
    default void onBulkRetry() {
    }

    /** 记录 {@code _bulk} 重试耗尽或遇不可重试错误而降级放弃的文档数。 */
    default void onBulkFailure(int failedDocs) {
    }

    /** 记录因有界缓冲队列满而背压丢弃的文档数。 */
    default void onQueueDropped(int droppedDocs) {
    }

    /** 记录触发单次执行 50,000 行日志软上限截断次数。 */
    default void onTruncated() {
    }

    /**
     * 线程安全只读运行统计快照（供纯 Java 调用方及测试断言观测）。
     */
    record StatsSnapshot(
            long enqueuedDocs,
            long flushedDocs,
            long bulkRequests,
            long retryCount,
            long failedDocs,
            long droppedDocs,
            long truncatedExecutions,
            int pendingQueueSize
    ) {
    }
}
