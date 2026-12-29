package io.github.atengk.job.transport.http.protocol;

import java.util.List;

/**
 * {@code POST /internal/worker/node/heartbeat} 远程 {@code WorkerNode} 在线存活心跳请求载荷。
 *
 * <p>服务端接收后强制以 {@code DatabaseSyncedClock} 落盘心跳时间并将 {@code transport_mode} 标记为
 * {@code HTTP_PULL}。</p>
 *
 * @param nodeId             节点唯一标识
 * @param workerGroup        所属工作组
 * @param hostName           主机名，可为空
 * @param ipAddress          IP 地址，可为空
 * @param rolesMask          三正交角色位掩码
 * @param registeredHandlers 本节点可执行的处理器名称列表
 * @param maxConcurrency     节点级并发上限
 * @param activeCount        当前在途执行数
 * @author Ateng
 * @since 2026-12-29
 */
public record NodeHeartbeatPayload(
        String nodeId,
        String workerGroup,
        String hostName,
        String ipAddress,
        int rolesMask,
        List<String> registeredHandlers,
        int maxConcurrency,
        int activeCount
) {
    public NodeHeartbeatPayload {
        registeredHandlers = registeredHandlers == null ? List.of() : List.copyOf(registeredHandlers);
    }
}
