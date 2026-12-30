package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.JobExecutionStatus;

import java.util.List;

/**
 * 动态切片父汇总执行（{@code SHARD_PARENT}）实时聚合进度、状态分布统计与分页分片列表响应
 * （{@code GET /executions/{id}/shards}）。
 *
 * @param parentExecutionId      父汇总执行实例 ID
 * @param parentStatus           父汇总当前执行状态
 * @param parentExecutionKind    父汇总结构分类（恒为 {@code SHARD_PARENT}）
 * @param resumedFromExecutionId 若本次父作业由「续跑失败分片」派生，记录来源父执行 ID；否则为空
 * @param totalShards            全量总分片数（不因状态筛选失真）
 * @param pending                全量处于 {@code PENDING} 态的分片数
 * @param running                全量处于 {@code RUNNING} 态的分片数
 * @param succeeded              全量处于 {@code SUCCEEDED} 态的分片数
 * @param failed                 全量处于 {@code FAILED} 态的分片数
 * @param cancelled              全量处于 {@code CANCELLED} 态的分片数
 * @param discarded              全量处于 {@code DISCARDED} 态的分片数
 * @param completed              全量已进入终态的分片数
 * @param progressPercent        全量已完成百分比（{@code 0.0..100.0}）
 * @param page                   当前 1-based 页码
 * @param size                   每页条数
 * @param total                  符合当前状态筛选条件的分片总数
 * @param items                  当前页按 {@code shardIndex ASC} 升序排列的分片明细列表
 * @author Ateng
 * @since 2026-12-30
 */
public record ExecutionShardsResponse(
        String parentExecutionId,
        JobExecutionStatus parentStatus,
        ExecutionKind parentExecutionKind,
        String resumedFromExecutionId,
        int totalShards,
        int pending,
        int running,
        int succeeded,
        int failed,
        int cancelled,
        int discarded,
        int completed,
        double progressPercent,
        int page,
        int size,
        long total,
        List<JobExecutionResponse> items
) {

    public ExecutionShardsResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
