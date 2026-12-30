package io.github.atengk.job.core.model;

/**
 * {@code SHARD_MAP} 阶段结算时写入 {@code output_json} 的受控状态机元数据。
 *
 * <p>使数据库集中式状态机与跨库无业务代码中心（{@code ateng-job-server}）在不依赖本地
 * {@code ShardingJobHandler} 类的前提下，精确感知总分片数与是否需要派发 {@code SHARD_REDUCE} 阶段。</p>
 *
 * @param shardTotal    本次 {@code map()} 产出的总分片数（{@code >= 0}）
 * @param reduceEnabled 处理器是否启用了 {@code SHARD_REDUCE} 汇总阶段
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardMapMetadata(
        int shardTotal,
        boolean reduceEnabled
) {

    public ShardMapMetadata {
        if (shardTotal < 0) {
            throw new IllegalArgumentException("shardTotal 不能为负数");
        }
    }
}
