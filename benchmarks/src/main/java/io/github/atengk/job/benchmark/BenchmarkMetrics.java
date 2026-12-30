package io.github.atengk.job.benchmark;

import java.util.Arrays;

/**
 * 压测指标统计工具：提供无偏差百分位延迟（P50 / P95 / P99 / Max）、吞吐量、空轮询降幅与水平扩展倍率计算。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class BenchmarkMetrics {

    private BenchmarkMetrics() {
    }

    /**
     * 不可变延迟与吞吐统计快照。
     *
     * @param sampleCount      延迟样本数
     * @param throughputPerSec 吞吐量（ops/sec 或 jobs/sec）
     * @param p50Ms            P50 延迟（毫秒）
     * @param p95Ms            P95 延迟（毫秒）
     * @param p99Ms            P99 延迟（毫秒）
     * @param maxMs            最大延迟（毫秒）
     */
    public record LatencyStats(
            int sampleCount,
            double throughputPerSec,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs
    ) {
    }

    /**
     * 根据原始纳秒级延迟样本数组与总耗时计算吞吐量及 P50/P95/P99/Max 毫秒分布。
     *
     * @param latencyNanos 延迟样本数组（纳秒，允许未排序，内部复制排序不修改入参）
     * @param totalOps     完成总操作数
     * @param elapsedNanos 总耗时（纳秒）
     * @return 延迟与吞吐统计对象
     */
    public static LatencyStats computeLatency(long[] latencyNanos, long totalOps, long elapsedNanos) {
        double throughput = elapsedNanos <= 0L ? 0.0 : (totalOps * 1_000_000_000.0) / elapsedNanos;
        if (latencyNanos == null || latencyNanos.length == 0) {
            return new LatencyStats(0, throughput, 0.0, 0.0, 0.0, 0.0);
        }
        long[] sorted = Arrays.copyOf(latencyNanos, latencyNanos.length);
        Arrays.sort(sorted);
        return new LatencyStats(
                sorted.length,
                throughput,
                nanosToMs(percentileNearestRank(sorted, 0.50)),
                nanosToMs(percentileNearestRank(sorted, 0.95)),
                nanosToMs(percentileNearestRank(sorted, 0.99)),
                nanosToMs(sorted[sorted.length - 1])
        );
    }

    /**
     * 计算优化后相对基线的降幅百分比（例如空轮询 QPS 或触发 P99 降幅）。
     *
     * @param baseline  基线指标值（必须大于 0 才有意义）
     * @param optimized 优化后指标值
     * @return 降幅百分比（0.0 ~ 100.0；若基线非正数返回 0.0）
     */
    public static double percentReduction(double baseline, double optimized) {
        if (baseline <= 0.0 || !Double.isFinite(baseline) || !Double.isFinite(optimized)) {
            return 0.0;
        }
        return ((baseline - optimized) / baseline) * 100.0;
    }

    /**
     * 计算多节点相对单节点基线的吞吐水平扩展倍率。
     *
     * @param singleNodeThroughput 单节点吞吐（jobs/sec）
     * @param multiNodeThroughput  多节点吞吐（jobs/sec）
     * @return 扩展倍率（基线非正数时返回 0.0）
     */
    public static double scalingFactor(double singleNodeThroughput, double multiNodeThroughput) {
        if (singleNodeThroughput <= 0.0
                || !Double.isFinite(singleNodeThroughput)
                || !Double.isFinite(multiNodeThroughput)) {
            return 0.0;
        }
        return multiNodeThroughput / singleNodeThroughput;
    }

    private static long percentileNearestRank(long[] sorted, double p) {
        int index = (int) Math.ceil(p * sorted.length) - 1;
        int clamped = Math.max(0, Math.min(sorted.length - 1, index));
        return Math.max(0L, sorted[clamped]);
    }

    private static double nanosToMs(long nanos) {
        return nanos / 1_000_000.0;
    }
}
