package io.github.atengk.job.transport.http.protocol;

import java.util.List;

/**
 * {@code POST /internal/worker/claim} 非阻塞长轮询认领请求载荷。
 *
 * <p>仅传递相对租约时长 {@code leaseDurationMs} 与期望挂起上限 {@code longPollWaitMs}，
 * 绝不依赖客户端墙上时钟，认领时刻与租约到期时间全部由中心 {@code DatabaseSyncedClock} 裁决。</p>
 *
 * @param nodeId          认领节点 ID
 * @param workerGroup     目标工作组
 * @param handlerNames    节点本地已注册处理器名称列表
 * @param maxBatch        本次最大认领条数
 * @param leaseDurationMs 期望租约持续时长（毫秒；{@code <= 0} 时使用服务端默认租约时长）
 * @param longPollWaitMs  期望长轮询等待上限（毫秒；{@code null} 使用服务端默认 20s，{@code <= 0} 立即返回）
 * @author Ateng
 * @since 2026-12-29
 */
public record ClaimBatchPayload(
        String nodeId,
        String workerGroup,
        List<String> handlerNames,
        int maxBatch,
        long leaseDurationMs,
        Long longPollWaitMs
) {
    public ClaimBatchPayload {
        handlerNames = handlerNames == null ? List.of() : List.copyOf(handlerNames);
    }
}
