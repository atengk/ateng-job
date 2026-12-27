package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.LeaseSweepResult;

import java.util.List;
import java.util.Optional;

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
     * 按租户域与定义键查询执行实例历史列表（按 {@code created_at ASC, id ASC} 升序）。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @param limit         返回条数上限
     * @return 执行实例快照列表
     */
    List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit);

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
