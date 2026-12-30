package io.github.atengk.job.core.model;

/**
 * {@code SHARD_MAP} 分批提交给存储/中心的单个子分片规格。
 *
 * @param shardIndex     0-based 确定性分片序号（用于 {@code (parent_execution_id, shard_index)} 幂等防重）
 * @param paramsSnapshot 单分片序列化后的 JSON 入参快照，可为空
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardDispatchItem(
        int shardIndex,
        String paramsSnapshot
) {

    public ShardDispatchItem {
        if (shardIndex < 0) {
            throw new IllegalArgumentException("shardIndex 不能为负数");
        }
    }
}
