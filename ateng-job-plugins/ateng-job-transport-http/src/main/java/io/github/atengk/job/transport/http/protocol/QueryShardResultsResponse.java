package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ShardResultItem;

import java.util.List;

/**
 * {@code POST /internal/worker/shards/results} 游标分页分片结果响应载荷。
 *
 * @param items               按 {@code shardIndex ASC} 排序的当前页分片结果列表
 * @param nextAfterShardIndex 下一页游标起点
 * @param hasMore             是否还有后续页
 * @param serverNowMs         服务端权威 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record QueryShardResultsResponse(
        List<ShardResultItem> items,
        int nextAfterShardIndex,
        boolean hasMore,
        long serverNowMs
) {
    public QueryShardResultsResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
