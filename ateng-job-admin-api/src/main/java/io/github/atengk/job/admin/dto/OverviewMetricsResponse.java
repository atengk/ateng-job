package io.github.atengk.job.admin.dto;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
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
        @JsonPropertyDescription("有效执行成功率（0.0-1.0）：SUCCEEDED / (SUCCEEDED + FAILED)，不含 CANCELLED 与 DISCARDED；无有效执行样本时返回 1.0")
        double successRate,
        double avgDurationMs,
        long onlineNodes,
        long offlineNodes,
        int totalNodeCapacity,
        int totalNodeActiveCount,
        List<ExecutionMetricBucket> trend
) {
}
