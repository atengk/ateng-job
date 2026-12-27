package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionMetricBucket;

import java.util.List;

/**
 * 大盘聚合 KPI 与时序趋势响应（{@code GET /overview/metrics}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record OverviewMetricsResponse(
        long fromMs,
        long toMs,
        long totalDefinitions,
        long enabledDefinitions,
        long disabledDefinitions,
        long unregisteredDefinitions,
        long pendingActive,
        long runningActive,
        long totalInWindow,
        long succeededInWindow,
        long failedInWindow,
        long cancelledInWindow,
        long discardedInWindow,
        double successRate,
        double avgDurationMs,
        long onlineNodes,
        long offlineNodes,
        int totalNodeCapacity,
        int totalNodeActiveCount,
        List<ExecutionMetricBucket> trend
) {
}
