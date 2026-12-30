package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CancelOutcome;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * {@code BROADCAST} 父子轻聚合广播状态机共享 JDBC 原子原语。
 *
 * <p>集中封装在线可执行 {@code WorkerNode} 快照筛选、0 节点直转 {@code FAILED (NO_ONLINE_WORKERS)}、
 * 1 父 N 子扇出与父级 {@code running_count} 槽位记账、延迟/排队 {@code PENDING} 父实例到期激活、
 * 子执行全终态后原子收口父实例（含父级防风暴告警聚合与 {@code FIXED_DELAY} 回填）以及活跃父实例级联取消。</p>
 *
 * <p><strong>并发锁序与隔离级别契约</strong>：所有写入方法均要求调用方已开启数据库事务并先行锁定
 * {@code ateng_job_definition} 行，严格遵守 {@code definition -> active -> cold} 单向锁序；
 * 对支持 {@code SELECT ... FOR UPDATE} 的数据库（如 MySQL/MariaDB/PostgreSQL），关键状态回读采用
 * current read 规避 {@code REPEATABLE READ} 旧快照漏收口。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class JdbcBroadcastSupport {

    public static final String ERROR_CODE_NO_ONLINE_WORKERS = "NO_ONLINE_WORKERS";
    public static final String ERROR_CODE_TARGET_NODE_OFFLINE = "TARGET_NODE_OFFLINE";
    public static final String ERROR_CODE_BROADCAST_CHILD_FAILED = "BROADCAST_CHILD_FAILED";

    private static final String SELECT_ONLINE_NODES_BY_GROUP_SQL = """
            SELECT node_id, roles_mask, registered_handlers
            FROM ateng_job_worker_node
            WHERE worker_group = ? AND status = 'ONLINE'
            ORDER BY node_id ASC
            """;

    private static final String SELECT_NODE_ELIGIBILITY_SQL = """
            SELECT status, worker_group, roles_mask, registered_handlers
            FROM ateng_job_worker_node
            WHERE node_id = ?
            """;

    private static final String SELECT_EXECUTION_KIND_AND_PARENT_SQL = """
            SELECT execution_kind, parent_execution_id, root_execution_id, workflow_node_id
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String SELECT_PARENT_SNAPSHOT_BASE_SQL = """
            SELECT id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                   trigger_source, triggered_by, status, scheduled_at, attempt, max_retries,
                   biz_key, params_snapshot, trace_parent, root_execution_id, workflow_node_id, created_at
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String SELECT_CHILD_STATUSES_BASE_SQL = """
            SELECT status
            FROM ateng_job_execution
            WHERE parent_execution_id = ?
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
            SET status = ?, finished_at = ?, result_summary = ?, error_code = ?, error_message = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String FAIL_PENDING_PARENT_NO_WORKERS_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'FAILED', started_at = ?, finished_at = ?, result_summary = ?,
                error_code = ?, error_message = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String CANCEL_PENDING_PARENT_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                result_summary = ?, error_code = 'CANCELLED', error_message = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String SELECT_ACTIVE_STATUS_BASE_SQL = """
            SELECT status FROM ateng_job_execution_active WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_CHILDREN_BASE_SQL = """
            SELECT a.id, a.status
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE e.parent_execution_id = ?
            ORDER BY a.id ASC
            """;

    private static final String DELETE_PENDING_CHILD_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_PENDING_CHILD_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                error_code = 'CANCELLED', error_message = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String MARK_RUNNING_CANCEL_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String MARK_RUNNING_CANCEL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String SELECT_ACTIVE_PARENTS_BY_DEF_SQL = """
            SELECT a.id
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.definition_id = ? AND a.status = 'RUNNING' AND e.execution_kind = 'BROADCAST_PARENT'
            ORDER BY a.created_at ASC, a.id ASC
            """;

    private static final String SELECT_DUE_PENDING_PARENTS_BY_DEF_SQL = """
            SELECT a.id
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.definition_id = ?
              AND a.status = 'PENDING'
              AND a.scheduled_at <= ?
              AND e.execution_kind = 'BROADCAST_PARENT'
            ORDER BY a.scheduled_at ASC, a.id ASC
            """;

    private JdbcBroadcastSupport() {
    }

    // ===== 1. 在线节点快照查询与资格核验 =====

    /**
     * 在当前事务连接上筛选目标 {@code workerGroup} 下状态为 {@code ONLINE}、具备 {@link NodeRole#WORKER} 角色
     * 且 {@code registered_handlers} 精确包含 {@code handlerName} 的 {@code WorkerNode} ID 快照（按 {@code node_id ASC} 排序）。
     */
    public static List<String> findOnlineEligibleNodeIds(Connection conn,
                                                         String workerGroup,
                                                         String handlerName,
                                                         JobJsonCodec jsonCodec) throws SQLException {
        if (workerGroup == null || workerGroup.isBlank() || handlerName == null || handlerName.isBlank()) {
            return List.of();
        }
        Set<String> eligible = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ONLINE_NODES_BY_GROUP_SQL)) {
            ps.setString(1, workerGroup);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String nodeId = rs.getString("node_id");
                    int rolesMask = rs.getInt("roles_mask");
                    if (!NodeRole.hasRole(rolesMask, NodeRole.WORKER)) {
                        continue;
                    }
                    List<String> handlers = parseRegisteredHandlers(rs.getString("registered_handlers"), jsonCodec);
                    if (handlers.contains(handlerName)) {
                        eligible.add(nodeId);
                    }
                }
            }
        }
        return List.copyOf(eligible);
    }

    /**
     * 四维核验指定 {@code WorkerNode} 当前是否具备执行目标任务的完整资格：
     * 状态为 {@code ONLINE}、持有 {@link NodeRole#WORKER} 角色、归属目标 {@code workerGroup}
     * 且 {@code registered_handlers} 包含目标 {@code handlerName}。
     */
    public static boolean isWorkerNodeEligible(Connection conn,
                                               String nodeId,
                                               String workerGroup,
                                               String handlerName,
                                               JobJsonCodec jsonCodec) throws SQLException {
        if (nodeId == null || nodeId.isBlank()) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_NODE_ELIGIBILITY_SQL)) {
            ps.setString(1, nodeId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                if (!WorkerNodeStatus.ONLINE.name().equals(rs.getString("status"))) {
                    return false;
                }
                if (!NodeRole.hasRole(rs.getInt("roles_mask"), NodeRole.WORKER)) {
                    return false;
                }
                if (workerGroup != null && !Objects.equals(workerGroup, rs.getString("worker_group"))) {
                    return false;
                }
                if (handlerName != null && !handlerName.isBlank()) {
                    List<String> handlers = parseRegisteredHandlers(rs.getString("registered_handlers"), jsonCodec);
                    return handlers.contains(handlerName);
                }
                return true;
            }
        }
    }

    /**
     * 查询执行实例的 {@code execution_kind} 与 {@code parent_execution_id}（冷表主键点查）。
     */
    public static ExecutionKindRef loadExecutionKindAndParent(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXECUTION_KIND_AND_PARENT_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new ExecutionKindRef(ExecutionKind.STANDARD, null, null, null);
                }
                ExecutionKind kind = JdbcSupport.parseEnumOrDefault(
                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD);
                return new ExecutionKindRef(
                        kind,
                        rs.getString("parent_execution_id"),
                        rs.getString("root_execution_id"),
                        rs.getString("workflow_node_id")
                );
            }
        }
    }

    // ===== 2. 父子执行构造、0 节点直败、扇出落盘与待激活推进 =====

    /**
     * 将入队模板转为活跃期广播父汇总实例（热表 {@code status = RUNNING}、{@code lease_owner = NULL}、
     * {@code lease_until = NULL}，不被 {@code WorkerNode} 认领且不被租约巡检误回收）。
     */
    public static JobExecution asActiveBroadcastParent(JobExecution template, long startedAtMs) {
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
                ExecutionKind.BROADCAST_PARENT,
                null,
                null,
                null,
                null,
                template.resumedFromExecutionId(),
                template.workflowNodeId()
        );
    }

    /**
     * 将入队模板转为待扇出排队/延迟态广播父汇总实例（热表 {@code status = PENDING}，不占 {@code running_count}，
     * 不被 {@code WorkerNode} 认领；支持 {@code RESCHEDULE_IF_PENDING} 改期与到期/槽位释放后自动扇出）。
     */
    public static JobExecution asPendingBroadcastParent(JobExecution template) {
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
                ExecutionKind.BROADCAST_PARENT,
                null,
                null,
                null,
                null,
                template.resumedFromExecutionId(),
                template.workflowNodeId()
        );
    }

    /**
     * 构造 0 在线节点场景下直接进入终态 {@code FAILED (NO_ONLINE_WORKERS)} 的父汇总实例。
     */
    public static JobExecution asNoOnlineWorkersParent(JobExecution template, long failedAtMs) {
        String message = noOnlineWorkersMessage(template.workerGroup(), template.handlerName());
        return new JobExecution(
                template.id(),
                template.tenantId(),
                template.definitionId(),
                template.definitionKey(),
                template.workerGroup(),
                template.handlerName(),
                template.triggerSource(),
                template.triggeredBy(),
                JobExecutionStatus.FAILED,
                template.scheduledAt(),
                failedAtMs,
                failedAtMs,
                template.attempt(),
                template.maxRetries(),
                0,
                null,
                false,
                template.bizKey(),
                template.paramsSnapshot(),
                "total=0, succeeded=0, failed=0, cancelled=0",
                ERROR_CODE_NO_ONLINE_WORKERS,
                message,
                null,
                template.traceParent(),
                null,
                template.parentExecutionId(),
                template.rootExecutionId(),
                template.createdAt(),
                failedAtMs,
                ExecutionKind.BROADCAST_PARENT,
                null,
                null,
                null,
                null,
                template.resumedFromExecutionId(),
                template.workflowNodeId()
        );
    }

    /**
     * 基于父汇总实例与目标节点 ID 构造定向子执行（不携带 {@code bizKey} 避免与父热表唯一键冲突）。
     */
    public static JobExecution buildBroadcastChild(JobExecution parent, String childId, String targetNodeId) {
        String rootId = parent.rootExecutionId() != null ? parent.rootExecutionId() : parent.id();
        return new JobExecution(
                childId,
                parent.tenantId(),
                parent.definitionId(),
                parent.definitionKey(),
                parent.workerGroup(),
                parent.handlerName(),
                parent.triggerSource(),
                parent.triggeredBy(),
                JobExecutionStatus.PENDING,
                parent.scheduledAt(),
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
                targetNodeId,
                parent.id(),
                rootId,
                parent.createdAt(),
                parent.updatedAt(),
                ExecutionKind.BROADCAST_CHILD
        );
    }

    /**
     * 0 在线节点场景：仅向冷表写入终态 {@code FAILED (NO_ONLINE_WORKERS)} 父汇总实例（不写热表、不加槽位），
     * 并同事务评估三阶防风暴告警，返回父失败事件及可选告警事件。
     */
    public static List<ExecutionEvent> persistNoOnlineWorkersAndAlert(Connection conn,
                                                                      JobExecution template,
                                                                      long nowMs,
                                                                      SqlDialect dialect) throws SQLException {
        JobExecution failedParent = asNoOnlineWorkersParent(template, nowMs);
        JdbcExecutionWriter.insertColdOnly(conn, failedParent, dialect);

        List<ExecutionEvent> events = new ArrayList<>(2);
        events.add(new ExecutionEvent(
                ExecutionEventType.EXECUTION_FAILED,
                failedParent.id(),
                failedParent.tenantId(),
                failedParent.definitionKey(),
                failedParent.workerGroup(),
                failedParent.handlerName(),
                failedParent.attempt(),
                nowMs,
                failedParent.resultSummary(),
                failedParent.errorCode(),
                failedParent.errorMessage()
        ));
        // 作为工作流节点派发的广播父实例不触发底层 JobDefinition 告警，由所属 WorkflowDefinition 聚合告警
        if (failedParent.workflowNodeId() == null || failedParent.workflowNodeId().isBlank()) {
            JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                    conn,
                    new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                            failedParent.definitionId(),
                            failedParent.id(),
                            failedParent.attempt(),
                            JobExecutionStatus.FAILED,
                            nowMs,
                            failedParent.errorCode(),
                            failedParent.errorMessage()
                    ),
                    dialect
            ).ifPresent(events::add);
        }
        return events;
    }

    /**
     * 在父汇总实例已成功写入热冷双表且父级 {@code running_count} 已由调用方原子扣占后，扇出 N 条子执行。
     */
    public static void fanOutChildren(Connection conn,
                                      JobExecution runningParent,
                                      List<String> targetNodeIds,
                                      UuidV7Generator idGenerator,
                                      SqlDialect dialect) throws SQLException {
        for (String targetNodeId : targetNodeIds) {
            JobExecution child = buildBroadcastChild(runningParent, idGenerator.generate(), targetNodeId);
            JdbcExecutionWriter.insertActiveAndCold(conn, child, dialect);
        }
    }

    /**
     * 在已锁父定义行的事务内，尝试将指定已到期的 {@code PENDING} 广播父实例原子激活：
     * 获取定义级槽位后按最新在线节点快照扇出 N 条子执行，或 0 节点直转 {@code FAILED (NO_ONLINE_WORKERS)} 并触发告警。
     */
    public static ActivationOutcome tryActivatePendingBroadcastParent(
            Connection conn,
            String parentExecutionId,
            long nowMs,
            UuidV7Generator idGenerator,
            SqlDialect dialect,
            JobJsonCodec jsonCodec,
            TriggerScheduleCalculator scheduleCalculator) throws SQLException {
        ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId, dialect);
        if (parent == null || parent.status() != JobExecutionStatus.PENDING || parent.scheduledAt() > nowMs) {
            return ActivationOutcome.skipped();
        }
        // 严格遵守与 CLUSTER 一致的原子配额控制，杜绝 QUEUE / CANCEL_PREVIOUS / CONCURRENT 超发重叠
        if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, parent.definitionId())) {
            return ActivationOutcome.quotaFull();
        }

        List<String> onlineNodes = findOnlineEligibleNodeIds(
                conn, parent.workerGroup(), parent.handlerName(), jsonCodec);
        if (onlineNodes.isEmpty()) {
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_PARENT_ACTIVE_SQL)) {
                ps.setString(1, parentExecutionId);
                deleted = ps.executeUpdate();
            }
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parent.definitionId());
            if (deleted != 1) {
                return ActivationOutcome.skipped();
            }

            String summary = "total=0, succeeded=0, failed=0, cancelled=0";
            String message = noOnlineWorkersMessage(parent.workerGroup(), parent.handlerName());
            try (PreparedStatement ps = conn.prepareStatement(FAIL_PENDING_PARENT_NO_WORKERS_COLD_SQL)) {
                ps.setLong(1, nowMs);
                ps.setLong(2, nowMs);
                ps.setString(3, summary);
                ps.setString(4, ERROR_CODE_NO_ONLINE_WORKERS);
                ps.setString(5, message);
                ps.setLong(6, nowMs);
                ps.setString(7, parentExecutionId);
                ps.executeUpdate();
            }
            List<ExecutionEvent> events = new ArrayList<>(2);
            events.add(new ExecutionEvent(
                    ExecutionEventType.EXECUTION_FAILED,
                    parent.id(),
                    parent.tenantId(),
                    parent.definitionKey(),
                    parent.workerGroup(),
                    parent.handlerName(),
                    parent.attempt(),
                    nowMs,
                    summary,
                    ERROR_CODE_NO_ONLINE_WORKERS,
                    message
            ));
            if (!parent.isWorkflowNode()) {
                JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                        conn,
                        new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                                parent.definitionId(),
                                parent.id(),
                                parent.attempt(),
                                JobExecutionStatus.FAILED,
                                nowMs,
                                ERROR_CODE_NO_ONLINE_WORKERS,
                                message
                        ),
                        dialect
                ).ifPresent(events::add);
            }
            if (scheduleCalculator != null) {
                JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, jsonCodec, parent.id(), nowMs);
            }
            return ActivationOutcome.failedNoWorkers(events);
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
        fanOutChildren(conn, runningParent, onlineNodes, idGenerator, dialect);
        return ActivationOutcome.dispatched(parent.workerGroup());
    }

    /**
     * 在释放父定义槽位后的同一事务内，立即按 {@code scheduled_at ASC} 激活该定义下已到期的排队 {@code PENDING} 广播父实例，
     * 直至无到期排队实例或定义级槽位再次填满。
     */
    public static ActivationBatch activateDuePendingParentsForDefinition(
            Connection conn,
            String definitionId,
            long nowMs,
            UuidV7Generator idGenerator,
            SqlDialect dialect,
            JobJsonCodec jsonCodec,
            TriggerScheduleCalculator scheduleCalculator) throws SQLException {
        if (definitionId == null || definitionId.isBlank() || idGenerator == null || jsonCodec == null) {
            return ActivationBatch.empty();
        }
        List<String> pendingIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_DUE_PENDING_PARENTS_BY_DEF_SQL)) {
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
        int failed = 0;
        Set<String> wakeupGroups = new LinkedHashSet<>();
        List<ExecutionEvent> events = new ArrayList<>();
        for (String pendingId : pendingIds) {
            ActivationOutcome outcome = tryActivatePendingBroadcastParent(
                    conn, pendingId, nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
            if (outcome.type() == ActivationType.QUOTA_FULL) {
                break;
            }
            if (outcome.type() == ActivationType.DISPATCHED) {
                dispatched++;
                if (outcome.wakeupWorkerGroup() != null) {
                    wakeupGroups.add(outcome.wakeupWorkerGroup());
                }
            } else if (outcome.type() == ActivationType.FAILED_NO_WORKERS) {
                failed++;
                events.addAll(outcome.events());
            }
        }
        return new ActivationBatch(dispatched, failed, wakeupGroups, events);
    }

    // ===== 3. 父汇总原子收口与级联取消 =====

    /**
     * 在已锁父定义行的事务内检查 {@code parentExecutionId} 下是否全部子执行已进入终态：
     * 若全部终态，原子删除父热表、写父冷表聚合终态与统计摘要、释放父级 {@code running_count}、
     * 触发父级三阶防风暴告警、按需回填 {@code FIXED_DELAY} 并立即激活同定义下排队的到期广播父实例。
     */
    public static SettlementOutcome trySettleParentIfAllChildrenTerminal(
            Connection conn,
            String parentExecutionId,
            long settledAtMs,
            UuidV7Generator idGenerator,
            SqlDialect dialect,
            JobJsonCodec jsonCodec,
            TriggerScheduleCalculator scheduleCalculator) throws SQLException {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return SettlementOutcome.notSettled();
        }
        ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId, dialect);
        if (parent == null || parent.status().isTerminal()) {
            return SettlementOutcome.notSettled();
        }

        // 1. 聚合该父实例下全部子执行状态（支持行锁方言使用 FOR UPDATE current read 规避 InnoDB REPEATABLE READ 旧快照）
        int pending = 0;
        int running = 0;
        int succeeded = 0;
        int failed = 0;
        int cancelled = 0;
        int discarded = 0;
        String childStatusSql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_CHILD_STATUSES_BASE_SQL + " FOR UPDATE"
                : SELECT_CHILD_STATUSES_BASE_SQL;
        try (PreparedStatement ps = conn.prepareStatement(childStatusSql)) {
            ps.setString(1, parentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String statusRaw = rs.getString("status");
                    if (JobExecutionStatus.PENDING.name().equals(statusRaw)) {
                        pending++;
                    } else if (JobExecutionStatus.RUNNING.name().equals(statusRaw)) {
                        running++;
                    } else if (JobExecutionStatus.SUCCEEDED.name().equals(statusRaw)) {
                        succeeded++;
                    } else if (JobExecutionStatus.FAILED.name().equals(statusRaw)) {
                        failed++;
                    } else if (JobExecutionStatus.CANCELLED.name().equals(statusRaw)) {
                        cancelled++;
                    } else if (JobExecutionStatus.DISCARDED.name().equals(statusRaw)) {
                        discarded++;
                    }
                }
            }
        }
        if (pending > 0 || running > 0) {
            return SettlementOutcome.notSettled();
        }

        // 2. 以删除热表父行作为原子 Fencing 守卫，彻底杜绝并发双收口与双释放槽位
        int deleted;
        try (PreparedStatement ps = conn.prepareStatement(DELETE_PARENT_ACTIVE_SQL)) {
            ps.setString(1, parentExecutionId);
            deleted = ps.executeUpdate();
        }
        if (deleted != 1) {
            return SettlementOutcome.notSettled();
        }

        // 3. 判定父汇总终态（任一失败→FAILED；全成功→SUCCEEDED；其余含全取消/取消中止→CANCELLED）
        int total = succeeded + failed + cancelled + discarded;
        JobExecutionStatus terminalStatus;
        if (failed > 0) {
            terminalStatus = JobExecutionStatus.FAILED;
        } else if (total > 0 && succeeded == total) {
            terminalStatus = JobExecutionStatus.SUCCEEDED;
        } else {
            terminalStatus = JobExecutionStatus.CANCELLED;
        }

        StringBuilder summaryBuilder = new StringBuilder(64);
        summaryBuilder.append("total=").append(total)
                .append(", succeeded=").append(succeeded)
                .append(", failed=").append(failed)
                .append(", cancelled=").append(cancelled);
        if (discarded > 0) {
            summaryBuilder.append(", discarded=").append(discarded);
        }
        String resultSummary = summaryBuilder.toString();

        String errorCode = null;
        String errorMessage = null;
        ExecutionEventType eventType;
        if (terminalStatus == JobExecutionStatus.FAILED) {
            errorCode = ERROR_CODE_BROADCAST_CHILD_FAILED;
            errorMessage = "广播子执行失败 " + failed + "/" + total + " 个节点（" + resultSummary + "）";
            eventType = ExecutionEventType.EXECUTION_FAILED;
        } else if (terminalStatus == JobExecutionStatus.CANCELLED) {
            errorCode = "CANCELLED";
            errorMessage = "广播执行已取消（" + resultSummary + "）";
            eventType = ExecutionEventType.EXECUTION_CANCELLED;
        } else {
            eventType = ExecutionEventType.EXECUTION_SUCCEEDED;
        }

        // 4. 更新父冷表终态与摘要，释放父级 running_count，按父实例触发防风暴告警并回填 FIXED_DELAY
        try (PreparedStatement ps = conn.prepareStatement(SETTLE_PARENT_COLD_SQL)) {
            ps.setString(1, terminalStatus.name());
            ps.setLong(2, settledAtMs);
            JdbcSupport.setNullableString(ps, 3, resultSummary);
            JdbcSupport.setNullableString(ps, 4, errorCode);
            JdbcSupport.setNullableString(ps, 5, errorMessage);
            ps.setLong(6, settledAtMs);
            ps.setString(7, parentExecutionId);
            ps.executeUpdate();
        }
        JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parent.definitionId());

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
                resultSummary,
                errorCode,
                errorMessage
        ));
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
                            errorMessage
                    ),
                    dialect
            ).ifPresent(events::add);
        }

        if (scheduleCalculator != null) {
            JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, jsonCodec, parent.id(), settledAtMs);
        }

        // 5. 槽位释放后立即推进同定义下已到期排队的 PENDING 广播或动态切片父实例（实现 QUEUE / CANCEL_PREVIOUS 零延迟无重叠接力）
        ActivationBatch activated = activateDuePendingParentsForDefinition(
                conn, parent.definitionId(), settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        events.addAll(activated.events());
        Set<String> wakeupGroups = new LinkedHashSet<>(activated.wakeupWorkerGroups());
        JdbcShardingSupport.ActivationBatch shardingActivated =
                JdbcShardingSupport.activateDuePendingParentsForDefinition(
                        conn, parent.definitionId(), settledAtMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        wakeupGroups.addAll(shardingActivated.wakeupWorkerGroups());
        return new SettlementOutcome(true, events, wakeupGroups);
    }

    /**
     * 在已锁父定义行的事务内原子级联取消活跃 {@code BROADCAST_PARENT}（含排队态 {@code PENDING} 与运行态 {@code RUNNING}）：
     * <ul>
     *   <li>若父实例处于排队/延迟态 {@code PENDING}，直接删热表、置冷表 {@code CANCELLED} 并返回 {@link CancelResult#CANCELLED_IMMEDIATELY}；</li>
     *   <li>若父实例处于 {@code RUNNING}，取消全部 {@code PENDING} 子执行并向全部 {@code RUNNING} 子执行及父实例置位 {@code cancel_requested = 1}；
     *       全部子终态时立即收口父实例释放槽位、回传全部终态/告警事件与待唤醒工作组。</li>
     * </ul>
     */
    public static CancelOutcome cancelBroadcastParentCascade(
            Connection conn,
            String parentExecutionId,
            long nowMs,
            UuidV7Generator idGenerator,
            SqlDialect dialect,
            JobJsonCodec jsonCodec,
            TriggerScheduleCalculator scheduleCalculator) throws SQLException {
        JobExecutionStatus activeStatus = loadActiveStatus(conn, parentExecutionId, dialect);
        if (activeStatus == null) {
            return CancelOutcome.of(CancelResult.NOT_FOUND);
        }

        // 1. 排队/延迟态 PENDING 广播父实例：尚未扇出、未占 running_count，直接删热表并置冷表 CANCELLED
        if (activeStatus == JobExecutionStatus.PENDING) {
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_PARENT_ACTIVE_SQL)) {
                ps.setString(1, parentExecutionId);
                deleted = ps.executeUpdate();
            }
            if (deleted != 1) {
                return CancelOutcome.of(CancelResult.NOT_FOUND);
            }
            ParentSnapshot parent = loadParentSnapshot(conn, parentExecutionId, dialect);
            String summary = "total=0, succeeded=0, failed=0, cancelled=0";
            String message = "广播父执行在待扇出排队期间已取消";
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

        // 2. 运行态 RUNNING 广播父实例：扫描全部活跃子执行并按状态分别立即取消或置位协作取消标记
        String activeChildrenSql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_ACTIVE_CHILDREN_BASE_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_CHILDREN_BASE_SQL;
        List<ActiveChildRow> activeChildren = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(activeChildrenSql)) {
            ps.setString(1, parentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    activeChildren.add(new ActiveChildRow(
                            rs.getString("id"),
                            JobExecutionStatus.valueOf(rs.getString("status"))
                    ));
                }
            }
        }

        for (ActiveChildRow child : activeChildren) {
            if (child.status() == JobExecutionStatus.PENDING) {
                int deleted;
                try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_CHILD_ACTIVE_SQL)) {
                    ps.setString(1, child.id());
                    deleted = ps.executeUpdate();
                }
                if (deleted == 1) {
                    try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_CHILD_COLD_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setString(2, "父广播执行已取消");
                        ps.setLong(3, nowMs);
                        ps.setString(4, child.id());
                        ps.executeUpdate();
                    }
                    continue;
                }
            }
            // 原为 RUNNING 或 PENDING 瞬间被认领：双表置位 cancel_requested = 1
            int marked;
            try (PreparedStatement ps = conn.prepareStatement(MARK_RUNNING_CANCEL_ACTIVE_SQL)) {
                ps.setString(1, child.id());
                marked = ps.executeUpdate();
            }
            if (marked == 1) {
                try (PreparedStatement ps = conn.prepareStatement(MARK_RUNNING_CANCEL_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setString(2, child.id());
                    ps.executeUpdate();
                }
            }
        }

        // 3. 同步给父实例双表置位 cancel_requested = 1
        try (PreparedStatement ps = conn.prepareStatement(MARK_RUNNING_CANCEL_ACTIVE_SQL)) {
            ps.setString(1, parentExecutionId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(MARK_RUNNING_CANCEL_COLD_SQL)) {
            ps.setLong(1, nowMs);
            ps.setString(2, parentExecutionId);
            ps.executeUpdate();
        }

        // 4. 若全部子执行均已终态（例如原全为 PENDING 或部分已终态），立即收口父实例释放槽位并完整返回衍生事件
        SettlementOutcome settlement = trySettleParentIfAllChildrenTerminal(
                conn, parentExecutionId, nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        if (settlement.settled()) {
            return new CancelOutcome(
                    CancelResult.CANCELLED_IMMEDIATELY, settlement.events(), settlement.wakeupWorkerGroups());
        }
        return CancelOutcome.of(CancelResult.CANCEL_REQUESTED);
    }

    /**
     * 供 {@code OverlappingPolicy.CANCEL_PREVIOUS} 批量取消前序活跃实例后调用：
     * 检查同一定义下所有仍滞留热表的 {@code RUNNING} {@code BROADCAST_PARENT}，若其全部子执行已被取消或终态则立刻原子收口。
     */
    public static List<ExecutionEvent> settleCompletedParentsForDefinition(
            Connection conn,
            String definitionId,
            long nowMs,
            SqlDialect dialect) throws SQLException {
        List<String> parentIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_PARENTS_BY_DEF_SQL)) {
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
            // CANCEL_PREVIOUS 场景下后续马上会由外层写入新一轮触发，此处传入 null 避免重复激活
            SettlementOutcome outcome = trySettleParentIfAllChildrenTerminal(
                    conn, parentId, nowMs, null, dialect, null, null);
            events.addAll(outcome.events());
        }
        return events;
    }

    private static String noOnlineWorkersMessage(String workerGroup, String handlerName) {
        return "目标工作组 [" + workerGroup + "] 下无在线可执行节点（handler=" + handlerName + "）";
    }

    private static JobExecutionStatus loadActiveStatus(Connection conn, String executionId, SqlDialect dialect)
            throws SQLException {
        String sql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_ACTIVE_STATUS_BASE_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_STATUS_BASE_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? JobExecutionStatus.valueOf(rs.getString("status")) : null;
            }
        }
    }

    private static ParentSnapshot loadParentSnapshot(Connection conn, String parentExecutionId, SqlDialect dialect)
            throws SQLException {
        String sql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_PARENT_SNAPSHOT_BASE_SQL + " FOR UPDATE"
                : SELECT_PARENT_SNAPSHOT_BASE_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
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
                        rs.getString("biz_key"),
                        rs.getString("params_snapshot"),
                        rs.getString("trace_parent"),
                        rs.getString("root_execution_id"),
                        rs.getString("workflow_node_id"),
                        rs.getLong("created_at")
                );
            }
        }
    }

    private static List<String> parseRegisteredHandlers(String json, JobJsonCodec jsonCodec) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<?> raw = jsonCodec.fromJson(json, List.class);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> handlers = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (item != null) {
                handlers.add(String.valueOf(item));
            }
        }
        return handlers;
    }

    public record ExecutionKindRef(
            ExecutionKind executionKind,
            String parentExecutionId,
            String rootExecutionId,
            String workflowNodeId
    ) {
        public ExecutionKindRef(ExecutionKind executionKind, String parentExecutionId) {
            this(executionKind, parentExecutionId, null, null);
        }

        public boolean isBroadcastChild() {
            return executionKind == ExecutionKind.BROADCAST_CHILD;
        }

        public boolean isBroadcastParent() {
            return executionKind == ExecutionKind.BROADCAST_PARENT;
        }

        public boolean isShardingParent() {
            return executionKind == ExecutionKind.SHARD_PARENT;
        }

        public boolean isShardingSubExecution() {
            return executionKind != null && executionKind.isShardingSubExecution();
        }

        public boolean isQuotaExemptChild() {
            return executionKind != null && executionKind.isQuotaExemptChild();
        }

        public boolean isWorkflowNode() {
            return executionKind == ExecutionKind.WORKFLOW_NODE
                    || (workflowNodeId != null && !workflowNodeId.isBlank());
        }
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
        FAILED_NO_WORKERS,
        QUOTA_FULL,
        SKIPPED
    }

    public record ActivationOutcome(
            ActivationType type,
            String wakeupWorkerGroup,
            List<ExecutionEvent> events
    ) {
        public static ActivationOutcome dispatched(String workerGroup) {
            return new ActivationOutcome(ActivationType.DISPATCHED, workerGroup, List.of());
        }

        public static ActivationOutcome failedNoWorkers(List<ExecutionEvent> events) {
            return new ActivationOutcome(ActivationType.FAILED_NO_WORKERS, null, List.copyOf(events));
        }

        public static ActivationOutcome quotaFull() {
            return new ActivationOutcome(ActivationType.QUOTA_FULL, null, List.of());
        }

        public static ActivationOutcome skipped() {
            return new ActivationOutcome(ActivationType.SKIPPED, null, List.of());
        }
    }

    public record ActivationBatch(
            int dispatchedCount,
            int failedCount,
            Set<String> wakeupWorkerGroups,
            List<ExecutionEvent> events
    ) {
        public static ActivationBatch empty() {
            return new ActivationBatch(0, 0, Set.of(), List.of());
        }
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
            String bizKey,
            String paramsSnapshot,
            String traceParent,
            String rootExecutionId,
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
                    startedAtMs, null, attempt, maxRetries, 0, null, false, bizKey,
                    paramsSnapshot, null, null, null, null, traceParent,
                    null, null, rootExecutionId, createdAt, startedAtMs, ExecutionKind.BROADCAST_PARENT,
                    null, null, null, null, null, workflowNodeId
            );
        }
    }

    private record ActiveChildRow(String id, JobExecutionStatus status) {
    }
}
