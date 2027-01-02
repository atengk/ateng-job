package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;

import java.util.Collection;
import java.util.List;

/**
 * 接缝一：工作节点与存储/中心之间的 Pull 执行传输契约。
 *
 * <p>M1 默认实现为 {@code DirectJdbcTransport}，M2 跨库远程模式平滑切换为 {@code HttpPullTransport}，
 * 引擎与执行循环严禁绕过本接口直接操作数据库。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface ExecutionTransport {

    /**
     * 按工作组与本地已注册处理器集合批量认领到期执行实例。
     *
     * @param nodeId        认领节点标识
     * @param workerGroup   目标工作组
     * @param handlerNames  本节点可执行的 {@code JobHandler} 名称集合
     * @param nowMs         当前 UTC 毫秒时间戳
     * @param leaseUntilMs  初始租约到期 UTC 毫秒时间戳
     * @param maxBatch      最大认领条数（必须 > 0）
     * @return 成功获得租约的执行实例列表
     */
    List<ClaimedExecution> claimBatch(String nodeId,
                                      String workerGroup,
                                      Collection<String> handlerNames,
                                      long nowMs,
                                      long leaseUntilMs,
                                      int maxBatch);

    /**
     * 支持可选长轮询等待窗口的批量认领重载。
     *
     * <p>M2 跨库 {@code HttpPullTransport} 覆写此方法将 {@code longPollWaitMs} 透传至中心
     * {@code /internal/worker/claim} 非阻塞挂起端点；同库 {@code DirectJdbcTransport} 与历史 6 参实现
     * 默认直接委托给 {@link #claimBatch(String, String, Collection, long, long, int)}，保持向后兼容。</p>
     *
     * @param nodeId         认领节点标识
     * @param workerGroup    目标工作组
     * @param handlerNames   本节点可执行的 {@code JobHandler} 名称集合
     * @param nowMs          当前 UTC 毫秒时间戳
     * @param leaseUntilMs   初始租约到期 UTC 毫秒时间戳
     * @param maxBatch       最大认领条数（必须 > 0）
     * @param longPollWaitMs 期望长轮询挂起等待上限（毫秒，{@code <= 0} 表示立即返回）
     * @return 成功获得租约的执行实例列表
     */
    default List<ClaimedExecution> claimBatch(String nodeId,
                                              String workerGroup,
                                              Collection<String> handlerNames,
                                              long nowMs,
                                              long leaseUntilMs,
                                              int maxBatch,
                                              long longPollWaitMs) {
        return claimBatch(nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
    }

    /**
     * 远程执行节点启动期批量上报本地 {@code JobHandler} 元数据与入参 JSON Schema，供中心按 DB-Wins 幂等建档。
     *
     * <p>默认空实现保持同库直连实现（{@code DirectJdbcTransport}）与既有自定义传输适配器的向后兼容。</p>
     *
     * @param nodeId      上报节点标识
     * @param workerGroup 目标工作组名称
     * @param handlers    该工作组下本节点声明的处理器元数据列表
     */
    default void registerHandlers(String nodeId,
                                  String workerGroup,
                                  List<HandlerRegistration> handlers) {
    }

    /**
     * 批量续期当前节点持有的活跃租约，并带回协作式取消及失权租约清单。
     *
     * @param request 批量心跳请求
     * @return 取消集合与失权集合
     */
    HeartbeatResponse heartbeat(HeartbeatRequest request);

    /**
     * 批量上报结构化执行日志。
     *
     * @param entries 待写入日志条目列表
     */
    void appendLogs(List<ExecutionLogEntry> entries);

    /**
     * 上报执行终态；必须校验 {@code (leaseOwner, attempt)} Fencing 条件。
     *
     * @param completion 终态结算载荷
     * @return 实际完成结算返回 {@code true}；租约已失权被拒写时返回 {@code false}
     */
    boolean complete(ExecutionCompletion completion);

    /**
     * 上报执行终态并返回同事务判定的告警/恢复衍生事件。
     *
     * @param completion 终态结算载荷
     * @return 结算结果与衍生旁路事件
     */
    default CompleteResult completeWithEvents(ExecutionCompletion completion) {
        return complete(completion) ? CompleteResult.accepted() : CompleteResult.notSettled();
    }

    /**
     * 上报业务异常退避重试；必须校验 {@code (leaseOwner, attempt)} Fencing 条件，
     * 仅在租约仍有效时回拨为 {@code PENDING} 并递增 {@code attempt}。
     *
     * @param request 退避重试请求载荷
     * @return 实际回拨成功返回 {@code true}；租约已失权被拒写时返回 {@code false}
     */
    boolean retry(ExecutionRetryRequest request);

    /**
     * 上报工作节点在线存活心跳。
     *
     * @param heartbeat 节点心跳载荷
     */
    void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat);

    /**
     * 优雅停机时主动注销工作节点，将其状态标记为 {@code OFFLINE} 并清零在途并发计数。
     *
     * <p>M1 默认实现为 {@code DirectJdbcTransport}，M2 远程模式由 {@code HttpPullTransport} 经 HTTP 通知中心。
     * 提供默认空实现以保持自定义及测试传输实现的向后兼容。</p>
     *
     * @param nodeId      待注销节点唯一标识
     * @param offlineAtMs 节点下线 UTC 毫秒时间戳（同时用于防乱序 Fencing 与离线清理基准）
     */
    default void deregisterNode(String nodeId, long offlineAtMs) {
    }

    /**
     * 支持可选物理删除策略的优雅停机节点注销重载。
     *
     * <p>当 {@code removeRecord} 为 {@code true} 时直接物理删除该节点记录（仍受 {@code last_heartbeat_at <= offlineAtMs}
     * Fencing 保护，防止误删已重连节点）；否则保持默认标记 {@code OFFLINE (GRACEFUL_SHUTDOWN)} 语义。
     * 提供默认实现委托给 {@link #deregisterNode(String, long)}，保障自定义实现向后兼容。</p>
     *
     * @param nodeId       待注销节点唯一标识
     * @param offlineAtMs  节点下线 UTC 毫秒时间戳
     * @param removeRecord 是否在优雅停机时直接物理移除节点记录
     */
    default void deregisterNode(String nodeId, long offlineAtMs, boolean removeRecord) {
        deregisterNode(nodeId, offlineAtMs);
    }

    /**
     * 动态切片 {@code SHARD_MAP} 阶段批量幂等下发子分片（按 {@code (parentExecutionId, shardIndex)} 去重）。
     *
     * <p>调用端应分批下发（默认每批 500 条），且必须在全部批次写入成功后再将 {@code SHARD_MAP} 结算为 {@code SUCCEEDED}。</p>
     *
     * @param request 批量下发请求（携带 {@code SHARD_MAP} 租约 Fencing 令牌）
     * @return 落盘结果（含新建数、幂等跳过数及租约失权/取消拒写标志）
     */
    default ShardDispatchResult dispatchShards(ShardDispatchRequest request) {
        throw new UnsupportedOperationException("当前 ExecutionTransport 未实现 dispatchShards");
    }

    /**
     * 动态切片 {@code SHARD_REDUCE} 阶段按 {@code shard_index} 游标分页读取全部子分片结果与受控 {@code output_json}。
     *
     * @param parentExecutionId 父汇总执行实例 ID
     * @param afterShardIndex   起始游标（返回 {@code shardIndex > afterShardIndex} 的分片；首页传 {@code -1}）
     * @param limit             单页返回条数上限（默认 200，建议 <= 1000）
     * @return 按 {@code shardIndex ASC} 排序的分片结果页
     */
    default ShardResultPage queryShardResults(String parentExecutionId, int afterShardIndex, int limit) {
        throw new UnsupportedOperationException("当前 ExecutionTransport 未实现 queryShardResults");
    }

    /**
     * 读取指定动态切片父汇总实例的各状态分片聚合计数，供 {@code SHARD_REDUCE} 阶段初始化 {@code ShardSummaryStats}。
     *
     * @param parentExecutionId 父汇总执行实例 ID
     * @return 分片各终态统计摘要
     */
    default ShardSummaryStats getShardSummary(String parentExecutionId) {
        throw new UnsupportedOperationException("当前 ExecutionTransport 未实现 getShardSummary");
    }
}
