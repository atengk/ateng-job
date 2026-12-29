package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/node/deregister} 远程 {@code WorkerNode} 优雅停机主动注销请求载荷。
 *
 * @param nodeId      待注销节点唯一标识
 * @param workerGroup 节点所属工作组
 * @author Ateng
 * @since 2026-12-29
 */
public record NodeDeregisterPayload(
        String nodeId,
        String workerGroup
) {
}
