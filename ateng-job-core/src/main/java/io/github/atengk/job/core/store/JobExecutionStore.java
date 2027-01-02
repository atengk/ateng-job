package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.BroadcastDispatchResult;
import io.github.atengk.job.core.model.CancelOutcome;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.DueWorkerGroupSummary;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.LeaseSweepResult;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDispatchResult;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@code JobExecution} 热冷双表入队、取消与查询存储接口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobExecutionStore {

    /**
     * 同事务写入活跃热表与全量冷表（先热后冷），并按 {@code conflictPolicy} 处理活跃 {@code bizKey} 冲突。
     *
     * @param execution      初始 {@code PENDING} 态执行实例
     * @param conflictPolicy 活跃业务键冲突策略
     * @return 入队结果（包含目标 {@code executionId} 及是否需要提交后唤醒）
     */
    EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy);

    /**
     * 默认以 {@link BizKeyConflictPolicy#IGNORE_EXISTING} 策略执行热冷双表入队。
     *
     * @param execution 初始 {@code PENDING} 态执行实例
     * @return 实际新建或幂等命中的执行实例 ID
     */
    default String enqueue(JobExecution execution) {
        return enqueue(execution, BizKeyConflictPolicy.IGNORE_EXISTING).executionId();
    }

    /**
     * 同事务以 {@code BROADCAST} 父子轻聚合模式入队：
     * <ul>
     *   <li>若目标 {@code workerGroup} 下在线且持有该 {@code handlerName} 的 {@code WorkerNode} 快照为空，
     *       父实例直接以终态 {@code FAILED (NO_ONLINE_WORKERS)} 落盘冷表并评估三阶防风暴告警；</li>
     *   <li>若存在 N 个在线可执行节点，同事务写入 1 条父汇总实例（热表 {@code RUNNING}、{@code lease_owner=NULL}、
     *       {@code lease_until=NULL}，父级 {@code running_count + 1}）与 N 条定向 {@code BROADCAST_CHILD} 子执行。</li>
     * </ul>
     *
     * @param parentTemplate 父汇总执行模板（含定义标识、入参快照、{@code bizKey}、{@code scheduledAt} 等元信息）
     * @param conflictPolicy 活跃业务键冲突策略
     * @param nowMs          当前校准 UTC 毫秒时间戳
     * @return 入队结果（包含父实例 ID、是否需唤醒以及 0 节点场景下的终态与告警事件）
     */
    default EnqueueOutcome enqueueBroadcast(JobExecution parentTemplate,
                                            BizKeyConflictPolicy conflictPolicy,
                                            long nowMs) {
        return enqueue(parentTemplate, conflictPolicy);
    }

    /**
     * 同事务以 {@code SHARDING} 动态切片两级父子状态机模式入队：
     * <ul>
     *   <li>若计划触发时刻在未来（{@code scheduledAt > nowMs}），写入 1 条热冷表均为 {@code PENDING} 的
     *       {@code SHARD_PARENT} 占位实例，待到期扫描器激活并派发 {@code SHARD_MAP}；</li>
     *   <li>若已到期且即时获取定义级槽位，同事务写入 1 条 {@code RUNNING SHARD_PARENT}（占 1 个
     *       {@code running_count} 槽位、永不被 Worker 认领）与 1 条 {@code PENDING SHARD_MAP} 子执行，
     *       并返回 {@code shouldWakeup = true}。</li>
     * </ul>
     *
     * @param parentTemplate 父汇总执行模板（含定义标识、入参快照、{@code bizKey}、{@code scheduledAt} 等元信息）
     * @param conflictPolicy 活跃业务键冲突策略
     * @param nowMs          当前校准 UTC 毫秒时间戳
     * @return 入队结果（包含父汇总实例 ID 及是否需提交后唤醒）
     */
    default EnqueueOutcome enqueueSharding(JobExecution parentTemplate,
                                           BizKeyConflictPolicy conflictPolicy,
                                           long nowMs) {
        return enqueue(parentTemplate, conflictPolicy);
    }

    /**
     * 同事务以不可变派生模式对已终态（{@code FAILED} / {@code CANCELLED}）动态切片父汇总实例执行「续跑失败分片」：
     * <ul>
     *   <li>严格校验来源父实例属于 {@code SHARD_PARENT}、已进入 {@code FAILED}/{@code CANCELLED} 终态，
     *       且源 {@code SHARD_MAP} 已成功产出分片清单；若仅因 {@code SHARD_REDUCE} 失败且全部分片已成功，
     *       则直接继承全部成功分片并派发新 {@code SHARD_REDUCE}；</li>
     *   <li>生成 1 条全新父汇总 {@code SHARD_PARENT}（记录 {@code resumed_from_execution_id}），
     *       复制 1 条已 {@code SUCCEEDED} 的合成 {@code SHARD_MAP} 元数据快照记录（仅写冷表）以跳过重跑
     *       {@code map()}，继承全部原 {@code SUCCEEDED} 分片的冷表终态与 {@code output_json} 快照，
     *       仅对原非成功分片写入新的活跃 {@code PENDING SHARD_TASK}（若为未来/满载排队态则先驻留热表
     *       {@code PENDING SHARD_PARENT}，待到期/槽位释放后自动激活派发）。</li>
     * </ul>
     *
     * @param sourceParentExecutionId 原终态动态切片父汇总实例 ID
     * @param newParentTemplate       新派生的父汇总模板（携带新 UUIDv7 ID、可选 {@code bizKey}、{@code scheduledAt} 等）
     * @param nowMs                   当前校准 UTC 毫秒时间戳
     * @return 入队结果（含新父汇总实例 ID 与是否需提交后唤醒工作组）
     */
    default EnqueueOutcome resumeShardingExecution(String sourceParentExecutionId,
                                                   JobExecution newParentTemplate,
                                                   long nowMs) {
        throw new UnsupportedOperationException("当前 JobExecutionStore 未实现 resumeShardingExecution");
    }

    /**
     * 按父汇总执行 ID 与可选状态分页查询动态切片子分片（{@code SHARD_TASK}，按 {@code shard_index ASC} 升序）。
     *
     * @param query 分片分页筛选查询条件
     * @return 分页子分片执行实例列表
     */
    default PageResult<JobExecution> queryShardExecutions(ShardExecutionQuery query) {
        return PageResult.empty(query.page(), query.size());
    }

    /**
     * 聚合查询指定动态切片父汇总实例下全部 {@code SHARD_TASK} 子分片的实时状态计数。
     *
     * @param parentExecutionId 父汇总执行实例 ID
     * @return 分片聚合状态统计
     */
    default ShardSummaryStats getShardSummary(String parentExecutionId) {
        return ShardSummaryStats.empty();
    }

    /**
     * 按活跃 {@code (tenantId, definitionKey, bizKey)} 执行原子取消：
     * {@code PENDING} 立即删热表并将冷表置为 {@code CANCELLED}；
     * {@code RUNNING} 在热表与冷表同时设置 {@code cancel_requested = 1}。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @param bizKey        业务幂等键
     * @param nowMs         当前 UTC 毫秒时间戳
     * @return 取消结果分类
     */
    CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs);

    /**
     * 按活跃 {@code (tenantId, definitionKey, bizKey)} 执行原子取消并返回需提交后发布的衍生事件与待唤醒工作组。
     */
    default CancelOutcome cancelByBizKeyWithEvents(String tenantId,
                                                   String definitionKey,
                                                   String bizKey,
                                                   long nowMs) {
        return CancelOutcome.of(cancelByBizKey(tenantId, definitionKey, bizKey, nowMs));
    }

    /**
     * 按执行实例 ID 原子取消活跃任务：{@code PENDING} 立即删热表并将冷表置为 {@code CANCELLED}；
     * {@code RUNNING} 在热表与冷表同时设置 {@code cancel_requested = 1}。
     *
     * @param executionId 执行实例 ID
     * @param nowMs       当前 UTC 毫秒时间戳
     * @return 取消结果分类
     */
    default CancelResult cancelById(String executionId, long nowMs) {
        throw new UnsupportedOperationException("当前 JobExecutionStore 未实现 cancelById");
    }

    /**
     * 按执行实例 ID 原子取消活跃任务并返回需提交后发布的衍生事件与待唤醒工作组。
     */
    default CancelOutcome cancelByIdWithEvents(String executionId, long nowMs) {
        return CancelOutcome.of(cancelById(executionId, nowMs));
    }

    /**
     * 扫描并推进已到期（{@code scheduled_at <= nowMs}）且处于 {@code PENDING} 排队等待态的
     * {@code BROADCAST_PARENT} 实例：在原子获取定义级槽位后按最新在线节点快照扇出 N 条子执行
     * （0 在线节点直转 {@code FAILED (NO_ONLINE_WORKERS)} 并触发防风暴告警）。
     *
     * @param nowMs     当前校准 UTC 毫秒时间戳
     * @param batchSize 单批扫描上限
     * @return 推进统计、需唤醒工作组与衍生领域事件
     */
    default BroadcastDispatchResult dispatchDueBroadcastParents(long nowMs, int batchSize) {
        return BroadcastDispatchResult.empty();
    }

    /**
     * 扫描并推进已到期（{@code scheduled_at <= nowMs}）且处于 {@code PENDING} 排队等待态的
     * {@code SHARD_PARENT} 实例：原子获取定义级槽位后将其切为 {@code RUNNING} 并派发 1 条 {@code SHARD_MAP} 子执行。
     *
     * @param nowMs     当前校准 UTC 毫秒时间戳
     * @param batchSize 单批扫描上限
     * @return 推进统计、需唤醒工作组与衍生领域事件
     */
    default ShardingDispatchResult dispatchDueShardingParents(long nowMs, int batchSize) {
        return ShardingDispatchResult.empty();
    }

    /**
     * 按 {@code WorkerGroup} 聚合查询活跃热表中已到期（{@code scheduled_at <= nowMs}）且可由 Worker
     * 直接认领的 {@code PENDING} 执行摘要（自动排除由调度器状态机接管的 {@code BROADCAST_PARENT} 与
     * {@code SHARD_PARENT} 虚拟父实例），用于唤醒挂起的长轮询或休眠拉取循环。
     *
     * @param nowMs 当前校准 UTC 毫秒时间戳
     * @param limit 单次返回的工作组数量上限
     * @return 按最早到期时间升序排列的工作组到期摘要列表
     */
    default List<DueWorkerGroupSummary> findDueClaimableWorkerGroups(long nowMs, int limit) {
        return List.of();
    }

    /**
     * 按多维条件与可选 {@code allowedWorkerGroups} 数据域倒序分页查询冷表执行历史。
     *
     * @param query 查询与分页参数
     * @return 标准分页结果
     */
    default PageResult<JobExecution> query(ExecutionQuery query) {
        return PageResult.empty(query.page(), query.size());
    }

    /**
     * 按租户域与工作组数据域聚合活跃热表水位、时间窗内冷表各终态统计与等宽时间桶趋势。
     *
     * @param tenantId            目标租户标识
     * @param allowedWorkerGroups 可选主体数据域白名单（空集合表示不限）
     * @param fromMs              时间窗起始 UTC 毫秒（闭区间）
     * @param toMs                时间窗截止 UTC 毫秒（闭区间）
     * @param bucketCount         时间桶数量（1..60）
     * @return 执行聚合指标快照
     */
    default ExecutionMetricsSummary aggregateMetrics(String tenantId,
                                                     Set<String> allowedWorkerGroups,
                                                     long fromMs,
                                                     long toMs,
                                                     int bucketCount) {
        return ExecutionMetricsSummary.empty();
    }

    /**
     * 从冷表按 ID 查询执行实例全景快照。
     *
     * @param executionId 执行实例 ID
     * @return 命中时返回实例快照
     */
    Optional<JobExecution> findById(String executionId);

    /**
     * 判断执行实例是否仍驻留在活跃热表（{@code ateng_job_execution_active}）。
     *
     * @param executionId 执行实例 ID
     * @return 热表存在对应行返回 {@code true}
     */
    boolean isActive(String executionId);

    /**
     * 批量查询给定执行 ID 中仍驻留活跃热表（{@code ateng_job_execution_active}）的 ID 集合，消除分页查询 N+1。
     *
     * @param executionIds 待核对执行 ID 集合
     * @return 仍处于活跃状态的 ID 集合
     */
    default Set<String> findActiveIds(Collection<String> executionIds) {
        if (executionIds == null || executionIds.isEmpty()) {
            return Set.of();
        }
        java.util.LinkedHashSet<String> active = new java.util.LinkedHashSet<>();
        for (String id : executionIds) {
            if (isActive(id)) {
                active.add(id);
            }
        }
        return active;
    }

    /**
     * 按租户域与定义键查询执行实例历史列表（按 {@code created_at ASC, id ASC} 升序）。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @param limit         返回条数上限
     * @return 执行实例快照列表
     */
    List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit);

    /**
     * 按父执行实例 ID 查询全部子执行实例快照（按 {@code created_at ASC, id ASC} 升序，供广播父子聚合视图使用）。
     *
     * @param parentExecutionId 父执行实例 ID
     * @return 子执行实例列表
     */
    default List<JobExecution> findChildrenByParentId(String parentExecutionId) {
        return List.of();
    }

    /**
     * 从活跃热表按执行节点（{@code lease_owner}）快速查询该节点当前持有租约正在执行的在途实例列表
     * （按 {@code created_at DESC, id DESC} 降序），供集群节点详情视图实时展示。
     *
     * @param tenantId            目标租户隔离域标识
     * @param allowedWorkerGroups 可选主体工作组白名单（空集合表示不限）
     * @param leaseOwner          目标节点唯一标识
     * @param limit               最大返回条数（建议 1..200）
     * @return 该节点当前在途执行实例列表
     */
    default List<JobExecution> findActiveByLeaseOwner(String tenantId,
                                                      Set<String> allowedWorkerGroups,
                                                      String leaseOwner,
                                                      int limit) {
        return List.of();
    }

    /**
     * 扫描并裁决过期 {@code ExecutionLease}：已取消直转 {@code CANCELLED}、
     * 仍有宕机自愈额度回拨 {@code PENDING} 并递增 {@code attempt} 与 {@code failover_attempts}、
     * 额度耗尽进入终态 {@code FAILED (LEASE_EXPIRED)}。
     *
     * @param nowMs     当前校准 UTC 毫秒时间戳
     * @param batchSize 单批扫描上限
     * @return 扫描裁决统计及需唤醒工作组与终态事件
     */
    default LeaseSweepResult sweepExpiredLeases(long nowMs, int batchSize) {
        return LeaseSweepResult.empty();
    }
}
