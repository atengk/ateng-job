package io.github.atengk.job.transport.http.protocol;

import java.util.List;

/**
 * {@code POST /internal/worker/heartbeat} 批量租约心跳响应载荷。
 *
 * @param cancelledIds 收到协作式取消信号的执行实例 ID 列表
 * @param lostLeaseIds 已过期或已被其他节点接管的失权执行实例 ID 列表
 * @param serverNowMs  服务端权威 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record HeartbeatResultPayload(
        List<String> cancelledIds,
        List<String> lostLeaseIds,
        long serverNowMs
) {
    public HeartbeatResultPayload {
        cancelledIds = cancelledIds == null ? List.of() : List.copyOf(cancelledIds);
        lostLeaseIds = lostLeaseIds == null ? List.of() : List.copyOf(lostLeaseIds);
    }
}
