package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.WorkerNodeInfo;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@code WorkerNode} 存活观测、离线标记与离线记录清理存储接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface WorkerNodeStore {

    /**
     * 将最后心跳时间严格早于 {@code cutoffTimestampMs} 的 {@code ONLINE} 节点批量标记为 {@code OFFLINE}
     * 并记录 {@code HEARTBEAT_TIMEOUT} 离线归因。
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
     * 查询全部已登记工作节点列表（{@code ONLINE} 置顶、按 {@code last_heartbeat_at DESC, node_id ASC} 排列）。
     *
     * @return 排序后的节点列表
     */
    List<WorkerNodeInfo> findAll();

    /**
     * 原子删除指定节点标识对应的离线节点记录；仅当目标节点当前状态为 {@code OFFLINE} 时删除生效，
     * 防止并发心跳刚恢复上线时被误删。
     *
     * @param nodeId 待删除节点唯一标识
     * @return 实际删除 1 条离线记录返回 {@code true}，节点不存在或仍处于 {@code ONLINE} 返回 {@code false}
     */
    default boolean deleteOfflineByNodeId(String nodeId) {
        return false;
    }

    /**
     * 按可选工作组及主体工作组数据域白名单批量删除处于 {@code OFFLINE} 状态的历史节点记录。
     *
     * @param workerGroup         可选目标工作组（为空表示匹配全部允许范围内的工作组）
     * @param allowedWorkerGroups 可选主体数据域白名单（为空集合表示不限工作组）
     * @return 实际删除的离线节点总数
     */
    default int deleteOfflineNodes(String workerGroup, Set<String> allowedWorkerGroups) {
        return 0;
    }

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
