package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.AdvanceScheduleResult;
import io.github.atengk.job.core.model.DefinitionQuery;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.PageResult;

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

    /**
     * 按多维条件与可选 {@code allowedWorkerGroups} 数据域分页查询 {@code JobDefinition}。
     *
     * @param query 查询与分页参数
     * @return 标准分页结果
     */
    default PageResult<JobDefinition> query(DefinitionQuery query) {
        return PageResult.empty(query.page(), query.size());
    }

    /**
     * 使用乐观锁版本更新受管 {@code JobDefinition} 的运行态配置，并记录操作人归因。
     *
     * @param updated         更新后的定义快照（需保留原 {@code id}/{@code tenantId}/{@code definitionKey}）
     * @param expectedVersion 预期乐观锁版本
     * @return 更新成功返回 {@code true}；记录不存在或版本冲突返回 {@code false}
     */
    default boolean update(JobDefinition updated, long expectedVersion) {
        throw new UnsupportedOperationException("当前 JobDefinitionStore 未实现 update");
    }

    /**
     * 原子切换 {@code JobDefinition} 启停状态并同步更新 {@code next_fire_at} 与 {@code updated_by}。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @param enabled       目标启停状态
     * @param nextFireAt    启用后重算的下次触发时刻（停用时传 {@code null}）
     * @param updatedBy     操作人标识
     * @param updatedAt     更新 UTC 毫秒时间戳
     * @return 更新成功返回 {@code true}；定义不存在返回 {@code false}
     */
    default boolean setEnabled(String tenantId,
                               String definitionKey,
                               boolean enabled,
                               Long nextFireAt,
                               String updatedBy,
                               long updatedAt) {
        throw new UnsupportedOperationException("当前 JobDefinitionStore 未实现 setEnabled");
    }

    /**
     * 统计指定定义在活跃热表中的 {@code PENDING}/{@code RUNNING} 执行实例数量。
     *
     * @param definitionId 定义 ID
     * @return 活跃执行实例数
     */
    default long countActiveExecutions(String definitionId) {
        return 0L;
    }

    /**
     * 统计指定定义在活跃热表中由自动周期调度派发（{@code trigger_source = 'SCHEDULED'}）的
     * {@code PENDING}/{@code RUNNING} 执行实例数量（供 {@code FIXED_DELAY} 日历重算精准判定是否处于周期执行期）。
     *
     * @param definitionId 定义 ID
     * @return 活跃周期执行实例数
     */
    default long countActiveScheduledExecutions(String definitionId) {
        return countActiveExecutions(definitionId);
    }

    /**
     * 按租户域与定义键删除 {@code JobDefinition}（调用方应先校验无活跃执行实例）。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 删除成功返回 {@code true}；不存在返回 {@code false}
     */
    default boolean deleteByKey(String tenantId, String definitionKey) {
        throw new UnsupportedOperationException("当前 JobDefinitionStore 未实现 deleteByKey");
    }

    /**
     * 单条 SQL 原子校验无活跃执行实例并删除 {@code JobDefinition}，避免检查与删除间的 TOCTOU 竞态。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 成功删除返回 {@code true}；记录不存在、存在活跃执行或被工作流引用返回 {@code false}
     */
    default boolean deleteByKeyIfNoActive(String tenantId, String definitionKey) {
        throw new UnsupportedOperationException("当前 JobDefinitionStore 未实现 deleteByKeyIfNoActive");
    }

    /**
     * 在同一数据库事务内原子核验无 {@code WorkflowDefinition} 引用且无活跃执行实例后删除 {@code JobDefinition}，
     * 返回精准拒绝原因以便区分 404、{@code DEFINITION_IN_USE_BY_WORKFLOW} 与 {@code ACTIVE_EXECUTIONS_EXIST}。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 受保护删除结果
     */
    default DeleteResult deleteByKeyGuarded(String tenantId, String definitionKey) {
        if (deleteByKeyIfNoActive(tenantId, definitionKey)) {
            return DeleteResult.DELETED;
        }
        if (findByKey(tenantId, definitionKey).isEmpty()) {
            return DeleteResult.NOT_FOUND;
        }
        return DeleteResult.ACTIVE_EXECUTIONS_EXIST;
    }

    /**
     * {@link #deleteByKeyGuarded(String, String)} 的原子删除结果分类。
     */
    enum DeleteResult {
        /** 已原子删除。 */
        DELETED,
        /** 目标定义不存在。 */
        NOT_FOUND,
        /** 仍被同租户下至少一个 {@code WorkflowDefinition} 的 {@code TASK} 节点引用，禁止删除。 */
        REFERENCED_BY_WORKFLOW,
        /** 存在活跃（{@code PENDING}/{@code RUNNING}）{@code JobExecution} 实例，禁止删除。 */
        ACTIVE_EXECUTIONS_EXIST
    }

    /**
     * 查询定义表中已存在的全部去重租户标识列表（升序）。
     *
     * @return 租户标识列表
     */
    default List<String> findDistinctTenants() {
        return List.of();
    }

    /**
     * 查询受指定排除日历变更影响的启用中周期 {@code JobDefinition} 列表。
     *
     * <p>普通租户日历仅返回该租户下绑定 {@code calendarKey} 的启用定义；
     * {@code global} 公共日历返回绑定 {@code calendarKey} 且所在租户未建立同名覆盖日历的全部启用定义。</p>
     *
     * @param calendarTenantId 日历所属租户域（普通租户或 {@code global}）
     * @param calendarKey      日历业务键
     * @return 受影响的启用中周期定义列表
     */
    default List<JobDefinition> findEnabledByCalendarKey(String calendarTenantId, String calendarKey) {
        return List.of();
    }

    /**
     * 指示当前存储实现是否支持在写 {@code JobDefinition} 的同一数据库事务内原子追加 {@code DefinitionRevision}。
     *
     * @return 支持同事务原子追加返回 {@code true}；内存测试替身默认返回 {@code false}
     */
    default boolean supportsAtomicRevision() {
        return false;
    }

    /**
     * 仅在 {@code (tenantId, definitionKey)} 尚不存在时插入新定义，并在同一数据库事务内追加初始 {@code CREATE} 修订。
     *
     * @param definition 待首次建档的定义快照
     * @param revision   待同事务落库的修订草稿（可为空，为空时行为等同 {@link #insertIfAbsent(JobDefinition)}）
     * @return 实际新插入返回 {@code true}；已存在跳过（DB-Wins）返回 {@code false} 且不写修订
     */
    default boolean insertIfAbsentWithRevision(JobDefinition definition, DefinitionRevisionDraft revision) {
        return insertIfAbsent(definition);
    }

    /**
     * 使用乐观锁版本更新受管 {@code JobDefinition} 并在同一数据库事务内追加顺序单调 {@code DefinitionRevision}。
     *
     * @param updated         更新后的定义快照
     * @param expectedVersion 预期乐观锁版本
     * @param revision        待同事务落库的修订草稿（可为空）
     * @return 更新成功返回 {@code true}；记录不存在或版本冲突返回 {@code false} 且不写修订
     */
    default boolean updateWithRevision(JobDefinition updated,
                                       long expectedVersion,
                                       DefinitionRevisionDraft revision) {
        return update(updated, expectedVersion);
    }

    /**
     * 使用乐观锁版本更新受管 {@code JobDefinition}、同事务追加 {@code DefinitionRevision} 并返回真实落库修订记录。
     *
     * <p>若 {@code updated} 不存在或乐观锁版本冲突则返回 {@link Optional#empty()}；若支持原子写入则直接返回
     * 数据库同事务分配好 {@code revision_no} 的完整 {@link DefinitionRevision}。</p>
     *
     * @param updated         更新后的定义快照
     * @param expectedVersion 预期乐观锁版本
     * @param revision        待同事务落库的修订草稿（非空）
     * @return 成功时返回带真实 {@code revision_no} 的修订记录；版本冲突或不存在返回空
     */
    default Optional<DefinitionRevision> updateAndAppendRevision(JobDefinition updated,
                                                                 long expectedVersion,
                                                                 DefinitionRevisionDraft revision) {
        if (!updateWithRevision(updated, expectedVersion, revision)) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * 基于乐观锁版本原子切换 {@code JobDefinition} 启停状态并在同一数据库事务内追加 {@code ENABLE}/{@code DISABLE} 修订。
     *
     * @param tenantId        租户隔离域标识
     * @param definitionKey   定义键
     * @param expectedVersion 预期乐观锁版本（防止快照滞后于并发更新）
     * @param enabled         目标启停状态
     * @param nextFireAt      启用后重算的下次触发时刻（停用时传 {@code null}）
     * @param updatedBy       操作人标识
     * @param updatedAt       更新 UTC 毫秒时间戳
     * @param revision        待同事务落库的修订草稿（可为空）
     * @return 更新成功返回 {@code true}；不存在或版本冲突返回 {@code false} 且不写修订
     */
    default boolean setEnabledWithRevision(String tenantId,
                                           String definitionKey,
                                           long expectedVersion,
                                           boolean enabled,
                                           Long nextFireAt,
                                           String updatedBy,
                                           long updatedAt,
                                           DefinitionRevisionDraft revision) {
        return setEnabled(tenantId, definitionKey, enabled, nextFireAt, updatedBy, updatedAt);
    }

    /**
     * 基于乐观锁版本原子更新单条启用中定义的 {@code next_fire_at}（供排除日历变更联动重算）。
     *
     * @param definitionId    定义 ID
     * @param expectedVersion 预期乐观锁版本
     * @param nextFireAt      重算后的下次触发 UTC 毫秒时间戳（探查超限时为 {@code null}）
     * @param updatedAt       更新 UTC 毫秒时间戳
     * @return 更新成功返回 {@code true}；版本冲突或已停用返回 {@code false}
     */
    default boolean updateNextFireAt(String definitionId, long expectedVersion, Long nextFireAt, long updatedAt) {
        return false;
    }
}
