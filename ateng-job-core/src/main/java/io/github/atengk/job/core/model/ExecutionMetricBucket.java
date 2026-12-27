package io.github.atengk.job.core.model;

/**
 * 大盘时序趋势单个时间桶的聚合统计。
 *
 * @param bucketStartMs 桶起始 UTC 毫秒时间戳（闭区间）
 * @param bucketEndMs   桶截止 UTC 毫秒时间戳（开区间，最后一桶为闭区间）
 * @param total         桶内总执行实例数
 * @param succeeded     成功数
 * @param failed        失败数
 * @param cancelled     取消数
 * @param discarded     丢弃数
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionMetricBucket(
        long bucketStartMs,
        long bucketEndMs,
        long total,
        long succeeded,
        long failed,
        long cancelled,
        long discarded
) {
}
