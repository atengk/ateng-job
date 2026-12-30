package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ShardSummaryStats;

/**
 * {@code POST /internal/worker/shards/summary} 父汇总分片状态统计响应载荷。
 *
 * @param summary     分片各状态统计快照
 * @param serverNowMs 服务端权威 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record GetShardSummaryResponse(
        ShardSummaryStats summary,
        long serverNowMs
) {
}
