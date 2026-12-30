package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Objects;

/**
 * 动态切片父汇总执行（{@code SHARD_PARENT}）的实时进度聚合统计与分页分片列表快照。
 *
 * <p>供 {@link io.github.atengk.job.core.client.JobClient#findShardExecutions} 与远程 {@code HttpJobClient}
 * 对称返回：其中 {@code summary} 反映该父作业下全部分片（不因状态筛选失真）的实时聚合状态分布，
 * {@code items} 与 {@code total} 反映按当前筛选条件分页命中的 {@code SHARD_TASK} 子分片记录。</p>
 *
 * @param parentExecutionId      父汇总执行实例 ID
 * @param parentStatus           父汇总当前状态
 * @param resumedFromExecutionId 若本次父作业由「续跑失败分片」派生，记录来源父执行 ID；否则为空
 * @param summary                全量分片实时聚合进度与各状态统计
 * @param progressPercent        全量已完成百分比（{@code 0.0..100.0}）
 * @param page                   当前 1-based 页码
 * @param size                   每页条数
 * @param total                  符合当前状态筛选条件的分片总数
 * @param items                  当前页按 {@code shardIndex ASC} 升序排列的分片执行记录
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardExecutionPage(
        String parentExecutionId,
        JobExecutionStatus parentStatus,
        String resumedFromExecutionId,
        ShardSummaryStats summary,
        double progressPercent,
        int page,
        int size,
        long total,
        List<JobExecution> items
) {

    public ShardExecutionPage {
        Objects.requireNonNull(parentExecutionId, "parentExecutionId 不能为空");
        Objects.requireNonNull(parentStatus, "parentStatus 不能为空");
        summary = summary != null ? summary : ShardSummaryStats.empty();
        progressPercent = Math.max(0.0, Math.min(100.0, progressPercent));
        page = Math.max(1, page);
        size = Math.max(1, size);
        total = Math.max(0L, total);
        items = items == null ? List.of() : List.copyOf(items);
    }

    /**
     * 基于父执行、聚合统计与分页分片列表构造 {@link ShardExecutionPage}。
     */
    public static ShardExecutionPage of(JobExecution parent,
                                        ShardSummaryStats summary,
                                        PageResult<JobExecution> shardPage) {
        Objects.requireNonNull(parent, "parent 不能为空");
        ShardSummaryStats safeSummary = summary != null ? summary : ShardSummaryStats.empty();
        PageResult<JobExecution> safePage = shardPage != null ? shardPage : PageResult.empty(1, ShardExecutionQuery.DEFAULT_SIZE);
        double progress = computeProgressPercent(parent, safeSummary);
        return new ShardExecutionPage(
                parent.id(),
                parent.status(),
                parent.resumedFromExecutionId(),
                safeSummary,
                progress,
                safePage.page(),
                safePage.size(),
                safePage.total(),
                safePage.items()
        );
    }

    /**
     * 计算面向监控与控制面展示的动态切片完成百分比：
     * <ul>
     *   <li>尚未拆片产出子分片且父实例仍在活跃期（{@code PENDING}/{@code RUNNING}）时返回 {@code 0.0}；</li>
     *   <li>父实例已进入终态且 0 分片时返回 {@code 100.0}；</li>
     *   <li>其余场景按 {@code summary.progressPercent()} 返回 {@code 0.0..100.0}。</li>
     * </ul>
     */
    public static double computeProgressPercent(JobExecution parent, ShardSummaryStats summary) {
        ShardSummaryStats safeSummary = summary != null ? summary : ShardSummaryStats.empty();
        if (safeSummary.total() <= 0) {
            return (parent != null && parent.status().isTerminal()) ? 100.0 : 0.0;
        }
        return safeSummary.progressPercent();
    }
}
