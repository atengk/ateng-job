package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;

import java.util.List;
import java.util.Optional;

/**
 * {@code JobDefinition} 持久化存储接口，严格守护首次建档后 DB-Wins 运行态真源契约。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobDefinitionStore {

    /**
     * 仅在 {@code (tenantId, definitionKey)} 尚不存在时插入新定义；已存在时不得覆盖任何字段（DB-Wins）。
     *
     * @param definition 待首次建档的定义快照
     * @return 实际新插入返回 {@code true}；已存在跳过返回 {@code false}
     */
    boolean insertIfAbsent(JobDefinition definition);

    /**
     * 按租户域与定义键查询当前持久化定义。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 命中时返回定义快照
     */
    Optional<JobDefinition> findByKey(String tenantId, String definitionKey);

    /**
     * 扫描已启用且 {@code next_fire_at <= nowMs} 的到期定义。
     *
     * @param nowMs 当前 UTC 毫秒时间戳
     * @param limit 单批返回上限
     * @return 按 {@code next_fire_at ASC, id ASC} 排序的到期定义列表
     */
    List<JobDefinition> findDueDefinitions(long nowMs, int limit);

    /**
     * 使用乐观锁版本原子推进调度计划，并在需要派发时于同一事务内写入热冷双表执行实例。
     *
     * @param definitionId        定义 ID
     * @param expectedVersion     预期乐观锁版本
     * @param nextFireAt          推进后的下次触发 UTC 毫秒时间戳（{@code FIXED_DELAY} 派发时为 {@code null}）
     * @param lastFireAt          本次触发 UTC 毫秒时间戳（漏跑跳过时可保留原值）
     * @param updatedAt           更新 UTC 毫秒时间戳
     * @param executionToDispatch 需要同事务入队的 {@code PENDING} 执行实例，为空表示仅推进不派发
     * @return CAS 抢占成功返回 {@code true}；已被其他节点抢占或已停用返回 {@code false}
     */
    boolean advanceSchedule(String definitionId,
                            long expectedVersion,
                            Long nextFireAt,
                            Long lastFireAt,
                            long updatedAt,
                            JobExecution executionToDispatch);
}
