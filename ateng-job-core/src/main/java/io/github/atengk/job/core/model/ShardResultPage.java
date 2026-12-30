package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@code ExecutionTransport#queryShardResults} 返回的游标分页结果页。
 *
 * @param items               按 {@code shardIndex ASC} 升序排列的当前页分片结果列表
 * @param nextAfterShardIndex 下一页游标起点（为空页时保持请求入参游标，非空时取末项 {@code shardIndex}）
 * @param hasMore             是否仍存在后续分片结果页
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardResultPage(
        List<ShardResultItem> items,
        int nextAfterShardIndex,
        boolean hasMore
) {

    public ShardResultPage {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static ShardResultPage empty(int afterShardIndex) {
        return new ShardResultPage(List.of(), afterShardIndex, false);
    }
}
