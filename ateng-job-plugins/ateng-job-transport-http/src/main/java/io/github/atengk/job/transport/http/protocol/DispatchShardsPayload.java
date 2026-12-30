package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.ShardDispatchItem;

import java.util.List;

/**
 * {@code POST /internal/worker/shards/dispatch} 动态切片 {@code SHARD_MAP} 分批幂等拆片提交载荷。
 *
 * <p>服务端忽略客户端本地时钟，统一使用 {@code DatabaseSyncedClock} 落盘；支持请求体 {@code gzip} 透明压缩与
 * {@code Idempotency-Key} 断网安全重放。</p>
 *
 * @param parentExecutionId 所属父汇总执行 ID（{@code SHARD_PARENT}）
 * @param mapExecutionId    当前持有租约的 {@code SHARD_MAP} 执行 ID
 * @param workerGroup       执行所属工作组
 * @param leaseOwner        持有租约的节点 ID
 * @param mapAttempt        {@code SHARD_MAP} 1-based 尝试序号
 * @param shardTotal        本次拆片总分片数
 * @param items             本批待落盘分片列表（默认每批 500 片）
 * @author Ateng
 * @since 2026-12-30
 */
public record DispatchShardsPayload(
        String parentExecutionId,
        String mapExecutionId,
        String workerGroup,
        String leaseOwner,
        int mapAttempt,
        int shardTotal,
        List<ShardDispatchItem> items
) {
    public DispatchShardsPayload {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
