package io.github.atengk.job.core.model;

/**
 * {@code ExecutionTransport#dispatchShards} 分批幂等拆片提交结果。
 *
 * @param accepted       是否通过 {@code SHARD_MAP} 租约 Fencing 与父状态校验；为 {@code false} 表示失权或父已取消
 * @param insertedCount  本次实际新落盘的子分片数量
 * @param duplicateCount 按 {@code (parent_execution_id, shard_index)} 幂等跳过的已存在分片数量
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardDispatchResult(
        boolean accepted,
        int insertedCount,
        int duplicateCount
) {

    public static ShardDispatchResult rejected() {
        return new ShardDispatchResult(false, 0, 0);
    }

    public static ShardDispatchResult accepted(int insertedCount, int duplicateCount) {
        return new ShardDispatchResult(true, Math.max(0, insertedCount), Math.max(0, duplicateCount));
    }
}
