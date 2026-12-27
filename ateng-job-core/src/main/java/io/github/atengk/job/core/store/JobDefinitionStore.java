package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.AdvanceScheduleResult;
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

    /**
     * 使用乐观锁版本原子推进调度计划，并依据数据库当前持久化的 {@code OverlappingPolicy} 与
     * {@code max_queue_size} 执行派发、丢弃或取消前序裁决。
     *
     * @param definition          当前到期定义快照
     * @param nextFireAt          推进后的下次触发 UTC 毫秒时间戳
     * @param lastFireAt          本次触发 UTC 毫秒时间戳
     * @param updatedAt           更新 UTC 毫秒时间戳
     * @param executionToDispatch 待派发的初始 {@code PENDING} 执行实例，为空表示仅推进不派发
     * @return 推进结果、是否实际派发新实例与需发布的旁路事件
     */
    default AdvanceScheduleResult advanceScheduleWithPolicy(JobDefinition definition,
                                                            Long nextFireAt,
                                                            Long lastFireAt,
                                                            long updatedAt,
                                                            JobExecution executionToDispatch) {
        boolean advanced = advanceSchedule(
                definition.id(), definition.version(), nextFireAt, lastFireAt, updatedAt, executionToDispatch);
        if (!advanced) {
            return AdvanceScheduleResult.notAdvanced();
        }
        return executionToDispatch != null
                ? AdvanceScheduleResult.dispatched(java.util.List.of())
                : AdvanceScheduleResult.advancedNoDispatch();
    }

    /**
     * 按活跃热表 {@code RUNNING} 实况自愈校准漂移的 {@code running_count} 计数。
     *
     * @return 本次被校准修正的定义数量
     */
    default int reconcileRunningCounts() {
        return 0;
    }

    /**
     * 查询全部已持久化的 {@code JobDefinition}（按 {@code tenant_id ASC, definition_key ASC} 排序）。
     *
     * @return 定义列表；默认空实现便于精简测试替身
     */
    default List<JobDefinition> findAll() {
        return List.of();
    }

    /**
     * 按租户域查询全部已持久化的 {@code JobDefinition}（按 {@code definition_key ASC} 排序）。
     *
     * @param tenantId 租户隔离域标识
     * @return 定义列表
     */
    default List<JobDefinition> findAllByTenant(String tenantId) {
        return List.of();
    }
}
