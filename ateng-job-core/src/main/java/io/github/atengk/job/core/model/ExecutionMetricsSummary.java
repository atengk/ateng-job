package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 租户与数据域范围内的执行大盘聚合指标与时序桶快照。
 *
 * @param pendingActive     热表当前 {@code PENDING} 数量
 * @param runningActive     热表当前 {@code RUNNING} 数量
 * @param totalInWindow     时间窗内冷表执行总数
 * @param succeededInWindow 时间窗内 {@code SUCCEEDED} 数量
 * @param failedInWindow    时间窗内 {@code FAILED} 数量
 * @param cancelledInWindow 时间窗内 {@code CANCELLED} 数量
 * @param discardedInWindow 时间窗内 {@code DISCARDED} 数量
 * @param durationSumMs     时间窗内已进入终态且具备 {@code started_at}/{@code finished_at} 的累计耗时（毫秒）
 * @param durationCount     参与耗时均值计算的样本数量
 * @param buckets           等宽时间桶趋势列表
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionMetricsSummary(
        long pendingActive,
        long runningActive,
        long totalInWindow,
        long succeededInWindow,
        long failedInWindow,
        long cancelledInWindow,
        long discardedInWindow,
        long durationSumMs,
        long durationCount,
        List<ExecutionMetricBucket> buckets
) {

    public ExecutionMetricsSummary {
        buckets = buckets == null ? List.of() : List.copyOf(buckets);
    }

    public static ExecutionMetricsSummary empty() {
        return new ExecutionMetricsSummary(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of());
    }
}
