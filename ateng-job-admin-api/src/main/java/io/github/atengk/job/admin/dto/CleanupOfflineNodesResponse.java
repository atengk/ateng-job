package io.github.atengk.job.admin.dto;

/**
 * 批量清理离线 {@code WorkerNode} 响应视图（{@code DELETE /nodes/offline}）。
 *
 * @param deletedCount 本次实际清理的离线节点记录数
 * @param workerGroup  本次清理限定的工作组（未指定时为 {@code null}）
 * @param serverTimeMs 服务端权威时钟 UTC 毫秒时间戳
 * @author Ateng
 * @since 2027-01-02
 */
public record CleanupOfflineNodesResponse(
        int deletedCount,
        String workerGroup,
        long serverTimeMs
) {
}
