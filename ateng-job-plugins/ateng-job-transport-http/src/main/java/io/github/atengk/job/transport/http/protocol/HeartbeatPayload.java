package io.github.atengk.job.transport.http.protocol;

import io.github.atengk.job.core.model.HeartbeatRequest;

import java.util.List;

/**
 * {@code POST /internal/worker/heartbeat} 批量活跃租约续期请求载荷。
 *
 * <p>仅携带相对续期时长 {@code leaseDurationMs}，由服务端依据 {@code DatabaseSyncedClock} 计算新的
 * {@code lease_until} 并拦截已过期租约续命。</p>
 *
 * @param nodeId          工作节点 ID
 * @param workerGroup     目标工作组
 * @param activeLeases    在途活跃租约引用列表
 * @param leaseDurationMs 期望续期时长（毫秒；{@code <= 0} 时使用服务端默认租约时长）
 * @author Ateng
 * @since 2026-12-29
 */
public record HeartbeatPayload(
        String nodeId,
        String workerGroup,
        List<HeartbeatRequest.ExecutionLeaseRef> activeLeases,
        long leaseDurationMs
) {
    public HeartbeatPayload {
        activeLeases = activeLeases == null ? List.of() : List.copyOf(activeLeases);
    }
}
