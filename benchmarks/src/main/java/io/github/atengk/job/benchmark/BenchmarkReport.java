package io.github.atengk.job.benchmark;

import java.util.List;

/**
 * 公开可复现性能基准测试报告结构化数据模型，覆盖硬件/容器环境声明与 4 组核心架构对比实测指标。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record BenchmarkReport(
        EnvironmentInfo environment,
        List<RdbmsBaselineRow> rdbmsBaselines,
        RedisWakeupComparison redisWakeup,
        List<HttpPullScaleRow> httpPullScaling,
        List<LogBackendRow> logBackends
) {

    /**
     * 硬件与容器运行环境声明，确保任何开源用户均可对照自身环境复现并评估基线差异。
     */
    public record EnvironmentInfo(
            String executedAtUtc,
            String osAndArch,
            int availableProcessors,
            String javaVersion,
            boolean virtualThreads,
            String workloadProfile,
            String containerStack
    ) {
    }

    /**
     * 第 1 组：纯 RDBMS（PostgreSQL / MySQL）吞吐与触发延迟基线单行指标。
     */
    public record RdbmsBaselineRow(
            String database,
            String claimStrategy,
            int jobCount,
            int workerConcurrency,
            double elapsedSec,
            double throughputJobsPerSec,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs,
            long duplicateExecutions
    ) {
    }

    /**
     * 第 2 组：Redis 唤醒单组运行样本（空轮询 QPS + 跨节点稀疏触发延迟分布）。
     */
    public record RedisWakeupSample(
            String modeLabel,
            double idlePollQps,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs
    ) {
    }

    /**
     * 第 2 组：开启 {@code ateng-job-plugin-wakeup-redis} 前后的对比结论（覆盖低延迟轮询、默认自适应轮询与 Redis 唤醒三档）。
     */
    public record RedisWakeupComparison(
            int triggerRounds,
            double idleWindowSec,
            int workerNodes,
            RedisWakeupSample dbLowLatencyPolling,
            RedisWakeupSample dbDefaultAdaptivePolling,
            RedisWakeupSample redisWakeupEnabled,
            double idlePollQpsReductionVsLowLatencyPct,
            double idlePollQpsReductionVsDefaultPct,
            double p99LatencyReductionVsDefaultPct
    ) {
    }

    /**
     * 第 3 组：跨库 {@code HttpPullTransport} 长轮询下不同远程节点数的水平扩展与中心资源开销记录。
     */
    public record HttpPullScaleRow(
            int remoteWorkerNodes,
            int totalWorkerSlots,
            int jobCount,
            double throughputJobsPerSec,
            double scalingFactor,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double serverHeapUsedMb,
            double serverCpuPercent
    ) {
    }

    /**
     * 第 4 组：高频日志场景下 JDBC 裁剪日志表 / Grafana Loki / MinIO S3 热缓冷归对比记录。
     */
    public record LogBackendRow(
            String backendName,
            long totalLines,
            double writeElapsedMs,
            double writeLinesPerSec,
            double querySingleExecutionMs,
            long remainingDbLogRows,
            double remainingDbTableKb,
            double objectStorageKb,
            String notes
    ) {
    }
}
