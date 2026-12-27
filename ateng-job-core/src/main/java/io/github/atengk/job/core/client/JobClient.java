package io.github.atengk.job.core.client;

import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.LogTailListener;

import java.util.List;
import java.util.Optional;

/**
 * 面向业务代码与测试接缝 1 的 {@code ateng-job} 客户端门面接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobClient {

    /**
     * 提交一次任务执行并返回生成的 {@code executionId}；
     * 若命中活跃 {@code bizKey} 且采用 {@code IGNORE_EXISTING}，返回已有活跃实例 ID。
     *
     * @param request 入队请求
     * @return 新建或命中的执行实例 UUIDv7 ID
     */
    String enqueue(EnqueueRequest request);

    /**
     * 按租户域、定义键与活跃 {@code bizKey} 原子取消任务。
     *
     * @param tenantId      租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
     * @param definitionKey 定义键
     * @param bizKey        业务幂等键
     * @return 取消结果分类
     */
    CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey);

    /**
     * 在缺省租户域下按定义键与活跃 {@code bizKey} 原子取消任务。
     *
     * @param definitionKey 定义键
     * @param bizKey        业务幂等键
     * @return 取消结果分类
     */
    default CancelResult cancelByBizKey(String definitionKey, String bizKey) {
        return cancelByBizKey(TenantScope.DEFAULT_ID, definitionKey, bizKey);
    }

    /**
     * 按执行实例 ID 原子取消活跃任务。
     *
     * @param executionId 执行实例 ID
     * @return 取消结果分类
     */
    default CancelResult cancelById(String executionId) {
        throw new UnsupportedOperationException("当前 JobClient 未实现 cancelById");
    }

    /**
     * 按执行实例 ID 查询不可变冷表状态与结果快照。
     *
     * @param executionId 执行实例 ID
     * @return 命中时返回执行快照
     */
    Optional<JobExecution> findExecution(String executionId);

    /**
     * 判断指定执行实例是否仍处于活跃热表（尚未终态清理）。
     *
     * @param executionId 执行实例 ID
     * @return 仍驻留热表时返回 {@code true}
     */
    boolean isExecutionActive(String executionId);

    /**
     * 按游标查询某次尝试的结构化执行日志。
     *
     * @param executionId 执行实例 ID
     * @param attempt     1-based 尝试序号
     * @param afterSeq    游标序号（仅返回 {@code seq > afterSeq} 的记录）
     * @param limit       返回上限
     * @return 日志列表
     */
    List<ExecutionLogEntry> queryLogs(String executionId, int attempt, long afterSeq, int limit);

    /**
     * 按断点游标 {@code (lastAttempt, lastSeq)} 实时尾随订阅执行日志流。
     *
     * @param executionId 执行实例 ID
     * @param lastAttempt 断点尝试序号
     * @param lastSeq     断点行序号
     * @param listener    尾随回调监听器
     * @return 用于取消订阅的句柄
     */
    default AutoCloseable tailLogs(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        throw new UnsupportedOperationException("当前 JobClient 未启用实时日志尾随");
    }

    /**
     * 按租户域与定义键查询持久化 {@code JobDefinition}。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 命中时返回定义快照
     */
    Optional<JobDefinition> findDefinition(String tenantId, String definitionKey);

    /**
     * 按租户域与定义键查询执行历史列表。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @param limit         返回上限
     * @return 按 {@code created_at ASC, id ASC} 升序排列的执行实例列表
     */
    List<JobExecution> findExecutionsByDefinition(String tenantId, String definitionKey, int limit);

    /**
     * 按节点 ID 查询已登记 {@code WorkerNode} 快照。
     *
     * @param nodeId 节点唯一标识
     * @return 命中时返回节点存活信息
     */
    default Optional<WorkerNodeInfo> findWorkerNode(String nodeId) {
        return Optional.empty();
    }

    /**
     * 查询当前集群全部已登记 {@code WorkerNode} 快照。
     *
     * @return 节点列表
     */
    default List<WorkerNodeInfo> listWorkerNodes() {
        return List.of();
    }

    /**
     * 按租户域列出全部 {@code JobDefinition}。
     *
     * @param tenantId 租户隔离域标识
     * @return 定义列表
     */
    default List<JobDefinition> listDefinitions(String tenantId) {
        return List.of();
    }

    /**
     * 列出全库全部 {@code JobDefinition}。
     *
     * @return 定义列表
     */
    default List<JobDefinition> listAllDefinitions() {
        return List.of();
    }
}
