package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.ShardDedupKeyHasher;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CancelOutcome;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.ShardDispatchItem;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardMapMetadata;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@code DynamicSharding} 三阶段两级父子 Pull 状态机（{@code SHARD_PARENT} → {@code SHARD_MAP} →
 * N × {@code SHARD_TASK} → 可选 {@code SHARD_REDUCE}）共享 JDBC 原子原语。
 *
 * <p>集中封装：</p>
 * <ul>
 *   <li>父汇总热冷双表建模与延迟/排队 {@code PENDING SHARD_PARENT} 到期及槽位释放后自动激活；</li>
 *   <li>{@code SHARD_MAP} 批量幂等落盘子分片（按 {@code (parentExecutionId, shardIndex)} 去重，支持万片分批）；</li>
 *   <li>{@code SHARD_REDUCE} 游标分页（{@code afterShardIndex + limit}）与分片统计查询；</li>
 *   <li>三阶段终态自动推进、{@code shardFailFast} 批量极速级联取消、{@code shardReduceOnPartialFailure} 容错汇总、
 *       父汇总收口与单次定义级防风暴告警聚合，以及父实例取消跨阶段级联收敛。</li>
 * </ul>
 *
 * <p><strong>并发锁序契约</strong>：所有写入方法均要求调用方已开启事务并先行通过
 * {@link JdbcDefinitionQuotaAndAlertSupport#lockDefinitionRow} 锁定 {@code ateng_job_definition} 行，
 * 严格遵守 {@code definition -> active -> cold} 单向锁序，规避跨表死锁与 InnoDB {@code REPEATABLE READ} 旧快照。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class JdbcShardingSupport {

    public static final String ERROR_CODE_SHARD_LIMIT_EXCEEDED = ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED;
    public static final String ERROR_CODE_SHARD_MAP_FAILED = ShardingDefaults.ERROR_CODE_SHARD_MAP_FAILED;
    public static final String ERROR_CODE_SHARD_TASK_FAILED = ShardingDefaults.ERROR_CODE_SHARD_TASK_FAILED;
    public static final String ERROR_CODE_SHARD_REDUCE_FAILED = ShardingDefaults.ERROR_CODE_SHARD_REDUCE_FAILED;
    public static final String ERROR_CODE_SHARD_FAIL_FAST = ShardingDefaults.ERROR_CODE_SHARD_FAIL_FAST;

    private static final int MAX_IN_CLAUSE_CHUNK = 500;
    private static final int MAX_SUMMARY_LENGTH = 2048;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 2048;

    private static final String SELECT_ACTIVE_MAP_FENCING_BASE_SQL = """
            SELECT execution_kind, parent_execution_id, definition_id, status, lease_owner, attempt, cancel_requested
            FROM ateng_job_execution_active
            WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_PARENT_STATE_BASE_SQL = """
            SELECT execution_kind, status, cancel_requested
            FROM ateng_job_execution_active
            WHERE id = ?
            """;

    private static final String SELECT_PARENT_SNAPSHOT_BASE_SQL = """
            SELECT id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                   trigger_source, triggered_by, status, scheduled_at, attempt, max_retries,
                   cancel_requested, biz_key, params_snapshot, trace_parent, root_execution_id,
                   execution_kind, shard_total, resumed_from_execution_id, workflow_node_id, created_at
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String SELECT_DEF_SHARDING_FLAGS_SQL = """
            SELECT shard_max_concurrency, shard_fail_fast, shard_reduce_on_partial_failure
            FROM ateng_job_definition
            WHERE id = ?
            """;

    private static final String UPDATE_PARENT_SHARD_TOTAL_SQL = """
            UPDATE ateng_job_execution
            SET shard_total = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String UPDATE_PARENT_PROGRESS_SQL = """
            UPDATE ateng_job_execution
            SET result_summary = ?, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String EXISTS_SHARD_DEDUP_KEY_SQL = """
            SELECT 1 FROM ateng_job_execution WHERE shard_dedup_key = ?
            """;

    private static final String SELECT_SHARD_RESULTS_BASE_SQL = """
            SELECT id, shard_index, status, result_summary, output_json, error_code, error_message
            FROM ateng_job_execution
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
              AND shard_index > ?
            ORDER BY shard_index ASC
            """;

    private static final String SELECT_SOURCE_SHARD_TASKS_BASE_SQL = """
            SELECT id, shard_index, shard_total, status, started_at, finished_at, lease_owner,
                   params_snapshot, result_summary, output_json
            FROM ateng_job_execution
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
              AND shard_index > ?
            ORDER BY shard_index ASC
            """;

    private static final String COUNT_SOURCE_SHARD_TASKS_SQL = """
            SELECT COUNT(*) FROM ateng_job_execution
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
            """;

    private static final String COUNT_NON_SUCCEEDED_SHARD_TASKS_SQL = """
            SELECT COUNT(*) FROM ateng_job_execution
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
              AND status <> 'SUCCEEDED'
            """;

    private static final String SELECT_SHARD_SUMMARY_SQL = """
            SELECT status, COUNT(*) AS cnt
            FROM ateng_job_execution
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
            GROUP BY status
            """;

    private static final String SELECT_ACTIVE_CHILDREN_COUNTS_SQL = """
            SELECT execution_kind, status, COUNT(*) AS cnt
            FROM ateng_job_execution_active
            WHERE parent_execution_id = ?
            GROUP BY execution_kind, status
            """;

    private static final String SELECT_PHASE_EXECUTION_SQL = """
            SELECT id, status, result_summary, output_json, error_code, error_message
            FROM ateng_job_execution
            WHERE parent_execution_id = ?
              AND execution_kind = ?
            ORDER BY created_at DESC, id DESC
            """;

    private static final String DELETE_PARENT_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active WHERE id = ?
            """;

    private static final String DELETE_PENDING_PARENT_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active WHERE id = ? AND status = 'PENDING'
            """;

    private static final String PROMOTE_PENDING_PARENT_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET status = 'RUNNING', version = version + 1
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String PROMOTE_PENDING_PARENT_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'RUNNING', started_at = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String SETTLE_PARENT_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = ?, finished_at = ?, result_summary = ?, output_json = ?,
                error_code = ?, error_message = ?, shard_total = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String CANCEL_PENDING_PARENT_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                result_summary = ?, error_code = 'CANCELLED', error_message = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String DELETE_PENDING_CHILDREN_ACTIVE_ALL_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE parent_execution_id = ? AND status = 'PENDING'
            """;

    private static final String DELETE_PENDING_SHARD_TASKS_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE parent_execution_id = ? AND status = 'PENDING' AND execution_kind = 'SHARD_TASK'
            """;

    private static final String CANCEL_ORPHAN_PENDING_CHILDREN_COLD_ALL_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                error_code = ?, error_message = ?, updated_at = ?
            WHERE parent_execution_id = ?
              AND status = 'PENDING'
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a WHERE a.id = ateng_job_execution.id
              )
            """;

    private static final String CANCEL_ORPHAN_PENDING_SHARD_TASKS_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                error_code = ?, error_message = ?, updated_at = ?
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
              AND status = 'PENDING'
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a WHERE a.id = ateng_job_execution.id
              )
            """;

    private static final String MARK_RUNNING_CHILDREN_CANCEL_ACTIVE_ALL_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE parent_execution_id = ? AND status = 'RUNNING'
            """;

    private static final String MARK_RUNNING_CHILDREN_CANCEL_COLD_ALL_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE parent_execution_id = ? AND status = 'RUNNING'
            """;

    private static final String MARK_RUNNING_SHARD_TASKS_CANCEL_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE parent_execution_id = ? AND status = 'RUNNING' AND execution_kind = 'SHARD_TASK'
            """;

    private static final String MARK_RUNNING_SHARD_TASKS_CANCEL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE parent_execution_id = ? AND status = 'RUNNING' AND execution_kind = 'SHARD_TASK'
            """;

    private static final String MARK_PARENT_CANCEL_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String MARK_PARENT_CANCEL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String SELECT_ACTIVE_SHARD_PARENTS_BY_DEF_SQL = """
            SELECT a.id
            FROM ateng_job_execution_active a
            WHERE a.definition_id = ? AND a.status = 'RUNNING' AND a.execution_kind = 'SHARD_PARENT'
            ORDER BY a.created_at ASC, a.id ASC
            """;

    private static final String SELECT_DUE_PENDING_SHARD_PARENTS_BY_DEF_SQL = """
            SELECT a.id
            FROM ateng_job_execution_active a
            WHERE a.definition_id = ?
              AND a.status = 'PENDING'
              AND a.scheduled_at <= ?
              AND a.execution_kind = 'SHARD_PARENT'
            ORDER BY a.scheduled_at ASC, a.id ASC
            """;

    private JdbcShardingSupport() {
    }

    // ===== 1. 父子执行构造与排队父实例激活 =====

    /**
     * 将入队模板转为活跃态动态切片父汇总实例（热表 {@code status = RUNNING}、{@code lease_owner = NULL}、
     * {@code lease_until = NULL}，由状态机协调收口，永不被工作节点认领或被租约巡检误回收）。
     */
    public static JobExecution asActiveShardingParent(JobExecution template, long startedAtMs) {
        return new JobExecution(
                template.id(),
                template.tenantId(),
                template.definitionId(),
                template.definitionKey(),
                template.workerGroup(),
                template.handlerName(),
                template.triggerSource(),
                template.triggeredBy(),
                JobExecutionStatus.RUNNING,
                template.scheduledAt(),
                startedAtMs,
                null,
                template.attempt(),
                template.maxRetries(),
                0,
                null,
                false,
                template.bizKey(),
                template.paramsSnapshot(),
                null,
                null,
                null,
                null,
                template.traceParent(),
                null,
                template.parentExecutionId(),
                template.rootExecutionId(),
                template.createdAt(),
                startedAtMs,
                ExecutionKind.SHARD_PARENT,
                null,
                null,
                null,
                null,
                template.resumedFromExecutionId(),
                template.workflowNodeId()
        );
    }

    /**
     * 将入队模板转为待激活延迟/排队态动态切片父汇总实例（热表 {@code status = PENDING}，不占 {@code running_count}，
     * 永不被工作节点认领；支持 {@code RESCHEDULE_IF_PENDING} 改期与到期/槽位释放后自动派发 {@code SHARD_MAP}）。
     */
    public static JobExecution asPendingShardingParent(JobExecution template) {
        return new JobExecution(
                template.id(),
                template.tenantId(),
                template.definitionId(),
                template.definitionKey(),
                template.workerGroup(),
                template.handlerName(),
                template.triggerSource(),
                template.triggeredBy(),
                JobExecutionStatus.PENDING,
                template.scheduledAt(),
                null,
                null,
                template.attempt(),
                template.maxRetries(),
                0,
                null,
                false,
                template.bizKey(),
                template.paramsSnapshot(),
                null,
                null,
                null,
                null,
                template.traceParent(),
                null,
                template.parentExecutionId(),
                template.rootExecutionId(),
                template.createdAt(),
                template.updatedAt(),
                ExecutionKind.SHARD_PARENT,
                null,
                null,
                null,
                null,
                template.resumedFromExecutionId(),
                template.workflowNodeId()
        );
    }

    /**
     * 基于已激活的 {@code SHARD_PARENT} 构造阶段一 {@code SHARD_MAP} 子执行实例（不携带 {@code bizKey}）。
     */
    public static JobExecution buildShardMapChild(JobExecution parent, String mapId, long nowMs) {
        String rootId = parent.rootExecutionId() != null ? parent.rootExecutionId() : parent.id();
        return new JobExecution(
                mapId,
                parent.tenantId(),
                parent.definitionId(),
                parent.definitionKey(),
                parent.workerGroup(),
                parent.handlerName(),
                parent.triggerSource(),
                parent.triggeredBy(),
                JobExecutionStatus.PENDING,
                nowMs,
                null,
                null,
                1,
                parent.maxRetries(),
                0,
                null,
                false,
                null,
                parent.paramsSnapshot(),
                null,
                null,
                null,
                null,
                parent.traceParent(),
                null,
                parent.id(),
                rootId,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_MAP,
                null,
                null,
                null,
                ShardDedupKeyHasher.forMap(parent.id()),
                null,
                null
        );
    }

    /**
     * 向热冷双表写入唯一 {@code SHARD_MAP} 子执行（幂等检查防重）。
     */
    public static void insertShardMapChild(Connection conn,
                                           JobExecution runningParent,
                                           long nowMs,
                                           UuidV7Generator idGenerator,
                                           SqlDialect dialect) throws SQLException {
        String dedupKey = ShardDedupKeyHasher.forMap(runningParent.id());
        if (existsShardDedupKey(conn, dedupKey)) {
            return;
        }
        JobExecution mapChild = buildShardMapChild(runningParent, idGenerator.generate(), nowMs);
        JdbcExecutionWriter.insertActiveAndCold(conn, mapChild, dialect);
    }

    /**
     * 在已锁父定义行的事务内，尝试将指定已到期的 {@code PENDING SHARD_PARENT} 原子激活并派发 {@code SHARD_MAP}。
     */
    public static ActivationOutcome tryActivatePendingShardingParent(Connection conn,
                                                                     String parentExecutionId,
                                                                     long nowMs,
                                                                     UuidV7Generator idGenerator,
                                                                     SqlDialect dialect) throws SQLException {
        return tryActivatePendingShardingParent(conn, parentExecutionId, nowMs, idGenerator, dialect, null, null);
    }

    /**
     * 在已锁父定义行的事务内，尝试将指定已到期的 {@code PENDING SHARD_PARENT} 原子激活并派发 {@code SHARD_MAP}
     * （若为不可变续跑派生的父实例则跳过 {@code SHARD_MAP}，直接物化继承/重派分片并按需触发 {@code SHARD_REDUCE}）。
     */
    public static ActivationOutcome tryActivatePendingShardingParent(Connection conn,
                                                                     String parentExecutionId,
                                                                     long nowMs,
                                                                     UuidV7Generator idGenerator,
                                                                     SqlDialect dialect,
                                                                     JobJsonCodec jsonCodec,
                                                                     TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        // 严格遵守 definition -> active -> cold 锁序：先锁定热表 SHARD_PARENT，再读取冷表快照
        ParentActiveState activeState = loadParentActiveState(conn, parentExecutionId, dialect);
        if (activeState == null
                || activeState.executionKind() != ExecutionKind.SHARD_PARENT
                || activeState.status() != JobExecutionStatus.PENDING) {
            return ActivationOutcome.skipped();
        }
        ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId);
        if (parent == null || parent.status() != JobExecutionStatus.PENDING || parent.scheduledAt() > nowMs) {
            return ActivationOutcome.skipped();
        }
        if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, parent.definitionId())) {
            return ActivationOutcome.quotaFull();
        }
        int promoted;
        try (PreparedStatement ps = conn.prepareStatement(PROMOTE_PENDING_PARENT_ACTIVE_SQL)) {
            ps.setString(1, parentExecutionId);
            promoted = ps.executeUpdate();
        }
        if (promoted != 1) {
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parent.definitionId());
            return ActivationOutcome.skipped();
        }
        try (PreparedStatement ps = conn.prepareStatement(PROMOTE_PENDING_PARENT_COLD_SQL)) {
            ps.setLong(1, nowMs);
            ps.setLong(2, nowMs);
            ps.setString(3, parentExecutionId);
            ps.executeUpdate();
        }
        JobExecution runningParent = parent.asRunningExecution(nowMs);
        if (parent.resumedFromExecutionId() != null && !parent.resumedFromExecutionId().isBlank()) {
            boolean dispatched = materializeResumedShards(
                    conn, parent.resumedFromExecutionId(), runningParent, nowMs, idGenerator, dialect, jsonCodec);
            if (!dispatched) {
                // 全部分片均已继承（例如原父实例仅 SHARD_REDUCE 失败）：立即经 jsonCodec 解析元数据并派发 SHARD_REDUCE
                tryAdvanceOrSettleParent(
                        conn, runningParent.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
            }
            return ActivationOutcome.dispatched(parent.workerGroup());
        }
        insertShardMapChild(conn, runningParent, nowMs, idGenerator, dialect);
        return ActivationOutcome.dispatched(parent.workerGroup());
    }

    /**
     * 在释放定义级槽位后的同一事务内，立即按 {@code scheduled_at ASC} 激活该定义下已到期排队的
     * {@code PENDING SHARD_PARENT}，直至无到期排队实例或定义级槽位再次填满。
     */
    public static ActivationBatch activateDuePendingParentsForDefinition(Connection conn,
                                                                         String definitionId,
                                                                         long nowMs,
                                                                         UuidV7Generator idGenerator,
                                                                         SqlDialect dialect) throws SQLException {
        return activateDuePendingParentsForDefinition(conn, definitionId, nowMs, idGenerator, dialect, null, null);
    }

    /**
     * 在释放定义级槽位后的同一事务内，立即按 {@code scheduled_at ASC} 激活该定义下已到期排队的
     * {@code PENDING SHARD_PARENT}（支持延迟续跑父实例激活后自动推进 {@code SHARD_REDUCE}）。
     */
    public static ActivationBatch activateDuePendingParentsForDefinition(Connection conn,
                                                                         String definitionId,
                                                                         long nowMs,
                                                                         UuidV7Generator idGenerator,
                                                                         SqlDialect dialect,
                                                                         JobJsonCodec jsonCodec,
                                                                         TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        if (definitionId == null || definitionId.isBlank() || idGenerator == null) {
            return ActivationBatch.empty();
        }
        List<String> pendingIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_DUE_PENDING_SHARD_PARENTS_BY_DEF_SQL)) {
            ps.setString(1, definitionId);
            ps.setLong(2, nowMs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pendingIds.add(rs.getString("id"));
                }
            }
        }
        if (pendingIds.isEmpty()) {
            return ActivationBatch.empty();
        }

        int dispatched = 0;
        Set<String> wakeupGroups = new LinkedHashSet<>();
        for (String pendingId : pendingIds) {
            ActivationOutcome outcome = tryActivatePendingShardingParent(
                    conn, pendingId, nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
            if (outcome.type() == ActivationType.QUOTA_FULL) {
                break;
            }
            if (outcome.type() == ActivationType.DISPATCHED) {
                dispatched++;
                if (outcome.wakeupWorkerGroup() != null) {
                    wakeupGroups.add(outcome.wakeupWorkerGroup());
                }
            }
        }
        return new ActivationBatch(dispatched, wakeupGroups);
    }

    /**
     * 校验目标来源动态切片父汇总实例是否允许执行不可变「续跑失败分片」，返回验证通过后的来源元数据。
     *
     * <p>允许续跑的充要条件：</p>
     * <ol>
     *   <li>来源执行存在且属于 {@code SHARD_PARENT}；</li>
     *   <li>来源父汇总已进入 {@code FAILED} 或 {@code CANCELLED} 终态（活跃中或已 {@code SUCCEEDED} 禁止续跑）；</li>
     *   <li>来源 {@code SHARD_MAP} 阶段已成功完成且存在有效分片记录；</li>
     *   <li>存在至少 1 个非 {@code SUCCEEDED} 子分片，或全部子分片均已成功但 {@code SHARD_REDUCE} 未成功完成
     *       （支持纯 Reduce 阶段失败后的无缝补跑，不重算任何分片）。</li>
     * </ol>
     */
    public static ResumableSource validateResumableSource(Connection conn, String sourceParentExecutionId)
            throws SQLException {
        return validateResumableSource(conn, sourceParentExecutionId, null);
    }

    /**
     * 校验目标来源动态切片父汇总实例是否允许执行不可变「续跑失败分片」（支持解析 {@code ShardMapMetadata}
     * 以识别「全部分片已成功但在派发 {@code SHARD_REDUCE} 前被取消」场景）。
     */
    public static ResumableSource validateResumableSource(Connection conn,
                                                          String sourceParentExecutionId,
                                                          JobJsonCodec jsonCodec)
            throws SQLException {
        ParentSnapshot source = loadParentSnapshot(conn, sourceParentExecutionId);
        if (source == null) {
            throw new JobResourceNotFoundException("未找到原动态切片父执行实例: " + sourceParentExecutionId);
        }
        if (source.executionKind() != ExecutionKind.SHARD_PARENT) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "仅支持对动态切片父汇总实例（SHARD_PARENT）执行续跑失败分片，当前类型: " + source.executionKind()
            );
        }
        if (loadParentActiveState(conn, sourceParentExecutionId, null) != null || !source.status().isTerminal()) {
            throw new JobConflictException(
                    JobConflictException.CODE_SHARDING_NOT_RESUMABLE,
                    "仅支持对已终态（FAILED/CANCELLED）的动态切片父实例执行续跑，当前状态: " + source.status()
            );
        }
        if (source.status() != JobExecutionStatus.FAILED && source.status() != JobExecutionStatus.CANCELLED) {
            throw new JobConflictException(
                    JobConflictException.CODE_SHARDING_NOT_RESUMABLE,
                    "原动态切片父实例终态为 " + source.status() + "，无需续跑失败分片: " + sourceParentExecutionId
            );
        }
        PhaseExecutionSnapshot mapPhase = loadLatestPhase(conn, sourceParentExecutionId, ExecutionKind.SHARD_MAP);
        if (mapPhase == null || mapPhase.status() != JobExecutionStatus.SUCCEEDED) {
            throw new JobConflictException(
                    JobConflictException.CODE_SHARDING_NOT_RESUMABLE,
                    "原动态切片父实例的 SHARD_MAP 阶段未成功完成，无法跳过拆片续跑；请直接执行整批重跑（rerunExecution）: "
                            + sourceParentExecutionId
            );
        }
        int totalShards = countSourceShardTasks(conn, sourceParentExecutionId);
        int nonSucceededShards = countNonSucceededShardTasks(conn, sourceParentExecutionId);
        PhaseExecutionSnapshot reducePhase = loadLatestPhase(conn, sourceParentExecutionId, ExecutionKind.SHARD_REDUCE);
        ShardMapMetadata mapMeta = parseMapMetadata(mapPhase.outputJson(), jsonCodec);
        boolean reduceExpected = mapMeta != null && mapMeta.reduceEnabled();
        // 兼容两类纯 Reduce 补跑场景：① SHARD_REDUCE 已落库但非 SUCCEEDED；② 开启 reduceEnabled 但在创建 Reduce 前父实例即被 CANCELLED
        boolean reduceIncomplete = (reducePhase != null && reducePhase.status() != JobExecutionStatus.SUCCEEDED)
                || (reduceExpected && reducePhase == null);
        if (totalShards == 0 && !reduceIncomplete) {
            throw new JobConflictException(
                    JobConflictException.CODE_SHARDING_NOT_RESUMABLE,
                    "原动态切片父实例未产出可续跑分片，请改用整批重跑: " + sourceParentExecutionId
            );
        }
        if (nonSucceededShards == 0 && !reduceIncomplete) {
            throw new JobConflictException(
                    JobConflictException.CODE_SHARDING_NOT_RESUMABLE,
                    "原动态切片父实例不存在失败或已取消分片，无需续跑: " + sourceParentExecutionId
            );
        }
        int effectiveTotal = source.shardTotal() != null && source.shardTotal() > 0
                ? source.shardTotal()
                : totalShards;
        return new ResumableSource(source, mapPhase, effectiveTotal, nonSucceededShards);
    }

    /**
     * 在已锁父定义行的事务内，为新激活的续跑父汇总实例（{@code RUNNING SHARD_PARENT}）物化子执行：
     * <ol>
     *   <li>写入 1 条冷表 {@code SUCCEEDED} 合成 {@code SHARD_MAP} 记录（保留原 {@code ShardMapMetadata}，跳过重跑 {@code map()}）；</li>
     *   <li>游标分批读取原父实例全部 {@code SHARD_TASK}：
     *       已 {@code SUCCEEDED} 分片仅写冷表继承终态与 {@code output_json}（零热表入队、零重复执行），
     *       其余非成功分片写热冷双表 {@code PENDING SHARD_TASK} 等待集群认领；</li>
     *   <li>同步刷新新父汇总 {@code shard_total} 与初始进度摘要。</li>
     * </ol>
     *
     * @return 若实际派发了待执行的 {@code PENDING SHARD_TASK} 返回 {@code true}；全部分片均已继承（仅需补跑 Reduce）返回 {@code false}
     */
    public static boolean materializeResumedShards(Connection conn,
                                                   String sourceParentExecutionId,
                                                   JobExecution runningNewParent,
                                                   long nowMs,
                                                   UuidV7Generator idGenerator,
                                                   SqlDialect dialect) throws SQLException {
        return materializeResumedShards(
                conn, sourceParentExecutionId, runningNewParent, nowMs, idGenerator, dialect, null);
    }

    /**
     * 在已锁父定义行的事务内，为新激活的续跑父汇总实例（{@code RUNNING SHARD_PARENT}）物化子执行（透传 {@code jsonCodec}）。
     */
    public static boolean materializeResumedShards(Connection conn,
                                                   String sourceParentExecutionId,
                                                   JobExecution runningNewParent,
                                                   long nowMs,
                                                   UuidV7Generator idGenerator,
                                                   SqlDialect dialect,
                                                   JobJsonCodec jsonCodec) throws SQLException {
        // 幂等保护：若已为该新父实例物化过合成 SHARD_MAP，绝不重复物化
        String mapDedupKey = ShardDedupKeyHasher.forMap(runningNewParent.id());
        if (existsShardDedupKey(conn, mapDedupKey)) {
            return true;
        }
        ResumableSource validated = validateResumableSource(conn, sourceParentExecutionId, jsonCodec);
        if (loadParentSnapshot(conn, runningNewParent.id()) == null) {
            return false;
        }

        // 1. 写入冷表合成 SUCCEEDED SHARD_MAP（跳过 map()，保留原始 ShardMapMetadata 供后续触发 SHARD_REDUCE）
        String rootId = runningNewParent.rootExecutionId() != null
                ? runningNewParent.rootExecutionId()
                : runningNewParent.id();
        JobExecution syntheticMap = new JobExecution(
                idGenerator.generate(),
                runningNewParent.tenantId(),
                runningNewParent.definitionId(),
                runningNewParent.definitionKey(),
                runningNewParent.workerGroup(),
                runningNewParent.handlerName(),
                runningNewParent.triggerSource(),
                runningNewParent.triggeredBy(),
                JobExecutionStatus.SUCCEEDED,
                nowMs,
                nowMs,
                nowMs,
                1,
                runningNewParent.maxRetries(),
                0,
                "system:resume",
                false,
                null,
                runningNewParent.paramsSnapshot(),
                "skipped map (resumed from " + sourceParentExecutionId + ")",
                null,
                null,
                null,
                runningNewParent.traceParent(),
                null,
                runningNewParent.id(),
                rootId,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_MAP,
                validated.mapPhase().outputJson(),
                null,
                validated.shardTotal(),
                mapDedupKey,
                sourceParentExecutionId,
                null
        );
        JdbcExecutionWriter.insertColdOnly(conn, syntheticMap, dialect);

        // 2. 游标分批读取原父实例全部分片（恒定内存，支持万片级），已成功分片继承快照、非成功分片重新入队
        int cursor = -1;
        int totalSeen = 0;
        int inheritedCount = 0;
        int dispatchedCount = 0;
        String batchSql = dialect.applyLimit(SELECT_SOURCE_SHARD_TASKS_BASE_SQL);
        while (true) {
            List<SourceShardRow> batch = loadSourceShardBatch(conn, batchSql, sourceParentExecutionId, cursor, MAX_IN_CLAUSE_CHUNK);
            if (batch.isEmpty()) {
                break;
            }
            List<JobExecution> inheritedColdOnly = new ArrayList<>();
            List<JobExecution> retryActiveAndCold = new ArrayList<>();
            for (SourceShardRow row : batch) {
                cursor = row.shardIndex();
                totalSeen++;
                String dedupKey = ShardDedupKeyHasher.forTask(runningNewParent.id(), row.shardIndex());
                if (row.status() == JobExecutionStatus.SUCCEEDED) {
                    inheritedCount++;
                    inheritedColdOnly.add(buildInheritedSucceededShard(
                            runningNewParent, idGenerator.generate(), row, validated.shardTotal(), dedupKey, nowMs));
                } else {
                    dispatchedCount++;
                    retryActiveAndCold.add(buildResumedPendingShard(
                            runningNewParent, idGenerator.generate(), row, validated.shardTotal(), dedupKey, nowMs));
                }
            }
            if (!inheritedColdOnly.isEmpty()) {
                JdbcExecutionWriter.insertColdOnlyBatch(conn, inheritedColdOnly, dialect);
            }
            if (!retryActiveAndCold.isEmpty()) {
                JdbcExecutionWriter.insertActiveAndColdBatch(conn, retryActiveAndCold, dialect);
            }
            if (batch.size() < MAX_IN_CLAUSE_CHUNK) {
                break;
            }
        }

        // 3. 同步刷新新父汇总 shard_total 与初始进度摘要
        int effectiveTotal = Math.max(validated.shardTotal(), totalSeen);
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_PARENT_SHARD_TOTAL_SQL)) {
            ps.setInt(1, effectiveTotal);
            ps.setLong(2, nowMs);
            ps.setString(3, runningNewParent.id());
            ps.executeUpdate();
        }
        ShardSummaryStats initialStats = new ShardSummaryStats(
                effectiveTotal, dispatchedCount, 0, inheritedCount, 0, 0, 0);
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_PARENT_PROGRESS_SQL)) {
            ps.setString(1, truncate(initialStats.toSummaryString(), MAX_SUMMARY_LENGTH));
            ps.setLong(2, nowMs);
            ps.setString(3, runningNewParent.id());
            ps.executeUpdate();
        }
        return dispatchedCount > 0;
    }

    // ===== 2. SHARD_MAP 批量幂等落盘与 SHARD_REDUCE 游标读取 =====

    /**
     * 在已锁父定义行的事务内校验 {@code SHARD_MAP} 租约 Fencing 与取消状态后，按 {@code (parentExecutionId, shardIndex)}
     * 幂等批量写入 {@code SHARD_TASK} 热冷双表记录（先热后冷批量提交）。
     */
    public static ShardDispatchResult dispatchShards(Connection conn,
                                                     ShardDispatchRequest request,
                                                     UuidV7Generator idGenerator,
                                                     SqlDialect dialect) throws SQLException {
        Objects.requireNonNull(request, "request 不能为空");
        Objects.requireNonNull(idGenerator, "idGenerator 不能为空");

        // 1. 严格校验 SHARD_MAP 类型、父归属、租约 Fencing 与协作取消标志（硬锁定两级深度，禁止非 SHARD_MAP 拆片）
        String mapSql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_ACTIVE_MAP_FENCING_BASE_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_MAP_FENCING_BASE_SQL;
        String mapDefinitionId;
        try (PreparedStatement ps = conn.prepareStatement(mapSql)) {
            ps.setString(1, request.mapExecutionId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return ShardDispatchResult.rejected();
                }
                ExecutionKind mapKind = JdbcSupport.parseEnumOrDefault(
                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD);
                String mapParentId = rs.getString("parent_execution_id");
                mapDefinitionId = rs.getString("definition_id");
                String status = rs.getString("status");
                String leaseOwner = rs.getString("lease_owner");
                int attempt = rs.getInt("attempt");
                boolean cancelRequested = rs.getInt("cancel_requested") == 1;
                if (mapKind != ExecutionKind.SHARD_MAP
                        || !Objects.equals(mapParentId, request.parentExecutionId())
                        || !JobExecutionStatus.RUNNING.name().equals(status)
                        || !Objects.equals(leaseOwner, request.leaseOwner())
                        || attempt != request.mapAttempt()
                        || cancelRequested) {
                    return ShardDispatchResult.rejected();
                }
            }
        }

        // 2. 严格校验 SHARD_PARENT 热表类型与活跃 RUNNING 状态（且未被取消）
        ParentActiveState parentActive = loadParentActiveState(conn, request.parentExecutionId(), dialect);
        if (parentActive == null
                || parentActive.executionKind() != ExecutionKind.SHARD_PARENT
                || parentActive.status() != JobExecutionStatus.RUNNING
                || parentActive.cancelRequested()) {
            return ShardDispatchResult.rejected();
        }

        ParentSnapshot parent = loadParentSnapshot(conn, request.parentExecutionId());
        if (parent == null
                || !Objects.equals(parent.definitionId(), mapDefinitionId)
                || parent.status() != JobExecutionStatus.RUNNING
                || parent.cancelRequested()) {
            return ShardDispatchResult.rejected();
        }

        // 3. 同步更新父汇总 shard_total 供实时进度查询
        if (parent.shardTotal() == null || parent.shardTotal() != request.shardTotal()) {
            try (PreparedStatement ps = conn.prepareStatement(UPDATE_PARENT_SHARD_TOTAL_SQL)) {
                ps.setInt(1, request.shardTotal());
                ps.setLong(2, request.dispatchedAtMs());
                ps.setString(3, parent.id());
                ps.executeUpdate();
            }
        }

        if (request.items().isEmpty()) {
            return new ShardDispatchResult(true, 0, 0);
        }

        // 4. 计算本批分片去重键并批量查重（同时兼容批次内重复与历史重跑幂等去重）
        Map<String, ShardDispatchItem> uniqueByDedupKey = new LinkedHashMap<>(request.items().size() * 2);
        int duplicateInRequest = 0;
        for (ShardDispatchItem item : request.items()) {
            String dedupKey = ShardDedupKeyHasher.forTask(parent.id(), item.shardIndex());
            if (uniqueByDedupKey.putIfAbsent(dedupKey, item) != null) {
                duplicateInRequest++;
            }
        }

        Set<String> existingDedupKeys = findExistingDedupKeys(conn, uniqueByDedupKey.keySet());
        List<JobExecution> toInsert = new ArrayList<>(uniqueByDedupKey.size());
        int skipped = duplicateInRequest;
        for (Map.Entry<String, ShardDispatchItem> entry : uniqueByDedupKey.entrySet()) {
            String dedupKey = entry.getKey();
            if (existingDedupKeys.contains(dedupKey)) {
                skipped++;
                continue;
            }
            ShardDispatchItem item = entry.getValue();
            toInsert.add(buildShardTaskChild(
                    parent, idGenerator.generate(), item, request.shardTotal(), dedupKey, request.dispatchedAtMs()));
        }

        if (!toInsert.isEmpty()) {
            JdbcExecutionWriter.insertActiveAndColdBatch(conn, toInsert, dialect);
        }
        return new ShardDispatchResult(true, toInsert.size(), skipped);
    }

    /**
     * 按 {@code shard_index} 游标分页读取指定父汇总下的 {@code SHARD_TASK} 子分片结果（恒定内存消费）。
     */
    public static ShardResultPage queryShardResults(Connection conn,
                                                    String parentExecutionId,
                                                    int afterShardIndex,
                                                    int limit,
                                                    SqlDialect dialect) throws SQLException {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return ShardResultPage.empty(afterShardIndex);
        }
        int effectiveLimit = limit > 0
                ? Math.min(limit, ShardingDefaults.MAX_REDUCE_PAGE_SIZE)
                : ShardingDefaults.DEFAULT_REDUCE_PAGE_SIZE;
        String sql = dialect.applyLimit(SELECT_SHARD_RESULTS_BASE_SQL);
        List<ShardResultItem> fetched = new ArrayList<>(effectiveLimit + 1);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, parentExecutionId);
            ps.setInt(2, afterShardIndex);
            ps.setInt(3, effectiveLimit + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer shardIdx = JdbcSupport.getNullableInt(rs, "shard_index");
                    if (shardIdx == null || shardIdx < 0) {
                        continue;
                    }
                    fetched.add(new ShardResultItem(
                            rs.getString("id"),
                            shardIdx,
                            JobExecutionStatus.valueOf(rs.getString("status")),
                            rs.getString("result_summary"),
                            rs.getString("output_json"),
                            rs.getString("error_code"),
                            rs.getString("error_message")
                    ));
                }
            }
        }
        boolean hasMore = fetched.size() > effectiveLimit;
        List<ShardResultItem> items = hasMore ? fetched.subList(0, effectiveLimit) : fetched;
        int nextCursor = items.isEmpty() ? afterShardIndex : items.get(items.size() - 1).shardIndex();
        return new ShardResultPage(items, nextCursor, hasMore);
    }

    /**
     * 聚合查询指定父汇总实例下所有 {@code SHARD_TASK} 子分片的各状态计数。
     */
    public static ShardSummaryStats getShardSummary(Connection conn, String parentExecutionId) throws SQLException {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return ShardSummaryStats.empty();
        }
        int pending = 0;
        int running = 0;
        int succeeded = 0;
        int failed = 0;
        int cancelled = 0;
        int discarded = 0;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_SHARD_SUMMARY_SQL)) {
            ps.setString(1, parentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String status = rs.getString("status");
                    int count = rs.getInt("cnt");
                    if (JobExecutionStatus.PENDING.name().equals(status)) {
                        pending = count;
                    } else if (JobExecutionStatus.RUNNING.name().equals(status)) {
                        running = count;
                    } else if (JobExecutionStatus.SUCCEEDED.name().equals(status)) {
                        succeeded = count;
                    } else if (JobExecutionStatus.FAILED.name().equals(status)) {
                        failed = count;
                    } else if (JobExecutionStatus.CANCELLED.name().equals(status)) {
                        cancelled = count;
                    } else if (JobExecutionStatus.DISCARDED.name().equals(status)) {
                        discarded = count;
                    }
                }
            }
        }
        int total = pending + running + succeeded + failed + cancelled + discarded;
        return new ShardSummaryStats(total, pending, running, succeeded, failed, cancelled, discarded);
    }

    // ===== 3. 三阶段终态推进、快速止损、父收口与级联取消 =====

    /**
     * 当任一动态切片子执行（{@code SHARD_MAP} / {@code SHARD_TASK} / {@code SHARD_REDUCE}）进入终态时，
     * 在已锁父定义行的事务内原子驱动状态机流转：
     * <ul>
     *   <li>{@code SHARD_MAP} 失败/取消：级联取消已落盘残留分片并收口父实例；</li>
     *   <li>{@code SHARD_MAP} 成功：更新 {@code shard_total}，0 分片直转 Reduce 或成功，N 分片唤醒工作组；</li>
     *   <li>{@code SHARD_TASK} 终态：若失败且开启 {@code shardFailFast} 立即批量止损其余活跃分片，
     *       全部终态后按策略派发 {@code SHARD_REDUCE} 或收口父实例；未收口且释放分片并发槽时唤醒工作组；</li>
     *   <li>{@code SHARD_REDUCE} 终态：携带 {@code output_json} 收口父实例并触发定义级防风暴告警。</li>
     * </ul>
     */
    public static SettlementOutcome onSubExecutionTerminal(Connection conn,
                                                           ExecutionKind subKind,
                                                           String parentExecutionId,
                                                           JobExecutionStatus terminalStatus,
                                                           String subOutputJson,
                                                           long settledAtMs,
                                                           UuidV7Generator idGenerator,
                                                           SqlDialect dialect,
                                                           JobJsonCodec jsonCodec,
                                                           TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return SettlementOutcome.notSettled();
        }
        // 严格遵守 definition -> active -> cold 锁序：先锁定热表 SHARD_PARENT 行再读取冷表快照
        ParentActiveState activeState = loadParentActiveState(conn, parentExecutionId, dialect);
        if (activeState == null || activeState.executionKind() != ExecutionKind.SHARD_PARENT) {
            return SettlementOutcome.notSettled();
        }
        ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId);
        if (parent == null || parent.status().isTerminal()) {
            return SettlementOutcome.notSettled();
        }
        DefinitionShardingFlags flags = loadDefinitionShardingFlags(conn, parent.definitionId());

        if (subKind == ExecutionKind.SHARD_MAP) {
            if (terminalStatus == JobExecutionStatus.SUCCEEDED) {
                ShardMapMetadata meta = parseMapMetadata(subOutputJson, jsonCodec);
                if (meta != null) {
                    try (PreparedStatement ps = conn.prepareStatement(UPDATE_PARENT_SHARD_TOTAL_SQL)) {
                        ps.setInt(1, meta.shardTotal());
                        ps.setLong(2, settledAtMs);
                        ps.setString(3, parent.id());
                        ps.executeUpdate();
                    }
                }
                if (activeState.cancelRequested() || parent.cancelRequested()) {
                    // 父实例在 SHARD_MAP 结算瞬间被取消：级联取消已落盘子分片
                    cancelActiveChildrenBatch(conn, parent.id(), false, "CANCELLED", "动态切片父执行已取消", settledAtMs);
                }
                SettlementOutcome outcome = tryAdvanceOrSettleParent(
                        conn, parentExecutionId, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                if (!outcome.settled() && (meta == null || meta.shardTotal() > 0)) {
                    Set<String> wakes = new LinkedHashSet<>(outcome.wakeupWorkerGroups());
                    wakes.add(parent.workerGroup());
                    return new SettlementOutcome(false, outcome.events(), wakes);
                }
                return outcome;
            }
            // SHARD_MAP 失败或被取消：若先前批次已落盘部分分片，立即批量止损
            String code = terminalStatus == JobExecutionStatus.CANCELLED ? "CANCELLED" : ERROR_CODE_SHARD_MAP_FAILED;
            String msg = terminalStatus == JobExecutionStatus.CANCELLED
                    ? "SHARD_MAP 拆片阶段已取消，终止剩余分片"
                    : "SHARD_MAP 拆片阶段失败，终止剩余分片";
            cancelActiveChildrenBatch(conn, parent.id(), true, code, msg, settledAtMs);
            return tryAdvanceOrSettleParent(
                    conn, parentExecutionId, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        }

        if (subKind == ExecutionKind.SHARD_TASK) {
            if (terminalStatus == JobExecutionStatus.FAILED && flags.shardFailFast()) {
                // shardTasksOnly=false：同时向仍在分批拆片中的 SHARD_MAP 置位 cancel_requested=1，
                // 阻断后续批次继续落盘（SHARD_REDUCE 尚未创建，不受影响）
                cancelActiveChildrenBatch(
                        conn, parent.id(), false, ERROR_CODE_SHARD_FAIL_FAST, "同作业分片失败触发快速止损取消", settledAtMs);
            }
            return tryAdvanceOrSettleParent(
                    conn, parentExecutionId, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        }

        // SHARD_REDUCE 终态：直接收口父汇总实例
        return tryAdvanceOrSettleParent(
                conn, parentExecutionId, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
    }

    /**
     * 检查并推进或收口指定 {@code SHARD_PARENT}（同时供终态回调、级联取消与孤儿父巡检自愈复用）。
     */
    public static SettlementOutcome tryAdvanceOrSettleParent(Connection conn,
                                                             String parentExecutionId,
                                                             long settledAtMs,
                                                             UuidV7Generator idGenerator,
                                                             SqlDialect dialect,
                                                             JobJsonCodec jsonCodec,
                                                             TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return SettlementOutcome.notSettled();
        }
        // 严格遵守 definition -> active -> cold 锁序：先锁定热表 SHARD_PARENT 行再读取冷表快照
        ParentActiveState activeState = loadParentActiveState(conn, parentExecutionId, dialect);
        if (activeState == null || activeState.executionKind() != ExecutionKind.SHARD_PARENT) {
            return SettlementOutcome.notSettled();
        }
        ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId);
        if (parent == null || parent.status().isTerminal()) {
            return SettlementOutcome.notSettled();
        }
        DefinitionShardingFlags flags = loadDefinitionShardingFlags(conn, parent.definitionId());

        // 1. 统计热表活跃子执行分布（O(活跃子数)，走 idx_ateng_job_active_parent 索引）
        ActiveChildrenCounts activeCounts = countActiveChildren(conn, parentExecutionId);
        ShardSummaryStats stats = getShardSummary(conn, parentExecutionId);

        // 实时刷新父汇总进度的 result_summary 供运行期可观测
        if (stats.total() > 0) {
            try (PreparedStatement ps = conn.prepareStatement(UPDATE_PARENT_PROGRESS_SQL)) {
                ps.setString(1, truncate(stats.toSummaryString(), MAX_SUMMARY_LENGTH));
                ps.setLong(2, settledAtMs);
                ps.setString(3, parentExecutionId);
                ps.executeUpdate();
            }
        }

        if (activeCounts.totalActive() > 0) {
            // 仍有活跃子执行：若开启了分片并发上限且存在待认领 PENDING 分片，释放槽位后立即唤醒工作组
            if (flags.shardMaxConcurrency() > 0 && activeCounts.pendingTasks() > 0) {
                return new SettlementOutcome(false, List.of(), Set.of(parent.workerGroup()));
            }
            return SettlementOutcome.notSettled();
        }

        // 2. 全部活跃子执行已清零：读取 SHARD_MAP 与 SHARD_REDUCE 终态快照判定下一步
        PhaseExecutionSnapshot mapPhase = loadLatestPhase(conn, parentExecutionId, ExecutionKind.SHARD_MAP);
        PhaseExecutionSnapshot reducePhase = loadLatestPhase(conn, parentExecutionId, ExecutionKind.SHARD_REDUCE);

        // 2.1 若 SHARD_REDUCE 已存在且终态，按 Reduce + 分片汇总规则最终收口父实例
        if (reducePhase != null) {
            return settleParentAfterReduce(
                    conn, parent, stats, reducePhase, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        }

        // 2.2 若 SHARD_MAP 未成功（FAILED / CANCELLED / 缺失），直接收口父实例
        if (mapPhase == null || mapPhase.status() != JobExecutionStatus.SUCCEEDED) {
            JobExecutionStatus parentStatus;
            String errorCode;
            String errorMessage;
            if (mapPhase != null && mapPhase.status() == JobExecutionStatus.FAILED) {
                parentStatus = JobExecutionStatus.FAILED;
                errorCode = (mapPhase.errorCode() != null && !mapPhase.errorCode().isBlank())
                        ? mapPhase.errorCode()
                        : ERROR_CODE_SHARD_MAP_FAILED;
                errorMessage = (mapPhase.errorMessage() != null && !mapPhase.errorMessage().isBlank())
                        ? mapPhase.errorMessage()
                        : "动态切片 SHARD_MAP 阶段执行失败";
            } else {
                parentStatus = stats.failed() > 0 ? JobExecutionStatus.FAILED : JobExecutionStatus.CANCELLED;
                errorCode = parentStatus == JobExecutionStatus.FAILED ? ERROR_CODE_SHARD_TASK_FAILED : "CANCELLED";
                errorMessage = parentStatus == JobExecutionStatus.FAILED
                        ? "动态切片子分片失败（" + stats.toSummaryString() + "）"
                        : "动态切片在拆片阶段已取消（" + stats.toSummaryString() + "）";
            }
            return settleParentAtomically(
                    conn, parent, parentStatus, stats.toSummaryString(), null, errorCode, errorMessage,
                    stats.total(), settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        }

        // 2.3 SHARD_MAP 已成功且全部分片已终态：判定是否派发 SHARD_REDUCE
        ShardMapMetadata meta = parseMapMetadata(mapPhase.outputJson(), jsonCodec);
        int effectiveTotal = meta != null ? meta.shardTotal() : stats.total();
        boolean reduceEnabled = meta != null && meta.reduceEnabled();

        boolean allShardsClean = stats.failed() == 0 && stats.cancelled() == 0 && stats.discarded() == 0;
        boolean allowPartialReduce = stats.failed() > 0 && flags.shardReduceOnPartialFailure();
        if (reduceEnabled && !parent.cancelRequested() && (allShardsClean || allowPartialReduce) && idGenerator != null) {
            if (insertShardReduceIfAbsent(conn, parent, effectiveTotal, settledAtMs, idGenerator, dialect)) {
                return new SettlementOutcome(false, List.of(), Set.of(parent.workerGroup()));
            }
        }

        // 2.4 无需 Reduce 或因取消/失败跳过 Reduce：直接收口父汇总实例
        JobExecutionStatus parentStatus;
        String errorCode = null;
        String errorMessage = null;
        if (stats.failed() > 0) {
            parentStatus = JobExecutionStatus.FAILED;
            errorCode = ERROR_CODE_SHARD_TASK_FAILED;
            errorMessage = "动态切片子分片失败 " + stats.failed() + "/" + effectiveTotal
                    + " 个（" + stats.toSummaryString() + "）";
        } else if (parent.cancelRequested() || stats.cancelled() > 0) {
            parentStatus = JobExecutionStatus.CANCELLED;
            errorCode = "CANCELLED";
            errorMessage = "动态切片执行已取消（" + stats.toSummaryString() + "）";
        } else {
            parentStatus = JobExecutionStatus.SUCCEEDED;
        }
        return settleParentAtomically(
                conn, parent, parentStatus, stats.toSummaryString(), null, errorCode, errorMessage,
                effectiveTotal, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
    }

    /**
     * 在已锁父定义行的事务内原子级联取消活跃 {@code SHARD_PARENT}（含 {@code PENDING} 排队与 {@code RUNNING} 各阶段）。
     */
    public static CancelOutcome cancelShardingParentCascade(Connection conn,
                                                            String parentExecutionId,
                                                            long nowMs,
                                                            UuidV7Generator idGenerator,
                                                            SqlDialect dialect,
                                                            JobJsonCodec jsonCodec,
                                                            TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        ParentActiveState activeState = loadParentActiveState(conn, parentExecutionId, dialect);
        if (activeState == null) {
            return CancelOutcome.of(CancelResult.NOT_FOUND);
        }

        // 1. 排队/延迟态 PENDING 父汇总实例：尚未派发 SHARD_MAP、未占槽位，直接删热表置冷表 CANCELLED
        if (activeState.status() == JobExecutionStatus.PENDING) {
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_PARENT_ACTIVE_SQL)) {
                ps.setString(1, parentExecutionId);
                deleted = ps.executeUpdate();
            }
            if (deleted != 1) {
                return CancelOutcome.of(CancelResult.NOT_FOUND);
            }
            ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId);
            String summary = ShardSummaryStats.empty().toSummaryString();
            String message = "动态切片父执行在待调度排队期间已取消";
            try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_PARENT_COLD_SQL)) {
                ps.setLong(1, nowMs);
                ps.setString(2, summary);
                ps.setString(3, message);
                ps.setLong(4, nowMs);
                ps.setString(5, parentExecutionId);
                ps.executeUpdate();
            }
            if (scheduleCalculator != null) {
                JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, jsonCodec, parentExecutionId, nowMs);
            }
            List<ExecutionEvent> events = new ArrayList<>(1);
            if (parent != null) {
                events.add(new ExecutionEvent(
                        ExecutionEventType.EXECUTION_CANCELLED,
                        parent.id(),
                        parent.tenantId(),
                        parent.definitionKey(),
                        parent.workerGroup(),
                        parent.handlerName(),
                        parent.attempt(),
                        nowMs,
                        summary,
                        "CANCELLED",
                        message
                ));
            }
            return CancelOutcome.of(CancelResult.CANCELLED_IMMEDIATELY, events);
        }

        // 2. 运行态 RUNNING 父汇总实例：严格遵守 active -> cold 顺序，先置位热表父取消并级联处理活跃子行，再同步冷表父取消标志
        try (PreparedStatement ps = conn.prepareStatement(MARK_PARENT_CANCEL_ACTIVE_SQL)) {
            ps.setString(1, parentExecutionId);
            ps.executeUpdate();
        }
        cancelActiveChildrenBatch(conn, parentExecutionId, false, "CANCELLED", "父动态切片执行已取消", nowMs);
        try (PreparedStatement ps = conn.prepareStatement(MARK_PARENT_CANCEL_COLD_SQL)) {
            ps.setLong(1, nowMs);
            ps.setString(2, parentExecutionId);
            ps.executeUpdate();
        }

        // 3. 若全部活跃子执行均已立即终态，则同事务收口父汇总并释放槽位
        SettlementOutcome settlement = tryAdvanceOrSettleParent(
                conn, parentExecutionId, nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        if (settlement.settled()) {
            return new CancelOutcome(
                    CancelResult.CANCELLED_IMMEDIATELY, settlement.events(), settlement.wakeupWorkerGroups());
        }
        return CancelOutcome.of(CancelResult.CANCEL_REQUESTED);
    }

    /**
     * 供 {@code OverlappingPolicy.CANCEL_PREVIOUS} 批量取消前序活跃实例后调用：
     * 检查同一定义下所有仍滞留热表的 {@code RUNNING SHARD_PARENT}，若其子执行均已终态则立刻原子收口。
     */
    public static List<ExecutionEvent> settleCompletedParentsForDefinition(Connection conn,
                                                                           String definitionId,
                                                                           long nowMs,
                                                                           SqlDialect dialect,
                                                                           JobJsonCodec jsonCodec)
            throws SQLException {
        List<String> parentIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_SHARD_PARENTS_BY_DEF_SQL)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    parentIds.add(rs.getString("id"));
                }
            }
        }
        if (parentIds.isEmpty()) {
            return List.of();
        }
        List<ExecutionEvent> events = new ArrayList<>();
        for (String parentId : parentIds) {
            SettlementOutcome outcome = tryAdvanceOrSettleParent(
                    conn, parentId, nowMs, null, dialect, jsonCodec, null);
            events.addAll(outcome.events());
        }
        return events;
    }

    // ===== 4. 内部辅助方法 =====

    private static SettlementOutcome settleParentAfterReduce(Connection conn,
                                                             ParentSnapshot parent,
                                                             ShardSummaryStats stats,
                                                             PhaseExecutionSnapshot reducePhase,
                                                             long settledAtMs,
                                                             UuidV7Generator idGenerator,
                                                             SqlDialect dialect,
                                                             JobJsonCodec jsonCodec,
                                                             TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        int effectiveTotal = parent.shardTotal() != null ? parent.shardTotal() : stats.total();
        String baseSummary = stats.toSummaryString();
        String combinedSummary = (reducePhase.resultSummary() != null && !reducePhase.resultSummary().isBlank())
                ? baseSummary + " | reduce: " + reducePhase.resultSummary()
                : baseSummary;

        JobExecutionStatus parentStatus;
        String parentOutputJson = reducePhase.outputJson();
        String errorCode = null;
        String errorMessage = null;

        if (reducePhase.status() == JobExecutionStatus.FAILED) {
            parentStatus = JobExecutionStatus.FAILED;
            parentOutputJson = null;
            errorCode = (reducePhase.errorCode() != null && !reducePhase.errorCode().isBlank())
                    ? reducePhase.errorCode()
                    : ERROR_CODE_SHARD_REDUCE_FAILED;
            errorMessage = (reducePhase.errorMessage() != null && !reducePhase.errorMessage().isBlank())
                    ? reducePhase.errorMessage()
                    : "动态切片 SHARD_REDUCE 汇总阶段失败";
        } else if (reducePhase.status() == JobExecutionStatus.CANCELLED) {
            if (stats.failed() > 0) {
                parentStatus = JobExecutionStatus.FAILED;
                errorCode = ERROR_CODE_SHARD_TASK_FAILED;
                errorMessage = "动态切片子分片失败且汇总已取消（" + baseSummary + "）";
            } else {
                parentStatus = JobExecutionStatus.CANCELLED;
                errorCode = "CANCELLED";
                errorMessage = "动态切片汇总阶段已取消（" + baseSummary + "）";
            }
        } else {
            // SHARD_REDUCE 成功：全部分片成功则父 SUCCEEDED；若系容错部分失败汇总则父仍为 FAILED（保留 Reduce 输出供排障与后续续跑）
            if (stats.failed() > 0) {
                parentStatus = JobExecutionStatus.FAILED;
                errorCode = ERROR_CODE_SHARD_TASK_FAILED;
                errorMessage = "动态切片部分分片失败 " + stats.failed() + "/" + effectiveTotal
                        + " 个（已完成容错汇总，" + baseSummary + "）";
            } else if (parent.cancelRequested() || stats.cancelled() > 0) {
                parentStatus = JobExecutionStatus.CANCELLED;
                errorCode = "CANCELLED";
                errorMessage = "动态切片执行已取消（" + baseSummary + "）";
            } else {
                parentStatus = JobExecutionStatus.SUCCEEDED;
            }
        }

        return settleParentAtomically(
                conn, parent, parentStatus, combinedSummary, parentOutputJson, errorCode, errorMessage,
                effectiveTotal, settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
    }

    private static SettlementOutcome settleParentAtomically(Connection conn,
                                                            ParentSnapshot parent,
                                                            JobExecutionStatus terminalStatus,
                                                            String resultSummary,
                                                            String outputJson,
                                                            String errorCode,
                                                            String errorMessage,
                                                            int shardTotal,
                                                            long settledAtMs,
                                                            UuidV7Generator idGenerator,
                                                            SqlDialect dialect,
                                                            JobJsonCodec jsonCodec,
                                                            TriggerScheduleCalculator scheduleCalculator)
            throws SQLException {
        // 1. 删除父热表行作为原子 Fencing 守卫，彻底杜绝并发双收口与双释放槽位
        int deleted;
        try (PreparedStatement ps = conn.prepareStatement(DELETE_PARENT_ACTIVE_SQL)) {
            ps.setString(1, parent.id());
            deleted = ps.executeUpdate();
        }
        if (deleted != 1) {
            return SettlementOutcome.notSettled();
        }

        String safeSummary = truncate(resultSummary, MAX_SUMMARY_LENGTH);
        String safeErrorMessage = truncate(errorMessage, MAX_ERROR_MESSAGE_LENGTH);
        int clobType = dialect != null ? dialect.clobSqlType() : java.sql.Types.VARCHAR;

        // 2. 更新父冷表终态、聚合摘要、受控 output_json 与 shard_total
        try (PreparedStatement ps = conn.prepareStatement(SETTLE_PARENT_COLD_SQL)) {
            ps.setString(1, terminalStatus.name());
            ps.setLong(2, settledAtMs);
            JdbcSupport.setNullableString(ps, 3, safeSummary);
            JdbcSupport.setNullableClob(ps, 4, outputJson, clobType);
            JdbcSupport.setNullableString(ps, 5, errorCode);
            JdbcSupport.setNullableString(ps, 6, safeErrorMessage);
            ps.setInt(7, shardTotal);
            ps.setLong(8, settledAtMs);
            ps.setString(9, parent.id());
            ps.executeUpdate();
        }

        // 3. 释放父级 running_count，按父实例触发单次三阶防风暴告警并按需回填 FIXED_DELAY
        JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parent.definitionId());

        ExecutionEventType eventType = switch (terminalStatus) {
            case SUCCEEDED -> ExecutionEventType.EXECUTION_SUCCEEDED;
            case CANCELLED -> ExecutionEventType.EXECUTION_CANCELLED;
            default -> ExecutionEventType.EXECUTION_FAILED;
        };

        List<ExecutionEvent> events = new ArrayList<>(2);
        events.add(new ExecutionEvent(
                eventType,
                parent.id(),
                parent.tenantId(),
                parent.definitionKey(),
                parent.workerGroup(),
                parent.handlerName(),
                parent.attempt(),
                settledAtMs,
                safeSummary,
                errorCode,
                safeErrorMessage
        ));
        // 作为工作流节点派发的动态切片父实例不触发底层 JobDefinition 告警，由所属 WorkflowDefinition 统一聚合告警
        if (!parent.isWorkflowNode()) {
            JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                    conn,
                    new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                            parent.definitionId(),
                            parent.id(),
                            parent.attempt(),
                            terminalStatus,
                            settledAtMs,
                            errorCode,
                            safeErrorMessage
                    ),
                    dialect
            ).ifPresent(events::add);
        }

        if (scheduleCalculator != null) {
            JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, jsonCodec, parent.id(), settledAtMs);
        }

        // 4. 槽位释放后同事务推进同定义下排队的到期 SHARD_PARENT / BROADCAST_PARENT
        Set<String> wakeupGroups = new LinkedHashSet<>();
        ActivationBatch shardingActivated = activateDuePendingParentsForDefinition(
                conn, parent.definitionId(), settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        wakeupGroups.addAll(shardingActivated.wakeupWorkerGroups());
        JdbcBroadcastSupport.ActivationBatch broadcastActivated =
                JdbcBroadcastSupport.activateDuePendingParentsForDefinition(
                        conn, parent.definitionId(), settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        events.addAll(broadcastActivated.events());
        wakeupGroups.addAll(broadcastActivated.wakeupWorkerGroups());
        return new SettlementOutcome(true, events, wakeupGroups);
    }

    /**
     * 集合级批量取消活跃子执行（O(1) 往返，适配万片级规模与 Oracle 无 IN 上限限制）。
     */
    private static void cancelActiveChildrenBatch(Connection conn,
                                                  String parentExecutionId,
                                                  boolean shardTasksOnly,
                                                  String errorCode,
                                                  String errorMessage,
                                                  long nowMs) throws SQLException {
        String safeErrorMsg = truncate(errorMessage, MAX_ERROR_MESSAGE_LENGTH);
        // 1. 删除全部未认领 PENDING 子执行热表行，并仅将已离热表的冷表 PENDING 置为 CANCELLED
        String deleteActiveSql = shardTasksOnly
                ? DELETE_PENDING_SHARD_TASKS_ACTIVE_SQL
                : DELETE_PENDING_CHILDREN_ACTIVE_ALL_SQL;
        int deletedPending;
        try (PreparedStatement ps = conn.prepareStatement(deleteActiveSql)) {
            ps.setString(1, parentExecutionId);
            deletedPending = ps.executeUpdate();
        }
        if (deletedPending > 0) {
            String updateColdSql = shardTasksOnly
                    ? CANCEL_ORPHAN_PENDING_SHARD_TASKS_COLD_SQL
                    : CANCEL_ORPHAN_PENDING_CHILDREN_COLD_ALL_SQL;
            try (PreparedStatement ps = conn.prepareStatement(updateColdSql)) {
                ps.setLong(1, nowMs);
                ps.setString(2, errorCode);
                ps.setString(3, safeErrorMsg);
                ps.setLong(4, nowMs);
                ps.setString(5, parentExecutionId);
                ps.executeUpdate();
            }
        }
        // 2. 向所有正在 RUNNING 的子执行双表批量置位 cancel_requested = 1，由心跳协作感知取消
        String markActiveSql = shardTasksOnly
                ? MARK_RUNNING_SHARD_TASKS_CANCEL_ACTIVE_SQL
                : MARK_RUNNING_CHILDREN_CANCEL_ACTIVE_ALL_SQL;
        int markedRunning;
        try (PreparedStatement ps = conn.prepareStatement(markActiveSql)) {
            ps.setString(1, parentExecutionId);
            markedRunning = ps.executeUpdate();
        }
        if (markedRunning > 0) {
            String markColdSql = shardTasksOnly
                    ? MARK_RUNNING_SHARD_TASKS_CANCEL_COLD_SQL
                    : MARK_RUNNING_CHILDREN_CANCEL_COLD_ALL_SQL;
            try (PreparedStatement ps = conn.prepareStatement(markColdSql)) {
                ps.setLong(1, nowMs);
                ps.setString(2, parentExecutionId);
                ps.executeUpdate();
            }
        }
    }

    private static boolean insertShardReduceIfAbsent(Connection conn,
                                                     ParentSnapshot parent,
                                                     int shardTotal,
                                                     long nowMs,
                                                     UuidV7Generator idGenerator,
                                                     SqlDialect dialect) throws SQLException {
        String dedupKey = ShardDedupKeyHasher.forReduce(parent.id());
        if (existsShardDedupKey(conn, dedupKey)) {
            return false;
        }
        String rootId = parent.rootExecutionId() != null ? parent.rootExecutionId() : parent.id();
        JobExecution reduceChild = new JobExecution(
                idGenerator.generate(),
                parent.tenantId(),
                parent.definitionId(),
                parent.definitionKey(),
                parent.workerGroup(),
                parent.handlerName(),
                parent.triggerSource(),
                parent.triggeredBy(),
                JobExecutionStatus.PENDING,
                nowMs,
                null,
                null,
                1,
                parent.maxRetries(),
                0,
                null,
                false,
                null,
                parent.paramsSnapshot(),
                null,
                null,
                null,
                null,
                parent.traceParent(),
                null,
                parent.id(),
                rootId,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_REDUCE,
                null,
                null,
                shardTotal,
                dedupKey,
                null,
                null
        );
        JdbcExecutionWriter.insertActiveAndCold(conn, reduceChild, dialect);
        return true;
    }

    private static JobExecution buildInheritedSucceededShard(JobExecution newParent,
                                                             String taskId,
                                                             SourceShardRow sourceRow,
                                                             int shardTotal,
                                                             String dedupKey,
                                                             long nowMs) {
        String rootId = newParent.rootExecutionId() != null ? newParent.rootExecutionId() : newParent.id();
        long startedAt = sourceRow.startedAt() != null ? sourceRow.startedAt() : nowMs;
        long finishedAt = sourceRow.finishedAt() != null ? sourceRow.finishedAt() : nowMs;
        return new JobExecution(
                taskId,
                newParent.tenantId(),
                newParent.definitionId(),
                newParent.definitionKey(),
                newParent.workerGroup(),
                newParent.handlerName(),
                newParent.triggerSource(),
                newParent.triggeredBy(),
                JobExecutionStatus.SUCCEEDED,
                nowMs,
                startedAt,
                finishedAt,
                // 0 显式标识该分片为零重算继承复用的历史快照（未实际派发执行），与真实补跑分片（attempt >= 1）精准区分
                0,
                newParent.maxRetries(),
                0,
                sourceRow.leaseOwner(),
                false,
                null,
                sourceRow.paramsSnapshot(),
                sourceRow.resultSummary(),
                null,
                null,
                null,
                newParent.traceParent(),
                null,
                newParent.id(),
                rootId,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_TASK,
                sourceRow.outputJson(),
                sourceRow.shardIndex(),
                shardTotal,
                dedupKey,
                sourceRow.id(),
                null
        );
    }

    private static JobExecution buildResumedPendingShard(JobExecution newParent,
                                                         String taskId,
                                                         SourceShardRow sourceRow,
                                                         int shardTotal,
                                                         String dedupKey,
                                                         long nowMs) {
        String rootId = newParent.rootExecutionId() != null ? newParent.rootExecutionId() : newParent.id();
        return new JobExecution(
                taskId,
                newParent.tenantId(),
                newParent.definitionId(),
                newParent.definitionKey(),
                newParent.workerGroup(),
                newParent.handlerName(),
                newParent.triggerSource(),
                newParent.triggeredBy(),
                JobExecutionStatus.PENDING,
                nowMs,
                null,
                null,
                1,
                newParent.maxRetries(),
                0,
                null,
                false,
                null,
                sourceRow.paramsSnapshot(),
                null,
                null,
                null,
                null,
                newParent.traceParent(),
                null,
                newParent.id(),
                rootId,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_TASK,
                null,
                sourceRow.shardIndex(),
                shardTotal,
                dedupKey,
                sourceRow.id(),
                null
        );
    }

    private static int countSourceShardTasks(Connection conn, String sourceParentExecutionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(COUNT_SOURCE_SHARD_TASKS_SQL)) {
            ps.setString(1, sourceParentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static int countNonSucceededShardTasks(Connection conn, String sourceParentExecutionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(COUNT_NON_SUCCEEDED_SHARD_TASKS_SQL)) {
            ps.setString(1, sourceParentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static List<SourceShardRow> loadSourceShardBatch(Connection conn,
                                                             String sql,
                                                             String sourceParentExecutionId,
                                                             int afterShardIndex,
                                                             int limit) throws SQLException {
        List<SourceShardRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sourceParentExecutionId);
            ps.setInt(2, afterShardIndex);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer shardIdx = JdbcSupport.getNullableInt(rs, "shard_index");
                    if (shardIdx == null || shardIdx < 0) {
                        continue;
                    }
                    rows.add(new SourceShardRow(
                            rs.getString("id"),
                            shardIdx,
                            JobExecutionStatus.valueOf(rs.getString("status")),
                            JdbcSupport.getNullableLong(rs, "started_at"),
                            JdbcSupport.getNullableLong(rs, "finished_at"),
                            rs.getString("lease_owner"),
                            rs.getString("params_snapshot"),
                            rs.getString("result_summary"),
                            rs.getString("output_json")
                    ));
                }
            }
        }
        return rows;
    }

    private static JobExecution buildShardTaskChild(ParentSnapshot parent,
                                                    String taskId,
                                                    ShardDispatchItem item,
                                                    int shardTotal,
                                                    String dedupKey,
                                                    long nowMs) {
        String rootId = parent.rootExecutionId() != null ? parent.rootExecutionId() : parent.id();
        return new JobExecution(
                taskId,
                parent.tenantId(),
                parent.definitionId(),
                parent.definitionKey(),
                parent.workerGroup(),
                parent.handlerName(),
                parent.triggerSource(),
                parent.triggeredBy(),
                JobExecutionStatus.PENDING,
                nowMs,
                null,
                null,
                1,
                parent.maxRetries(),
                0,
                null,
                false,
                null,
                item.paramsSnapshot(),
                null,
                null,
                null,
                null,
                parent.traceParent(),
                null,
                parent.id(),
                rootId,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_TASK,
                null,
                item.shardIndex(),
                shardTotal,
                dedupKey,
                null,
                null
        );
    }

    private static Set<String> findExistingDedupKeys(Connection conn, Set<String> candidateKeys) throws SQLException {
        if (candidateKeys.isEmpty()) {
            return Set.of();
        }
        List<String> all = new ArrayList<>(candidateKeys);
        Set<String> existing = new HashSet<>();
        for (int start = 0; start < all.size(); start += MAX_IN_CLAUSE_CHUNK) {
            List<String> chunk = all.subList(start, Math.min(all.size(), start + MAX_IN_CLAUSE_CHUNK));
            StringBuilder sql = new StringBuilder(
                    "SELECT shard_dedup_key FROM ateng_job_execution WHERE 1 = 1");
            List<Object> params = new ArrayList<>(chunk.size());
            JdbcSupport.appendInClause(sql, "shard_dedup_key", chunk, params);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                JdbcSupport.bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        existing.add(rs.getString(1));
                    }
                }
            }
        }
        return existing;
    }

    private static boolean existsShardDedupKey(Connection conn, String dedupKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(EXISTS_SHARD_DEDUP_KEY_SQL)) {
            ps.setString(1, dedupKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static ActiveChildrenCounts countActiveChildren(Connection conn, String parentExecutionId)
            throws SQLException {
        int activeMap = 0;
        int pendingTasks = 0;
        int runningTasks = 0;
        int activeReduce = 0;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_CHILDREN_COUNTS_SQL)) {
            ps.setString(1, parentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String kind = rs.getString("execution_kind");
                    String status = rs.getString("status");
                    int cnt = rs.getInt("cnt");
                    if (ExecutionKind.SHARD_MAP.name().equals(kind)) {
                        activeMap += cnt;
                    } else if (ExecutionKind.SHARD_TASK.name().equals(kind)) {
                        if (JobExecutionStatus.PENDING.name().equals(status)) {
                            pendingTasks += cnt;
                        } else {
                            runningTasks += cnt;
                        }
                    } else if (ExecutionKind.SHARD_REDUCE.name().equals(kind)) {
                        activeReduce += cnt;
                    }
                }
            }
        }
        return new ActiveChildrenCounts(activeMap, pendingTasks, runningTasks, activeReduce);
    }

    private static PhaseExecutionSnapshot loadLatestPhase(Connection conn,
                                                          String parentExecutionId,
                                                          ExecutionKind kind) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_PHASE_EXECUTION_SQL)) {
            ps.setString(1, parentExecutionId);
            ps.setString(2, kind.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new PhaseExecutionSnapshot(
                        rs.getString("id"),
                        JobExecutionStatus.valueOf(rs.getString("status")),
                        rs.getString("result_summary"),
                        rs.getString("output_json"),
                        rs.getString("error_code"),
                        rs.getString("error_message")
                );
            }
        }
    }

    private static DefinitionShardingFlags loadDefinitionShardingFlags(Connection conn, String definitionId)
            throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return DefinitionShardingFlags.defaults();
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_DEF_SHARDING_FLAGS_SQL)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return DefinitionShardingFlags.defaults();
                }
                return new DefinitionShardingFlags(
                        Math.max(0, rs.getInt("shard_max_concurrency")),
                        rs.getInt("shard_fail_fast") == 1,
                        rs.getInt("shard_reduce_on_partial_failure") == 1
                );
            }
        }
    }

    private static ParentActiveState loadParentActiveState(Connection conn, String parentId, SqlDialect dialect)
            throws SQLException {
        String sql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_ACTIVE_PARENT_STATE_BASE_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_PARENT_STATE_BASE_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, parentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ParentActiveState(
                        JdbcSupport.parseEnumOrDefault(
                                rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                        JobExecutionStatus.valueOf(rs.getString("status")),
                        rs.getInt("cancel_requested") == 1
                );
            }
        }
    }

    private static ParentSnapshot loadParentSnapshot(Connection conn, String parentExecutionId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_PARENT_SNAPSHOT_BASE_SQL)) {
            ps.setString(1, parentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ParentSnapshot(
                        rs.getString("id"),
                        rs.getString("tenant_id"),
                        rs.getString("definition_id"),
                        rs.getString("definition_key"),
                        rs.getString("worker_group"),
                        rs.getString("handler_name"),
                        TriggerSource.valueOf(rs.getString("trigger_source")),
                        rs.getString("triggered_by"),
                        JobExecutionStatus.valueOf(rs.getString("status")),
                        rs.getLong("scheduled_at"),
                        rs.getInt("attempt"),
                        rs.getInt("max_retries"),
                        rs.getInt("cancel_requested") == 1,
                        rs.getString("biz_key"),
                        rs.getString("params_snapshot"),
                        rs.getString("trace_parent"),
                        rs.getString("root_execution_id"),
                        JdbcSupport.parseEnumOrDefault(
                                rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                        JdbcSupport.getNullableInt(rs, "shard_total"),
                        rs.getString("resumed_from_execution_id"),
                        rs.getString("workflow_node_id"),
                        rs.getLong("created_at")
                );
            }
        }
    }

    private static ShardMapMetadata parseMapMetadata(String outputJson, JobJsonCodec jsonCodec) {
        if (outputJson == null || outputJson.isBlank() || jsonCodec == null) {
            return null;
        }
        try {
            return jsonCodec.fromJson(outputJson, ShardMapMetadata.class);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    // ===== 5. 内部返回记录类型 =====

    public record ResumableSource(
            ParentSnapshot parent,
            PhaseExecutionSnapshot mapPhase,
            int shardTotal,
            int nonSucceededShards
    ) {
    }

    private record SourceShardRow(
            String id,
            int shardIndex,
            JobExecutionStatus status,
            Long startedAt,
            Long finishedAt,
            String leaseOwner,
            String paramsSnapshot,
            String resultSummary,
            String outputJson
    ) {
    }

    public record SettlementOutcome(
            boolean settled,
            List<ExecutionEvent> events,
            Set<String> wakeupWorkerGroups
    ) {
        public static SettlementOutcome notSettled() {
            return new SettlementOutcome(false, List.of(), Set.of());
        }
    }

    public enum ActivationType {
        DISPATCHED,
        QUOTA_FULL,
        SKIPPED
    }

    public record ActivationOutcome(
            ActivationType type,
            String wakeupWorkerGroup
    ) {
        public static ActivationOutcome dispatched(String workerGroup) {
            return new ActivationOutcome(ActivationType.DISPATCHED, workerGroup);
        }

        public static ActivationOutcome quotaFull() {
            return new ActivationOutcome(ActivationType.QUOTA_FULL, null);
        }

        public static ActivationOutcome skipped() {
            return new ActivationOutcome(ActivationType.SKIPPED, null);
        }
    }

    public record ActivationBatch(
            int dispatchedCount,
            Set<String> wakeupWorkerGroups
    ) {
        public static ActivationBatch empty() {
            return new ActivationBatch(0, Set.of());
        }
    }

    private record DefinitionShardingFlags(
            int shardMaxConcurrency,
            boolean shardFailFast,
            boolean shardReduceOnPartialFailure
    ) {
        static DefinitionShardingFlags defaults() {
            return new DefinitionShardingFlags(0, false, false);
        }
    }

    private record ParentActiveState(ExecutionKind executionKind, JobExecutionStatus status, boolean cancelRequested) {
    }

    private record ActiveChildrenCounts(int activeMap, int pendingTasks, int runningTasks, int activeReduce) {
        int totalActive() {
            return activeMap + pendingTasks + runningTasks + activeReduce;
        }
    }

    private record PhaseExecutionSnapshot(
            String id,
            JobExecutionStatus status,
            String resultSummary,
            String outputJson,
            String errorCode,
            String errorMessage
    ) {
    }

    private record ParentSnapshot(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            TriggerSource triggerSource,
            String triggeredBy,
            JobExecutionStatus status,
            long scheduledAt,
            int attempt,
            int maxRetries,
            boolean cancelRequested,
            String bizKey,
            String paramsSnapshot,
            String traceParent,
            String rootExecutionId,
            ExecutionKind executionKind,
            Integer shardTotal,
            String resumedFromExecutionId,
            String workflowNodeId,
            long createdAt
    ) {
        boolean isWorkflowNode() {
            return workflowNodeId != null && !workflowNodeId.isBlank();
        }

        JobExecution asRunningExecution(long startedAtMs) {
            return new JobExecution(
                    id, tenantId, definitionId, definitionKey, workerGroup, handlerName,
                    triggerSource, triggeredBy, JobExecutionStatus.RUNNING, scheduledAt,
                    startedAtMs, null, attempt, maxRetries, 0, null, cancelRequested, bizKey,
                    paramsSnapshot, null, null, null, null, traceParent,
                    null, null, rootExecutionId, createdAt, startedAtMs, ExecutionKind.SHARD_PARENT,
                    null, null, shardTotal, null, resumedFromExecutionId, workflowNodeId
            );
        }
    }
}
