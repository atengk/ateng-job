package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/shards/summary} 读取父汇总各状态分片统计摘要请求载荷。
 *
 * @param parentExecutionId 父汇总执行实例 ID（{@code SHARD_PARENT}）
 * @param workerGroup       请求关联的工作组
 * @author Ateng
 * @since 2026-12-30
 */
public record GetShardSummaryPayload(
        String parentExecutionId,
        String workerGroup
) {
}
