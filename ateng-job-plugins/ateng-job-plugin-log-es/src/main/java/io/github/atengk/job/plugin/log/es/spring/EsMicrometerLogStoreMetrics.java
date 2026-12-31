package io.github.atengk.job.plugin.log.es.spring;

import io.github.atengk.job.plugin.log.es.EsLogStoreMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ListableBeanFactory;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * {@code ateng-job-plugin-log-es} 的可选 {@code Micrometer} 降级与批刷指标桥接实现。
 *
 * <p>仅当类路径存在 {@code MeterRegistry} 且宿主容器注册了实例时才通过静态方法按需加载，
 * 避免对无 {@code micrometer-core} 依赖的工程产生类加载报错。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
final class EsMicrometerLogStoreMetrics implements EsLogStoreMetrics {

    private final MeterRegistry registry;
    private final Counter enqueuedCounter;
    private final Counter flushedCounter;
    private final Counter retryCounter;
    private final Counter failedCounter;
    private final Counter droppedCounter;
    private final Counter truncatedCounter;
    private final Timer bulkDurationTimer;

    private EsMicrometerLogStoreMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry 不能为空");
        this.enqueuedCounter = Counter.builder("ateng.job.log.es.enqueued")
                .description("ES/OpenSearch 异步日志队列入队总文档数")
                .register(registry);
        this.flushedCounter = Counter.builder("ateng.job.log.es.flushed")
                .description("ES/OpenSearch _bulk 成功落盘总文档数")
                .register(registry);
        this.retryCounter = Counter.builder("ateng.job.log.es.retried")
                .description("ES/OpenSearch _bulk 瞬态退避重试总次数")
                .register(registry);
        this.failedCounter = Counter.builder("ateng.job.log.es.failed")
                .description("ES/OpenSearch _bulk 最终写入失败降级总文档数")
                .register(registry);
        this.droppedCounter = Counter.builder("ateng.job.log.es.dropped")
                .description("ES/OpenSearch 有界队列背压丢弃总文档数")
                .register(registry);
        this.truncatedCounter = Counter.builder("ateng.job.log.es.truncated")
                .description("ES/OpenSearch 单次执行触发日志行上限截断总次数")
                .register(registry);
        this.bulkDurationTimer = Timer.builder("ateng.job.log.es.bulk.duration")
                .description("ES/OpenSearch 单次 _bulk 请求耗时分布")
                .register(registry);
    }

    static EsLogStoreMetrics resolveFromBeanFactory(ListableBeanFactory beanFactory) {
        MeterRegistry meterRegistry = beanFactory.getBeanProvider(MeterRegistry.class).getIfAvailable();
        return meterRegistry != null ? new EsMicrometerLogStoreMetrics(meterRegistry) : EsLogStoreMetrics.noop();
    }

    @Override
    public void bindQueueSizeGauge(Supplier<Number> queueSizeSupplier) {
        if (queueSizeSupplier == null) {
            return;
        }
        Gauge.builder("ateng.job.log.es.queue.size", queueSizeSupplier)
                .description("ES/OpenSearch 异步日志有界队列当前排队深度")
                .register(registry);
    }

    @Override
    public void onEnqueued(int docs) {
        if (docs > 0) {
            enqueuedCounter.increment(docs);
        }
    }

    @Override
    public void onBulkSuccess(int docs, long latencyNanos) {
        if (docs > 0) {
            flushedCounter.increment(docs);
        }
        bulkDurationTimer.record(Math.max(0L, latencyNanos), TimeUnit.NANOSECONDS);
    }

    @Override
    public void onBulkRetry() {
        retryCounter.increment();
    }

    @Override
    public void onBulkFailure(int failedDocs) {
        if (failedDocs > 0) {
            failedCounter.increment(failedDocs);
        }
    }

    @Override
    public void onQueueDropped(int droppedDocs) {
        if (droppedDocs > 0) {
            droppedCounter.increment(droppedDocs);
        }
    }

    @Override
    public void onTruncated() {
        truncatedCounter.increment();
    }
}
