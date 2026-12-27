package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 批量租约心跳续期请求，一次往返续期本节点全部活跃租约。
 *
 * @param nodeId       发起心跳的工作节点 ID
 * @param activeLeases 当前持有的活跃租约引用列表
 * @param renewUntil   续期目标 UTC 毫秒时间戳
 * @param heartbeatAt  当前心跳校准 UTC 毫秒时间戳（> 0 时服务端拒绝为已过期租约续命）
 * @author Ateng
 * @since 2026-12-27
 */
public record HeartbeatRequest(
        String nodeId,
        List<ExecutionLeaseRef> activeLeases,
        long renewUntil,
        long heartbeatAt
) {

    /**
     * 兼容历史 3 参构造器（未显式传递 {@code heartbeatAt} 时设为 {@code 0}）。
     */
    public HeartbeatRequest(String nodeId, List<ExecutionLeaseRef> activeLeases, long renewUntil) {
        this(nodeId, activeLeases, renewUntil, 0L);
    }

    /**
     * 单条租约 Fencing 引用凭证。
     *
     * @param executionId 执行实例 ID
     * @param attempt     1-based 尝试序号
     */
    public record ExecutionLeaseRef(String executionId, int attempt) {
    }
}
