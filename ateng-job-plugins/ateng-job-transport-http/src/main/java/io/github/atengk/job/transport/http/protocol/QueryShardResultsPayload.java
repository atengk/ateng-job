package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/shards/results} {@code SHARD_REDUCE} 阶段游标分页拉取分片结果请求载荷。
 *
 * @param parentExecutionId 父汇总执行实例 ID（{@code SHARD_PARENT}）
 * @param workerGroup       请求关联的工作组
 * @param afterShardIndex   起始游标（返回 {@code shardIndex > afterShardIndex} 的分片；首页传 {@code -1}）
 * @param limit             单页条数上限（默认 200，上限 1000）
 * @author Ateng
 * @since 2026-12-30
 */
public record QueryShardResultsPayload(
        String parentExecutionId,
        String workerGroup,
        int afterShardIndex,
        int limit
) {
}
