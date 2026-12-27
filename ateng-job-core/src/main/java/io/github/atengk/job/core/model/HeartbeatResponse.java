package io.github.atengk.job.core.model;

import java.util.Set;

/**
 * 批量租约心跳续期响应，透传协作式取消信号与失权租约集合。
 *
 * @param cancelledIds 已被要求协作取消的执行实例 ID 集合
 * @param lostLeaseIds 已因过期或接管失去租约的执行实例 ID 集合
 * @author Ateng
 * @since 2026-12-27
 */
public record HeartbeatResponse(
        Set<String> cancelledIds,
        Set<String> lostLeaseIds
) {

    public static HeartbeatResponse empty() {
        return new HeartbeatResponse(Set.of(), Set.of());
    }
}
