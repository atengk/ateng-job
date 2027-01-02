package io.github.atengk.job.transport.http.protocol;

/**
 * {@code POST /internal/worker/node/deregister} 远程 {@code WorkerNode} 优雅停机主动注销请求载荷。
 *
 * @param nodeId       待注销节点唯一标识
 * @param workerGroup  节点所属工作组
 * @param removeRecord 是否在优雅停机时直接物理移除节点记录（旧版 Worker 可为空，默认 {@code false}）
 * @author Ateng
 * @since 2026-12-29
 */
public record NodeDeregisterPayload(
        String nodeId,
        String workerGroup,
        Boolean removeRecord
) {
    /**
     * 向后兼容 2 参构造器（默认 {@code removeRecord = false}）。
     */
    public NodeDeregisterPayload(String nodeId, String workerGroup) {
        this(nodeId, workerGroup, Boolean.FALSE);
    }
}
