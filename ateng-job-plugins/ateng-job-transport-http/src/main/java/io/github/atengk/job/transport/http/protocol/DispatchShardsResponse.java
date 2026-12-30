package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/shards/dispatch} 动态切片分批拆片提交响应载荷。
 *
 * @param accepted       是否通过 {@code SHARD_MAP} 租约 Fencing 并完成落盘；失权或父作业取消时为 {@code false}
 * @param insertedCount  本次实际新建入库的子分片数量
 * @param skippedCount   命中幂等唯一键跳过写入的子分片数量
 * @param serverNowMs    服务端权威 {@code DatabaseSyncedClock} UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record DispatchShardsResponse(
        boolean accepted,
        int insertedCount,
        int skippedCount,
        long serverNowMs
) {
}
