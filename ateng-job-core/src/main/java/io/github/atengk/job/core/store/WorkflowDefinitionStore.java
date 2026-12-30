package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionDraft;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowScheduleAdvanceResult;

import java.util.List;
import java.util.Optional;

/**
 * {@link WorkflowDefinition} 持久化存储接口，对应物理表 {@code ateng_job_workflow}。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public interface WorkflowDefinitionStore {

    /**
     * 标识当前存储实现是否在 {@code *WithRevision} / {@code updateAndAppendRevision} 方法内
     * 与定义写入同事务原子写入 {@link WorkflowRevision}。
     */
    default boolean supportsAtomicRevision() {
        return false;
    }

    /**
     * 仅在 {@code (tenantId, workflowKey)} 尚不存在时插入新工作流定义。
     */
    boolean insertIfAbsent(WorkflowDefinition workflow);

    /**
     * 仅在 {@code (tenantId, workflowKey)} 尚不存在时插入新工作流定义，并在支持时同事务原子追加 {@code CREATE} 修订。
     */
    default boolean insertIfAbsentWithRevision(WorkflowDefinition workflow, WorkflowRevisionDraft revision) {
        return insertIfAbsent(workflow);
    }

    /**
     * 按租户域与工作流键查询单条持久化工作流定义。
     */
    Optional<WorkflowDefinition> findByKey(String tenantId, String workflowKey);

    /**
     * 按主键 ID 查询单条持久化工作流定义。
     */
    default Optional<WorkflowDefinition> findById(String workflowId) {
        return Optional.empty();
    }

    /**
     * 查询全库全部 {@link WorkflowDefinition}（按 {@code tenant_id ASC, workflow_key ASC} 排序）。
     */
    default List<WorkflowDefinition> findAll() {
        return List.of();
    }

    /**
     * 按租户域查询全部 {@link WorkflowDefinition}（按 {@code workflow_key ASC} 排序）。
     */
    default List<WorkflowDefinition> findAllByTenant(String tenantId) {
        return List.of();
    }

    /**
     * 多条件分页查询 {@link WorkflowDefinition}。
     */
    PageResult<WorkflowDefinition> query(WorkflowDefinitionQuery query);

    /**
     * 基于乐观锁版本更新工作流定义。
     */
    boolean update(WorkflowDefinition updated, long expectedVersion);

    /**
     * 基于乐观锁版本更新工作流定义，并在支持时同事务原子追加 {@link WorkflowRevision}。
     */
    default boolean updateWithRevision(WorkflowDefinition updated,
                                       long expectedVersion,
                                       WorkflowRevisionDraft revision) {
        return update(updated, expectedVersion);
    }

    /**
     * 基于乐观锁版本更新工作流定义并在同一事务内原子追加修订，返回已分配 {@code revisionNo} 的完整修订记录。
     */
    default Optional<WorkflowRevision> updateAndAppendRevision(WorkflowDefinition updated,
                                                               long expectedVersion,
                                                               WorkflowRevisionDraft revision) {
        throw new UnsupportedOperationException("当前 WorkflowDefinitionStore 未实现 updateAndAppendRevision");
    }

    /**
     * 基于乐观锁版本切换工作流启停状态与 {@code next_fire_at}，并在支持时同事务原子追加 {@code ENABLE}/{@code DISABLE} 修订。
     */
    boolean setEnabledWithRevision(String tenantId,
                                   String workflowKey,
                                   long expectedVersion,
                                   boolean enabled,
                                   Long nextFireAt,
                                   String updatedBy,
                                   long updatedAt,
                                   WorkflowRevisionDraft revision);

    /**
     * 原子删除无活跃（{@code PENDING}/{@code RUNNING}）{@code WorkflowRun} 的工作流定义。
     */
    boolean deleteByKeyIfNoActiveRuns(String tenantId, String workflowKey);

    /**
     * 统计指定工作流当前活跃运行实例数量。
     */
    default long countActiveRuns(String workflowId) {
        return 0L;
    }

    /**
     * 查询受指定排除日历影响的全部启用中 {@link WorkflowDefinition}（租户日历仅匹配同租户，{@code global} 日历匹配无租户覆盖的有效引用）。
     */
    default List<WorkflowDefinition> findEnabledByCalendarKey(String calendarTenantId, String calendarKey) {
        return List.of();
    }

    /**
     * 基于乐观锁版本原子刷新启用中工作流的 {@code next_fire_at}（供排除日历联动重算使用）。
     */
    default boolean updateNextFireAt(String workflowId, long expectedVersion, Long nextFireAt, long updatedAt) {
        return false;
    }

    /**
     * 查询同租户下引用了指定 {@code JobDefinition} 键的工作流列表（供跨聚合删除保护与观测使用）。
     */
    default List<WorkflowDefinition> findByReferencedDefinitionKey(String tenantId, String definitionKey) {
        return List.of();
    }

    /**
     * 扫描所有已启用且计划触发时刻到期（{@code enabled = 1 AND next_fire_at <= nowMs}）的周期工作流定义。
     */
    default List<WorkflowDefinition> findDueWorkflows(long nowMs, int batchSize) {
        return List.of();
    }

    /**
     * 按乐观锁版本推进周期 {@link WorkflowDefinition} 的 {@code next_fire_at} / {@code last_fire_at}，
     * 并在同一数据库事务内严格按 DB-Wins {@code OverlappingPolicy} 裁决是否派发新 {@link WorkflowRun}
     *（同时固化最新 {@code dag_snapshot_json} 与初始 {@link WorkflowNodeRun} 列表）或丢弃记录。
     */
    default WorkflowScheduleAdvanceResult advanceScheduleWithPolicy(WorkflowDefinition workflow,
                                                                    Long nextFireAt,
                                                                    Long lastFireAt,
                                                                    long updatedAt,
                                                                    WorkflowRun runTemplate,
                                                                    List<WorkflowNodeRun> initialNodes) {
        return WorkflowScheduleAdvanceResult.notAdvanced();
    }

    /**
     * 返回空操作占位实现（用于纯远程 Worker 或未装配工作流存储的精简场景）。
     */
    static WorkflowDefinitionStore noop() {
        return NoopWorkflowDefinitionStore.INSTANCE;
    }

    final class NoopWorkflowDefinitionStore implements WorkflowDefinitionStore {
        static final NoopWorkflowDefinitionStore INSTANCE = new NoopWorkflowDefinitionStore();

        private NoopWorkflowDefinitionStore() {
        }

        @Override
        public boolean insertIfAbsent(WorkflowDefinition workflow) {
            return false;
        }

        @Override
        public Optional<WorkflowDefinition> findByKey(String tenantId, String workflowKey) {
            return Optional.empty();
        }

        @Override
        public PageResult<WorkflowDefinition> query(WorkflowDefinitionQuery query) {
            return PageResult.empty(query.page(), query.size());
        }

        @Override
        public boolean update(WorkflowDefinition updated, long expectedVersion) {
            return false;
        }

        @Override
        public boolean setEnabledWithRevision(String tenantId,
                                              String workflowKey,
                                              long expectedVersion,
                                              boolean enabled,
                                              Long nextFireAt,
                                              String updatedBy,
                                              long updatedAt,
                                              WorkflowRevisionDraft revision) {
            return false;
        }

        @Override
        public boolean deleteByKeyIfNoActiveRuns(String tenantId, String workflowKey) {
            return false;
        }
    }
}
