package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.WorkerNodeInfo;

import java.util.List;
import java.util.Optional;

/**
 * {@code WorkerNode} 存活观测与离线标记存储接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface WorkerNodeStore {

    /**
     * 将最后心跳时间严格早于 {@code cutoffTimestampMs} 的 {@code ONLINE} 节点批量标记为 {@code OFFLINE}。
     *
     * @param cutoffTimestampMs 离线判定截止 UTC 毫秒时间戳（即 {@code nowMs - offlineThresholdMs}）
     * @return 本次转为 {@code OFFLINE} 的节点数量
     */
    int markOfflineBefore(long cutoffTimestampMs);

    /**
     * 按节点 ID 查询持久化存活快照。
     *
     * @param nodeId 节点唯一标识
     * @return 命中时返回节点信息
     */
    Optional<WorkerNodeInfo> findByNodeId(String nodeId);

    /**
     * 查询全部已登记工作节点列表。
     *
     * @return 按 {@code node_id ASC} 排列的节点列表
     */
    List<WorkerNodeInfo> findAll();

    /**
     * 返回无持久化副作用的空实现（供纯内存接缝测试与默认配置使用）。
     *
     * @return 空操作存储实现
     */
    static WorkerNodeStore noop() {
        return new WorkerNodeStore() {
            @Override
            public int markOfflineBefore(long cutoffTimestampMs) {
                return 0;
            }

            @Override
            public Optional<WorkerNodeInfo> findByNodeId(String nodeId) {
                return Optional.empty();
            }

            @Override
            public List<WorkerNodeInfo> findAll() {
                return List.of();
            }
        };
    }
}
