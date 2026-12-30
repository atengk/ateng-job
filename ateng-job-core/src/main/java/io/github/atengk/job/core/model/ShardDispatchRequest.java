package io.github.atengk.job.core.model;

import java.util.List;
import java.util.Objects;

/**
 * {@code SHARD_MAP} 阶段经 {@code ExecutionTransport#dispatchShards} 提交的分批幂等拆片请求。
 *
 * <p>必须携带 {@code (mapExecutionId, leaseOwner, mapAttempt)} Fencing 凭证，防止失权僵尸 {@code SHARD_MAP}
 * 节点继续向父作业写入脏分片；单批按确定性 {@code (parentExecutionId, shardIndex)} 幂等去重。</p>
 *
 * @param parentExecutionId 所属父汇总执行 ID（{@code SHARD_PARENT}）
 * @param mapExecutionId    当前执行 {@code map()} 的 {@code SHARD_MAP} 实例 ID
 * @param leaseOwner        当前持有 {@code SHARD_MAP} 租约的节点 ID
 * @param mapAttempt        当前 {@code SHARD_MAP} 的尝试序号
 * @param shardTotal        本次拆片声明的总分片数（非负整数，{@code >= 0}）
 * @param items             本批待落盘分片列表（单批默认 500 片）
 * @param dispatchedAtMs    提交时刻 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardDispatchRequest(
        String parentExecutionId,
        String mapExecutionId,
        String leaseOwner,
        int mapAttempt,
        int shardTotal,
        List<ShardDispatchItem> items,
        long dispatchedAtMs
) {

    public ShardDispatchRequest {
        Objects.requireNonNull(parentExecutionId, "parentExecutionId 不能为空");
        Objects.requireNonNull(mapExecutionId, "mapExecutionId 不能为空");
        Objects.requireNonNull(leaseOwner, "leaseOwner 不能为空");
        if (mapAttempt < 1) {
            throw new IllegalArgumentException("mapAttempt 必须 >= 1");
        }
        if (shardTotal < 0) {
            throw new IllegalArgumentException("shardTotal 不能为负数");
        }
        items = items == null ? List.of() : List.copyOf(items);
    }
}
