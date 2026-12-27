package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 批量租约心跳续期请求，一次往返续期本节点全部活跃租约。
 *
 * @param nodeId       发起心跳的工作节点 ID
 * @param activeLeases 当前持有的活跃租约引用列表
 * @param renewUntil   续期目标 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-27
 */
public record HeartbeatRequest(
        String nodeId,
        List<ExecutionLeaseRef> activeLeases,
        long renewUntil
) {

    /**
     * 单条租约 Fencing 引用凭证。
     *
     * @param executionId 执行实例 ID
     * @param attempt     1-based 尝试序号
     */
    public record ExecutionLeaseRef(String executionId, int attempt) {
    }
}
