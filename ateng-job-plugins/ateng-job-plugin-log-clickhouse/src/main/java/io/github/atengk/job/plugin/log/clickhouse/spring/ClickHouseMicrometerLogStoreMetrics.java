package io.github.atengk.job.plugin.log.clickhouse.spring;

import io.github.atengk.job.plugin.log.clickhouse.ClickHouseLogStoreMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ListableBeanFactory;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * {@code ateng-job-plugin-log-clickhouse} 的可选 {@code Micrometer} 降级与批刷指标桥接实现。
 *
 * <p>仅当类路径存在 {@code MeterRegistry} 且宿主容器注册了实例时才通过静态方法按需加载，
 * 避免对无 {@code micrometer-core} 依赖的工程产生类加载报错。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
final class ClickHouseMicrometerLogStoreMetrics implements ClickHouseLogStoreMetrics {

    private final MeterRegistry registry;
    private final Counter enqueuedCounter;
    private final Counter flushedCounter;
    private final Counter retryCounter;
    private final Counter failedCounter;
    private final Counter droppedCounter;
    private final Counter truncatedCounter;
    private final Timer insertDurationTimer;

    private ClickHouseMicrometerLogStoreMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry 不能为空");
        this.enqueuedCounter = Counter.builder("ateng.job.log.clickhouse.enqueued")
                .description("ClickHouse 异步日志队列入队总行数")
                .register(registry);
        this.flushedCounter = Counter.builder("ateng.job.log.clickhouse.flushed")
                .description("ClickHouse INSERT 成功落盘总行数")
                .register(registry);
        this.retryCounter = Counter.builder("ateng.job.log.clickhouse.retried")
                .description("ClickHouse INSERT 瞬态退避重试总次数")
                .register(registry);
        this.failedCounter = Counter.builder("ateng.job.log.clickhouse.failed")
                .description("ClickHouse INSERT 最终写入失败降级总行数")
                .register(registry);
        this.droppedCounter = Counter.builder("ateng.job.log.clickhouse.dropped")
                .description("ClickHouse 有界队列背压丢弃总行数")
                .register(registry);
        this.truncatedCounter = Counter.builder("ateng.job.log.clickhouse.truncated")
                .description("ClickHouse 单次执行触发日志行上限截断总次数")
                .register(registry);
        this.insertDurationTimer = Timer.builder("ateng.job.log.clickhouse.insert.duration")
                .description("ClickHouse 单次批量 INSERT 请求耗时分布")
                .register(registry);
    }

    static ClickHouseLogStoreMetrics resolveFromBeanFactory(ListableBeanFactory beanFactory) {
        MeterRegistry meterRegistry = beanFactory.getBeanProvider(MeterRegistry.class).getIfAvailable();
        return meterRegistry != null
                ? new ClickHouseMicrometerLogStoreMetrics(meterRegistry)
                : ClickHouseLogStoreMetrics.noop();
    }

    @Override
    public void bindQueueSizeGauge(Supplier<Number> queueSizeSupplier) {
        if (queueSizeSupplier == null) {
            return;
        }
        Gauge.builder("ateng.job.log.clickhouse.queue.size", queueSizeSupplier)
                .description("ClickHouse 异步日志有界队列当前排队深度")
                .register(registry);
    }

    @Override
    public void onEnqueued(int rows) {
        if (rows > 0) {
            enqueuedCounter.increment(rows);
        }
    }

    @Override
    public void onInsertSuccess(int rows, long latencyNanos) {
        if (rows > 0) {
            flushedCounter.increment(rows);
        }
        insertDurationTimer.record(Math.max(0L, latencyNanos), TimeUnit.NANOSECONDS);
    }

    @Override
    public void onInsertRetry() {
        retryCounter.increment();
    }

    @Override
    public void onInsertFailure(int failedRows) {
        if (failedRows > 0) {
            failedCounter.increment(failedRows);
        }
    }

    @Override
    public void onQueueDropped(int droppedRows) {
        if (droppedRows > 0) {
            droppedCounter.increment(droppedRows);
        }
    }

    @Override
    public void onTruncated() {
        truncatedCounter.increment();
    }
}
