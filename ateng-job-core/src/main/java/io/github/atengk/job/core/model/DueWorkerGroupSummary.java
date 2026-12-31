package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * 热表 {@code ateng_job_execution_active} 中单个 {@code WorkerGroup} 已到期且可被 Worker 认领的
 * {@code PENDING} 执行摘要指纹。
 *
 * <p>用于调度器周期唤醒扫描：按工作组聚合可彻底避免某一积压工作组拖死其他工作组的队头饥饿，
 * 同时通过数量、边界 ID、到期时间跨度与乐观锁版本之和构成变更指纹，既能对新增到期、改期、重试
 * 与替换实现亚扫描周期即时唤醒，又能对无在线节点或满载排队导致的持续滞留实施防风暴节流。</p>
 *
 * @param workerGroup    目标工作组名称
 * @param pendingCount   当前已到期可认领的 {@code PENDING} 实例数
 * @param minExecutionId 当前到期集合中最小执行 ID
 * @param maxExecutionId 当前到期集合中最大执行 ID
 * @param minScheduledAt 当前到期集合中最早计划触发时间戳（UTC 毫秒）
 * @param maxScheduledAt 当前到期集合中最晚计划触发时间戳（UTC 毫秒）
 * @param versionSum     当前到期集合的乐观锁 {@code version} 之和（感知改期/重试/回收变化）
 * @author Ateng
 * @since 2026-12-31
 */
public record DueWorkerGroupSummary(
        String workerGroup,
        long pendingCount,
        String minExecutionId,
        String maxExecutionId,
        long minScheduledAt,
        long maxScheduledAt,
        long versionSum
) {

    public DueWorkerGroupSummary {
        Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
    }
}
