package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.id.BizKeyHasher;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelOutcome;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkflowAdvanceResult;
import io.github.atengk.job.core.model.WorkflowCancelOutcome;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunCreateOutcome;
import io.github.atengk.job.core.model.WorkflowRunQuery;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.WorkflowRunStore;
import io.github.atengk.job.core.workflow.WorkflowDagExecutionPlanner;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * 基于标准 JDBC 的数据库集中式 {@link WorkflowRunStore} 状态机存储实现，兼容全部 9 套内置与 ANSI 方言。
 *
 * <p><strong>全局死锁预防与锁序契约</strong>：所有推进事务严格遵守
 * {@code ateng_job_workflow -> ateng_job_workflow_run -> ateng_job_workflow_node_run -> ateng_job_definition
 * -> ateng_job_execution_active -> ateng_job_execution} 单向锁序；绝不在持有 {@code ateng_job_definition}
 * 锁的完成回调事务内反向锁定 {@code ateng_job_workflow_run}，而是提交后以独立短事务零延迟推进，并由调度循环兜底扫描。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class JdbcWorkflowRunStore implements WorkflowRunStore {

    private static final int MAX_CONFLICT_ROUNDS = 5;
    private static final int MAX_TRANSIENT_RETRIES = 6;
    private static final int MAX_FOLLOWUP_CHAIN = 4;

    static final String RUN_COLUMNS = """
            id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
            status, failure_policy, scheduled_at, started_at, finished_at, cancel_requested,
            biz_key, input_json, dag_snapshot_json, resumed_from_run_id,
            result_summary, error_code, error_message, version, created_at, updated_at
            """;

    static final String NODE_COLUMNS = """
            id, run_id, tenant_id, node_id, node_type, status,
            definition_key, execution_id, reused_from_execution_id, resume_at,
            output_json, error_code, error_message, started_at, finished_at,
            version, created_at, updated_at
            """;

    private static final String INSERT_RUN_SQL = """
            INSERT INTO ateng_job_workflow_run (
                id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
                status, failure_policy, scheduled_at, started_at, finished_at, cancel_requested,
                biz_key, active_biz_key_hash, input_json, dag_snapshot_json, resumed_from_run_id,
                result_summary, error_code, error_message, version, created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?
            )
            """;

    private static final String INSERT_NODE_SQL = """
            INSERT INTO ateng_job_workflow_node_run (
                id, run_id, tenant_id, node_id, node_type, status,
                definition_key, execution_id, reused_from_execution_id, resume_at,
                output_json, error_code, error_message, started_at, finished_at,
                version, created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?
            )
            """;

    private static final String SELECT_RUN_BY_ID_SQL = "SELECT " + RUN_COLUMNS
            + " FROM ateng_job_workflow_run WHERE id = ?";

    private static final String SELECT_RUN_META_BY_ID_SQL = """
            SELECT workflow_id, status FROM ateng_job_workflow_run WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_BY_BIZ_HASH_BASE_SQL = """
            SELECT id, status FROM ateng_job_workflow_run WHERE active_biz_key_hash = ?
            """;

    private static final String RESCHEDULE_PENDING_RUN_SQL = """
            UPDATE ateng_job_workflow_run
            SET scheduled_at = ?, input_json = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String LOCK_WORKFLOW_FOR_UPDATE_SQL = """
            SELECT id FROM ateng_job_workflow WHERE id = ? FOR UPDATE
            """;

    private static final String LOCK_WORKFLOW_UPDATE_SQL = """
            UPDATE ateng_job_workflow SET updated_at = updated_at WHERE id = ?
            """;

    private static final String EXISTS_WORKFLOW_SQL = """
            SELECT 1 FROM ateng_job_workflow WHERE id = ?
            """;

    private static final String ATOMIC_ACQUIRE_WORKFLOW_SLOT_SQL = """
            UPDATE ateng_job_workflow
            SET running_count = running_count + 1
            WHERE id = ?
              AND (
                  (overlapping_policy = 'CONCURRENT' AND (max_concurrency <= 0 OR running_count < max_concurrency))
                  OR (overlapping_policy <> 'CONCURRENT' AND running_count < 1)
              )
            """;

    private static final String DEC_WORKFLOW_RUNNING_COUNT_SQL = """
            UPDATE ateng_job_workflow
            SET running_count = CASE WHEN running_count > 0 THEN running_count - 1 ELSE 0 END
            WHERE id = ?
            """;

    private static final String PROMOTE_RUN_TO_RUNNING_SQL = """
            UPDATE ateng_job_workflow_run
            SET status = 'RUNNING', started_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String SETTLE_RUN_TERMINAL_SQL = """
            UPDATE ateng_job_workflow_run
            SET status = ?, finished_at = ?, active_biz_key_hash = NULL,
                result_summary = ?, error_code = ?, error_message = ?,
                version = version + 1, updated_at = ?
            WHERE id = ? AND status IN ('PENDING', 'RUNNING')
            """;

    private static final String SELECT_NODES_BY_RUN_ID_SQL = "SELECT " + NODE_COLUMNS
            + " FROM ateng_job_workflow_node_run WHERE run_id = ? ORDER BY created_at ASC, node_id ASC";

    private static final String UPDATE_NODE_RUN_SQL = """
            UPDATE ateng_job_workflow_node_run
            SET status = ?, execution_id = ?, resume_at = ?, output_json = ?,
                error_code = ?, error_message = ?, started_at = ?, finished_at = ?,
                version = version + 1, updated_at = ?
            WHERE id = ?
            """;

    private static final String SELECT_EXEC_TERMINAL_SNAPSHOT_SQL = """
            SELECT status, output_json, error_code, error_message, started_at, finished_at
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String SELECT_TARGET_DEF_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name,
                   default_params, max_retries, execution_mode
            FROM ateng_job_definition
            WHERE tenant_id = ? AND definition_key = ?
            """;

    private static final String SELECT_DUE_PENDING_RUNS_BASE_SQL = """
            SELECT id FROM ateng_job_workflow_run
            WHERE status = 'PENDING' AND scheduled_at <= ?
            ORDER BY scheduled_at ASC, id ASC
            """;

    private static final String SELECT_NEXT_PENDING_RUN_FOR_WF_BASE_SQL = """
            SELECT id FROM ateng_job_workflow_run
            WHERE workflow_id = ? AND status = 'PENDING' AND scheduled_at <= ?
            ORDER BY scheduled_at ASC, id ASC
            """;

    private static final String SELECT_DUE_DELAY_RUN_IDS_BASE_SQL = """
            SELECT DISTINCT run_id FROM ateng_job_workflow_node_run
            WHERE status = 'WAITING_DELAY' AND resume_at <= ?
            ORDER BY run_id ASC
            """;

    private static final String SELECT_TERMINAL_TASK_RUN_IDS_BASE_SQL = """
            SELECT DISTINCT n.run_id
            FROM ateng_job_workflow_node_run n
            INNER JOIN ateng_job_execution e ON e.id = n.execution_id
            WHERE n.status = 'RUNNING'
              AND e.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'DISCARDED')
            ORDER BY n.run_id ASC
            """;

    private static final String SELECT_CANCELLING_RUN_IDS_BASE_SQL = """
            SELECT r.id
            FROM ateng_job_workflow_run r
            WHERE r.status = 'RUNNING'
              AND r.cancel_requested = 1
              AND (
                  EXISTS (
                      SELECT 1 FROM ateng_job_workflow_node_run n
                      WHERE n.run_id = r.id AND n.status = 'WAITING_DELAY'
                  )
                  OR EXISTS (
                      SELECT 1 FROM ateng_job_workflow_node_run n
                      INNER JOIN ateng_job_execution_active a ON a.id = n.execution_id
                      WHERE n.run_id = r.id AND n.status = 'RUNNING' AND a.cancel_requested = 0
                  )
                  OR NOT EXISTS (
                      SELECT 1 FROM ateng_job_workflow_node_run n
                      WHERE n.run_id = r.id AND n.status IN ('RUNNING', 'WAITING_DELAY')
                  )
              )
            ORDER BY r.id ASC
            """;

    private static final String MARK_RUN_CANCEL_REQUESTED_SQL = """
            UPDATE ateng_job_workflow_run
            SET cancel_requested = 1, version = version + 1, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String CANCEL_PENDING_RUN_TERMINAL_SQL = """
            UPDATE ateng_job_workflow_run
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                active_biz_key_hash = NULL, result_summary = ?,
                error_code = 'CANCELLED', error_message = ?,
                version = version + 1, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String SELECT_EXEC_CANCEL_META_SQL = """
            SELECT id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                   attempt, execution_kind
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_EXEC_STATUS_BASE_SQL = """
            SELECT status FROM ateng_job_execution_active WHERE id = ?
            """;

    private static final String DELETE_PENDING_EXEC_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_PENDING_EXEC_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                error_code = 'CANCELLED', error_message = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String MARK_RUNNING_EXEC_CANCEL_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String MARK_RUNNING_EXEC_CANCEL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final JobJsonCodec jsonCodec;
    private final UuidV7Generator idGenerator;
    private final String lockRunByIdSql;
    private final String selectActiveByBizHashSql;
    private final String selectDuePendingRunsSql;
    private final String selectNextPendingRunForWfSql;
    private final String selectDueDelayRunIdsSql;
    private final String selectTerminalTaskRunIdsSql;
    private final String selectCancellingRunIdsSql;
    private final String selectActiveExecStatusSql;

    public JdbcWorkflowRunStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider), new DefaultJobJsonCodec(), Clock.systemUTC());
    }

    public JdbcWorkflowRunStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect, new DefaultJobJsonCodec(), Clock.systemUTC());
    }

    public JdbcWorkflowRunStore(ConnectionProvider connectionProvider,
                                SqlDialect dialect,
                                JobJsonCodec jsonCodec) {
        this(connectionProvider, dialect, jsonCodec, Clock.systemUTC());
    }

    public JdbcWorkflowRunStore(ConnectionProvider connectionProvider,
                                SqlDialect dialect,
                                JobJsonCodec jsonCodec,
                                Clock clock) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.jsonCodec = jsonCodec != null ? jsonCodec : new DefaultJobJsonCodec();
        this.idGenerator = new UuidV7Generator(clock != null ? clock : Clock.systemUTC());
        this.lockRunByIdSql = dialect.supportsSelectForUpdate()
                ? SELECT_RUN_BY_ID_SQL + " FOR UPDATE"
                : SELECT_RUN_BY_ID_SQL;
        this.selectActiveByBizHashSql = dialect.supportsSelectForUpdate()
                ? SELECT_ACTIVE_BY_BIZ_HASH_BASE_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_BY_BIZ_HASH_BASE_SQL;
        this.selectDuePendingRunsSql = dialect.applyLimit(SELECT_DUE_PENDING_RUNS_BASE_SQL);
        this.selectNextPendingRunForWfSql = dialect.applyLimit(SELECT_NEXT_PENDING_RUN_FOR_WF_BASE_SQL);
        this.selectDueDelayRunIdsSql = dialect.applyLimit(SELECT_DUE_DELAY_RUN_IDS_BASE_SQL);
        this.selectTerminalTaskRunIdsSql = dialect.applyLimit(SELECT_TERMINAL_TASK_RUN_IDS_BASE_SQL);
        this.selectCancellingRunIdsSql = dialect.applyLimit(SELECT_CANCELLING_RUN_IDS_BASE_SQL);
        this.selectActiveExecStatusSql = dialect.supportsSelectForUpdate()
                ? SELECT_ACTIVE_EXEC_STATUS_BASE_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_EXEC_STATUS_BASE_SQL;
    }

    // ===== 1. 创建运行实例（含活跃 bizKey 幂等与外层事务 Savepoint 保护） =====

    @Override
    public WorkflowRunCreateOutcome createRun(WorkflowRun run,
                                              List<WorkflowNodeRun> initialNodes,
                                              BizKeyConflictPolicy conflictPolicy,
                                              long nowMs) {
        Objects.requireNonNull(run, "run 不能为空");
        BizKeyConflictPolicy effectivePolicy = conflictPolicy != null
                ? conflictPolicy
                : BizKeyConflictPolicy.IGNORE_EXISTING;
        String activeBizKeyHash = run.status().isActive()
                ? BizKeyHasher.hashOrNull(run.tenantId(), run.workflowKey(), run.bizKey())
                : null;

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                WorkflowRunCreateOutcome outcome = doCreateRun(
                        conn, run, initialNodes, activeBizKeyHash, effectivePolicy, nowMs, externalTx);
                if (!externalTx) {
                    conn.commit();
                }
                return outcome;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("创建 WorkflowRun 失败: " + run.id(), e);
            } catch (RuntimeException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw e;
            } finally {
                if (!externalTx) {
                    JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private WorkflowRunCreateOutcome doCreateRun(Connection conn,
                                                 WorkflowRun run,
                                                 List<WorkflowNodeRun> initialNodes,
                                                 String activeBizKeyHash,
                                                 BizKeyConflictPolicy policy,
                                                 long nowMs,
                                                 boolean externalTx) throws SQLException {
        for (int round = 0; round < MAX_CONFLICT_ROUNDS; round++) {
            Savepoint sp = externalTx || activeBizKeyHash != null ? setSavepointQuietly(conn) : null;
            try {
                insertRunAndNodes(conn, run, activeBizKeyHash, initialNodes, dialect);
                if (sp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, sp);
                }
                return new WorkflowRunCreateOutcome(run.id(), true, false, run.scheduledAt() <= nowMs);
            } catch (SQLException ex) {
                if (activeBizKeyHash == null || !dialect.isUniqueConstraintViolation(ex)) {
                    if (sp != null) {
                        JdbcSupport.rollbackToSavepointQuietly(conn, sp);
                    }
                    throw ex;
                }
                if (sp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, sp);
                } else if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
            }

            // 命中活跃 bizKey 唯一键冲突：按策略裁决 IGNORE_EXISTING / RESCHEDULE_IF_PENDING
            ActiveRunRef existing = findActiveRunByBizHash(conn, activeBizKeyHash);
            if (existing == null) {
                // 冲突对象刚刚进入终态释放了 active_biz_key_hash，下一轮重试插入
                continue;
            }
            if (policy == BizKeyConflictPolicy.IGNORE_EXISTING) {
                return new WorkflowRunCreateOutcome(existing.id(), false, false, false);
            }
            // RESCHEDULE_IF_PENDING
            if (existing.status() != WorkflowRunStatus.PENDING) {
                throw new ExecutionAlreadyRunningException(
                        existing.id(), run.workflowKey(), run.bizKey()
                );
            }
            try (PreparedStatement ps = conn.prepareStatement(RESCHEDULE_PENDING_RUN_SQL)) {
                ps.setLong(1, run.scheduledAt());
                JdbcSupport.setNullableClob(ps, 2, run.inputJson(), dialect.clobSqlType());
                ps.setLong(3, nowMs);
                ps.setString(4, existing.id());
                int updated = ps.executeUpdate();
                if (updated == 1) {
                    return new WorkflowRunCreateOutcome(existing.id(), false, true, run.scheduledAt() <= nowMs);
                }
            }
        }
        throw new JobConflictException(
                JobConflictException.CODE_BIZ_KEY_CONFLICT,
                "创建 WorkflowRun 连续命中活跃 bizKey 竞争，请稍后重试: " + run.bizKey()
        );
    }

    // ===== 2. 集中式状态机原子推进 =====

    @Override
    public WorkflowAdvanceResult advanceRun(String runId,
                                            long nowMs,
                                            Collection<WorkflowConditionEvaluator> evaluators) {
        if (runId == null || runId.isBlank()) {
            return WorkflowAdvanceResult.idle();
        }
        WorkflowDagExecutionPlanner planner = new WorkflowDagExecutionPlanner(jsonCodec, evaluators);
        Set<String> allWakeups = new LinkedHashSet<>();
        List<ExecutionEvent> allEvents = new ArrayList<>();
        boolean anyAdvanced = false;
        boolean primaryTerminal = false;

        String currentRunId = runId;
        for (int chain = 0; chain < MAX_FOLLOWUP_CHAIN && currentRunId != null; chain++) {
            final String targetId = currentRunId;
            AdvanceTxOutcome txOutcome = executeWithTransientRetry(() -> advanceRunSingleTx(targetId, nowMs, planner));
            if (chain == 0 || targetId.equals(runId)) {
                primaryTerminal = txOutcome.terminal();
            }
            if (txOutcome.advanced()) {
                anyAdvanced = true;
            }
            allWakeups.addAll(txOutcome.wakeupWorkerGroups());
            allEvents.addAll(txOutcome.events());
            // 若同事务内派发瞬间失败需要换新短事务按单向锁序继续收敛/级联取消，立即零延迟重入；
            // 否则若当前 Run 刚终态并归还槽位，顺带激活排队中的下一个到期 PENDING Run
            currentRunId = txOutcome.reAdvanceSameRun() ? targetId : txOutcome.nextPendingRunId();
        }
        return new WorkflowAdvanceResult(anyAdvanced, primaryTerminal, allWakeups, allEvents);
    }

    @Override
    public WorkflowAdvanceResult advanceActionableRuns(long nowMs,
                                                       int batchSize,
                                                       Collection<WorkflowConditionEvaluator> evaluators) {
        if (batchSize <= 0) {
            return WorkflowAdvanceResult.idle();
        }
        Set<String> candidateRunIds = collectActionableRunIds(nowMs, batchSize);
        if (candidateRunIds.isEmpty()) {
            return WorkflowAdvanceResult.idle();
        }
        boolean anyAdvanced = false;
        Set<String> wakeups = new LinkedHashSet<>();
        List<ExecutionEvent> events = new ArrayList<>();
        for (String runId : candidateRunIds) {
            WorkflowAdvanceResult result = advanceRun(runId, nowMs, evaluators);
            if (result.advanced()) {
                anyAdvanced = true;
            }
            wakeups.addAll(result.wakeupWorkerGroups());
            events.addAll(result.events());
        }
        return new WorkflowAdvanceResult(anyAdvanced, false, wakeups, events);
    }

    private AdvanceTxOutcome advanceRunSingleTx(String runId,
                                                long nowMs,
                                                WorkflowDagExecutionPlanner planner) {
        RunMeta meta = loadRunMeta(runId);
        if (meta == null || meta.status().isTerminal()) {
            return AdvanceTxOutcome.idle();
        }
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                // MySQL/MariaDB 状态机短事务切至 READ COMMITTED，避免旧 Read View 漏看刚终态的子执行
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 1. 严格遵守锁序：workflow -> workflow_run -> workflow_node_run -> definition -> active -> cold
                lockWorkflowRow(conn, meta.workflowId(), dialect);
                WorkflowRun run = loadLockedRun(conn, runId);
                if (run == null || run.status().isTerminal()) {
                    conn.rollback();
                    return AdvanceTxOutcome.idle();
                }

                boolean advanced = false;
                List<ExecutionEvent> events = new ArrayList<>();
                Set<String> wakeupGroups = new LinkedHashSet<>();

                // 2. 若处于 PENDING 排队/延迟态，校验到期与取消标记并原子抢占 WorkflowDefinition 槽位升格为 RUNNING
                if (run.status() == WorkflowRunStatus.PENDING) {
                    if (run.cancelRequested()) {
                        settleRunTerminal(conn, run.id(), WorkflowRunStatus.CANCELLED, nowMs,
                                "total=0, cancelled=1", "CANCELLED", "工作流在排队期间被取消");
                        events.add(workflowEvent(ExecutionEventType.WORKFLOW_CANCELLED, run, nowMs,
                                "total=0, cancelled=1", "CANCELLED", "工作流在排队期间被取消"));
                        conn.commit();
                        return new AdvanceTxOutcome(true, true, wakeupGroups, events, null);
                    }
                    if (run.scheduledAt() > nowMs) {
                        conn.rollback();
                        return AdvanceTxOutcome.idle();
                    }
                    if (!tryAcquireWorkflowSlot(conn, run.workflowId())) {
                        conn.rollback();
                        return AdvanceTxOutcome.idle();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(PROMOTE_RUN_TO_RUNNING_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setLong(2, nowMs);
                        ps.setString(3, run.id());
                        if (ps.executeUpdate() != 1) {
                            conn.rollback();
                            return AdvanceTxOutcome.idle();
                        }
                    }
                    run = withRunningState(run, nowMs);
                    advanced = true;
                    events.add(workflowEvent(ExecutionEventType.WORKFLOW_STARTED, run, nowMs, null, null, null));
                }

                // 3. 读取全量节点快照并将已终态的关联 JobExecution 状态与 output_json 同步回 WorkflowNodeRun
                List<WorkflowNodeRun> nodes = loadNodesByRunId(conn, run.id());
                boolean synced = syncTerminalTaskExecutions(conn, nodes, nowMs);
                if (synced) {
                    advanced = true;
                }

                // 4. 基于冻结 dag_snapshot_json 执行规划、级联取消或派发：
                //    若派发阶段（如 BROADCAST 无在线节点）产生瞬间失败，先提交当前短事务释放 definition 锁，
                //    再由外层立即开启新短事务按 definitionId ASC 单向锁序执行后续收敛/级联取消，根绝跨轮倒序死锁
                WorkflowDag frozenDag = planner.parseFrozenDag(run.dagSnapshotJson());
                WorkflowDagExecutionPlanner.StepPlan finalPlan;
                boolean reAdvanceSameRun = false;
                int maxCancelRounds = 2;
                int round = 0;
                do {
                    finalPlan = planner.planStep(run, frozenDag, nodes, nowMs);
                    if (finalPlan.hasChanges()) {
                        advanced = true;
                    }
                    applyNodeUpdates(conn, nodes, finalPlan.directNodeUpdates());
                    if (finalPlan.cascadeCancelActiveTasks()) {
                        String cancelReason = run.cancelRequested()
                                ? "所属工作流运行实例已取消"
                                : "所属工作流触发 FAIL_FAST 止损级联取消";
                        boolean immediatelyTerminated = cascadeCancelRunningNodes(
                                conn, nodes, nowMs, cancelReason, wakeupGroups, events);
                        if (immediatelyTerminated) {
                            syncTerminalTaskExecutions(conn, nodes, nowMs);
                            round++;
                            continue;
                        }
                        break;
                    }
                    boolean immediateTaskFailure = dispatchPlannedTasks(
                            conn, run, nodes, finalPlan.tasksToDispatch(), nowMs, wakeupGroups, events);
                    if (immediateTaskFailure) {
                        reAdvanceSameRun = true;
                    }
                    break;
                } while (round < maxCancelRounds);

                // 7. 若全部节点已收敛，原子结算 WorkflowRun 终态、清空 active_biz_key_hash、归还定义槽位并评估工作流三阶防风暴告警
                boolean terminal = false;
                String nextPendingRunId = null;
                if (!reAdvanceSameRun && finalPlan.runTerminalStatus() != null) {
                    WorkflowRunStatus terminalStatus = finalPlan.runTerminalStatus();
                    int settledRows = settleRunTerminal(
                            conn, run.id(), terminalStatus, nowMs,
                            finalPlan.resultSummary(), finalPlan.errorCode(), finalPlan.errorMessage());
                    if (settledRows == 1) {
                        decrementWorkflowRunningCount(conn, run.workflowId());
                        terminal = true;
                        advanced = true;
                        events.add(workflowEvent(
                                terminalEventType(terminalStatus), run, nowMs,
                                finalPlan.resultSummary(), finalPlan.errorCode(), finalPlan.errorMessage()));
                        JdbcWorkflowQuotaAndAlertSupport.evaluateWorkflowTerminalAlert(
                                conn,
                                new JdbcWorkflowQuotaAndAlertSupport.WorkflowAlertContext(
                                        run.workflowId(),
                                        run.id(),
                                        terminalStatus,
                                        nowMs,
                                        finalPlan.errorCode(),
                                        finalPlan.errorMessage()
                                ),
                                dialect
                        ).ifPresent(events::add);
                        nextPendingRunId = findNextDuePendingRunId(conn, run.workflowId(), nowMs);
                    }
                }

                conn.commit();
                return new AdvanceTxOutcome(advanced, terminal, wakeupGroups, events, nextPendingRunId, reAdvanceSameRun);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("推进 WorkflowRun 状态机失败: " + runId, e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private boolean syncTerminalTaskExecutions(Connection conn,
                                               List<WorkflowNodeRun> nodes,
                                               long nowMs) throws SQLException {
        boolean anySynced = false;
        for (int i = 0; i < nodes.size(); i++) {
            WorkflowNodeRun nr = nodes.get(i);
            if (nr.status() != WorkflowNodeRunStatus.RUNNING || nr.executionId() == null) {
                continue;
            }
            ExecTerminalSnapshot execSnap = loadExecutionSnapshot(conn, nr.executionId());
            if (execSnap == null || !execSnap.status().isTerminal()) {
                continue;
            }
            WorkflowNodeRunStatus mappedStatus = switch (execSnap.status()) {
                case SUCCEEDED -> WorkflowNodeRunStatus.SUCCEEDED;
                case CANCELLED -> WorkflowNodeRunStatus.CANCELLED;
                case FAILED, DISCARDED -> WorkflowNodeRunStatus.FAILED;
                default -> WorkflowNodeRunStatus.RUNNING;
            };
            long finishedAt = execSnap.finishedAt() != null ? execSnap.finishedAt() : nowMs;
            Long startedAt = nr.startedAt() != null ? nr.startedAt() : execSnap.startedAt();
            WorkflowNodeRun updated = new WorkflowNodeRun(
                    nr.id(), nr.runId(), nr.tenantId(), nr.nodeId(), nr.nodeType(),
                    mappedStatus, nr.definitionKey(), nr.executionId(), nr.reusedFromExecutionId(),
                    nr.resumeAt(), execSnap.outputJson(), execSnap.errorCode(), execSnap.errorMessage(),
                    startedAt, finishedAt, nr.version() + 1L, nr.createdAt(), nowMs
            );
            persistNodeUpdate(conn, updated);
            nodes.set(i, updated);
            anySynced = true;
        }
        return anySynced;
    }

    private void applyNodeUpdates(Connection conn,
                                  List<WorkflowNodeRun> nodes,
                                  List<WorkflowNodeRun> updates) throws SQLException {
        if (updates.isEmpty()) {
            return;
        }
        Map<String, Integer> indexByNodeId = new LinkedHashMap<>(nodes.size() * 2);
        for (int i = 0; i < nodes.size(); i++) {
            indexByNodeId.put(nodes.get(i).nodeId(), i);
        }
        for (WorkflowNodeRun updated : updates) {
            persistNodeUpdate(conn, updated);
            Integer idx = indexByNodeId.get(updated.nodeId());
            if (idx != null) {
                nodes.set(idx, updated);
            }
        }
    }

    private boolean dispatchPlannedTasks(Connection conn,
                                         WorkflowRun run,
                                         List<WorkflowNodeRun> nodes,
                                         List<WorkflowDagExecutionPlanner.TaskDispatchCommand> commands,
                                         long nowMs,
                                         Set<String> wakeupGroups,
                                         List<ExecutionEvent> events) throws SQLException {
        if (commands.isEmpty()) {
            return false;
        }
        Map<String, Integer> indexByNodeId = new LinkedHashMap<>(nodes.size() * 2);
        for (int i = 0; i < nodes.size(); i++) {
            indexByNodeId.put(nodes.get(i).nodeId(), i);
        }

        // 先加载目标 JobDefinition 元数据，按 (definitionId ASC, nodeId ASC) 严格排序后再加锁落盘，
        // 与 cascadeCancelRunningNodes 的 (definitionId ASC, executionId ASC) 保持全局单调锁序，彻底消除跨定义 AB-BA 死锁
        boolean anyImmediateFailure = false;
        List<ResolvedTaskDispatch> resolved = new ArrayList<>(commands.size());
        for (WorkflowDagExecutionPlanner.TaskDispatchCommand cmd : commands) {
            WorkflowDagNode nodeDef = cmd.node();
            Integer idx = indexByNodeId.get(nodeDef.id());
            if (idx == null) {
                continue;
            }
            TargetDefinition targetDef = loadTargetDefinition(conn, run.tenantId(), nodeDef.definitionKey());
            if (targetDef == null) {
                failNodeImmediately(
                        conn, nodes, idx,
                        JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND,
                        "派发 TASK 节点时未找到同租户 JobDefinition: " + nodeDef.definitionKey(),
                        nowMs
                );
                anyImmediateFailure = true;
                continue;
            }
            // 防护工作流二阶占位符注入：当目标任务为 HttpJob（ateng.http）且节点通过 paramsTemplate 动态渲染入参时，
            // 严禁 workflow.input 或上游节点输出向 URL / Query / Header 夹带 ${ENV_VAR} 环境变量占位符
            if (HttpJobHandler.HANDLER_NAME.equals(targetDef.handlerName())
                    && cmd.renderedParamsJson() != null
                    && hasInjectedHttpEnvPlaceholder(cmd.renderedParamsJson())) {
                failNodeImmediately(
                        conn, nodes, idx,
                        JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR,
                        "禁止通过工作流动态入参模板向 HttpJob（ateng.http）注入 ${ENV_VAR} 环境变量占位符；"
                                + "如需使用受控密钥请清空节点 paramsTemplate 以继承 JobDefinition.defaultParams",
                        nowMs
                );
                anyImmediateFailure = true;
                continue;
            }
            resolved.add(new ResolvedTaskDispatch(cmd, idx, targetDef));
        }
        resolved.sort(Comparator.comparing((ResolvedTaskDispatch r) -> r.targetDef().id())
                .thenComparing(r -> r.command().node().id()));

        String lastLockedDefId = null;
        for (ResolvedTaskDispatch item : resolved) {
            WorkflowDagExecutionPlanner.TaskDispatchCommand cmd = item.command();
            WorkflowDagNode nodeDef = cmd.node();
            int idx = item.nodeIndex();
            WorkflowNodeRun current = nodes.get(idx);
            TargetDefinition targetDef = item.targetDef();

            String paramsSnapshot = cmd.renderedParamsJson() != null
                    ? cmd.renderedParamsJson()
                    : targetDef.defaultParams();
            int effectiveMaxRetries = nodeDef.maxRetries() != null
                    ? nodeDef.maxRetries()
                    : targetDef.maxRetries();
            String executionId = idGenerator.generate();

            ExecutionKind execKind = switch (targetDef.executionMode()) {
                case BROADCAST -> ExecutionKind.BROADCAST_PARENT;
                case SHARDING -> ExecutionKind.SHARD_PARENT;
                case CLUSTER -> ExecutionKind.WORKFLOW_NODE;
            };
            JobExecution template = new JobExecution(
                    executionId,
                    targetDef.tenantId(),
                    targetDef.id(),
                    targetDef.definitionKey(),
                    targetDef.workerGroup(),
                    targetDef.handlerName(),
                    run.triggerSource(),
                    run.triggeredBy(),
                    JobExecutionStatus.PENDING,
                    nowMs,
                    null,
                    null,
                    1,
                    effectiveMaxRetries,
                    0,
                    null,
                    false,
                    null,
                    paramsSnapshot,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    run.id(),
                    nowMs,
                    nowMs,
                    execKind,
                    null,
                    null,
                    null,
                    null,
                    null,
                    nodeDef.id()
            );

            if (targetDef.executionMode() == ExecutionMode.CLUSTER) {
                JdbcExecutionWriter.insertActiveAndCold(conn, template, dialect);
                wakeupGroups.add(targetDef.workerGroup());
                WorkflowNodeRun running = markNodeRunning(current, executionId, nowMs);
                persistNodeUpdate(conn, running);
                nodes.set(idx, running);
            } else if (targetDef.executionMode() == ExecutionMode.BROADCAST) {
                if (!targetDef.id().equals(lastLockedDefId)) {
                    JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, targetDef.id(), dialect);
                    lastLockedDefId = targetDef.id();
                }
                if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, targetDef.id())) {
                    JobExecution pendingParent = JdbcBroadcastSupport.asPendingBroadcastParent(template);
                    JdbcExecutionWriter.insertActiveAndCold(conn, pendingParent, dialect);
                    WorkflowNodeRun running = markNodeRunning(current, executionId, nowMs);
                    persistNodeUpdate(conn, running);
                    nodes.set(idx, running);
                } else {
                    List<String> onlineNodes = JdbcBroadcastSupport.findOnlineEligibleNodeIds(
                            conn, targetDef.workerGroup(), targetDef.handlerName(), jsonCodec);
                    if (onlineNodes.isEmpty()) {
                        JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, targetDef.id());
                        events.addAll(JdbcBroadcastSupport.persistNoOnlineWorkersAndAlert(
                                conn, template, nowMs, dialect));
                        WorkflowNodeRun failed = new WorkflowNodeRun(
                                current.id(), current.runId(), current.tenantId(), current.nodeId(), current.nodeType(),
                                WorkflowNodeRunStatus.FAILED, current.definitionKey(), executionId,
                                current.reusedFromExecutionId(), null, null,
                                JdbcBroadcastSupport.ERROR_CODE_NO_ONLINE_WORKERS,
                                "目标工作组 [" + targetDef.workerGroup() + "] 下无在线可执行节点（handler="
                                        + targetDef.handlerName() + "）",
                                nowMs, nowMs, current.version() + 1L, current.createdAt(), nowMs
                        );
                        persistNodeUpdate(conn, failed);
                        nodes.set(idx, failed);
                        anyImmediateFailure = true;
                    } else {
                        JobExecution activeParent = JdbcBroadcastSupport.asActiveBroadcastParent(template, nowMs);
                        JdbcExecutionWriter.insertActiveAndCold(conn, activeParent, dialect);
                        JdbcBroadcastSupport.fanOutChildren(conn, activeParent, onlineNodes, idGenerator, dialect);
                        wakeupGroups.add(targetDef.workerGroup());
                        WorkflowNodeRun running = markNodeRunning(current, executionId, nowMs);
                        persistNodeUpdate(conn, running);
                        nodes.set(idx, running);
                    }
                }
            } else {
                // ExecutionMode.SHARDING
                if (!targetDef.id().equals(lastLockedDefId)) {
                    JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, targetDef.id(), dialect);
                    lastLockedDefId = targetDef.id();
                }
                if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, targetDef.id())) {
                    JobExecution pendingParent = JdbcShardingSupport.asPendingShardingParent(template);
                    JdbcExecutionWriter.insertActiveAndCold(conn, pendingParent, dialect);
                } else {
                    JobExecution activeParent = JdbcShardingSupport.asActiveShardingParent(template, nowMs);
                    JdbcExecutionWriter.insertActiveAndCold(conn, activeParent, dialect);
                    JdbcShardingSupport.insertShardMapChild(conn, activeParent, nowMs, idGenerator, dialect);
                    wakeupGroups.add(targetDef.workerGroup());
                }
                WorkflowNodeRun running = markNodeRunning(current, executionId, nowMs);
                persistNodeUpdate(conn, running);
                nodes.set(idx, running);
            }
        }
        return anyImmediateFailure;
    }

    private void failNodeImmediately(Connection conn,
                                     List<WorkflowNodeRun> nodes,
                                     int idx,
                                     String errorCode,
                                     String errorMessage,
                                     long nowMs) throws SQLException {
        WorkflowNodeRun current = nodes.get(idx);
        WorkflowNodeRun failed = new WorkflowNodeRun(
                current.id(), current.runId(), current.tenantId(), current.nodeId(), current.nodeType(),
                WorkflowNodeRunStatus.FAILED, current.definitionKey(), null, current.reusedFromExecutionId(),
                null, null, errorCode, errorMessage,
                nowMs, nowMs, current.version() + 1L, current.createdAt(), nowMs
        );
        persistNodeUpdate(conn, failed);
        nodes.set(idx, failed);
    }

    private boolean hasInjectedHttpEnvPlaceholder(String renderedParamsJson) {
        if (renderedParamsJson == null || renderedParamsJson.indexOf('$') < 0) {
            return false;
        }
        try {
            Object parsed = jsonCodec.fromJson(renderedParamsJson, Object.class);
            return HttpSecretProtector.containsEnvPlaceholderInHttpFields(parsed);
        } catch (RuntimeException ex) {
            // 极端非标准 JSON 形态且含占位符时按 fail-closed 阻断
            return HttpSecretProtector.containsEnvPlaceholder(renderedParamsJson);
        }
    }

    // ===== 2.5 人工取消、不可变断点续跑与并发计数自愈 =====

    @Override
    public WorkflowCancelOutcome cancelRun(String runId,
                                           long nowMs,
                                           Collection<WorkflowConditionEvaluator> evaluators) {
        if (runId == null || runId.isBlank()) {
            return WorkflowCancelOutcome.notFound();
        }
        CancelTxOutcome txOutcome = executeWithTransientRetry(() -> cancelRunSingleTx(runId.trim(), nowMs));
        if (txOutcome.nextPendingRunId() == null) {
            return txOutcome.outcome();
        }
        // 归还工作流槽位后立刻尝试激活排队的下一个到期 PENDING Run，合并唤醒与旁路事件
        WorkflowAdvanceResult followUp = advanceRun(txOutcome.nextPendingRunId(), nowMs, evaluators);
        Set<String> mergedWakeups = new LinkedHashSet<>(txOutcome.outcome().wakeupWorkerGroups());
        mergedWakeups.addAll(followUp.wakeupWorkerGroups());
        List<ExecutionEvent> mergedEvents = new ArrayList<>(txOutcome.outcome().events());
        mergedEvents.addAll(followUp.events());
        return WorkflowCancelOutcome.of(txOutcome.outcome().result(), mergedWakeups, mergedEvents);
    }

    @Override
    public WorkflowCancelOutcome cancelRunByBizKey(String tenantId,
                                                   String workflowKey,
                                                   String bizKey,
                                                   long nowMs,
                                                   Collection<WorkflowConditionEvaluator> evaluators) {
        if (workflowKey == null || workflowKey.isBlank() || bizKey == null || bizKey.isBlank()) {
            return WorkflowCancelOutcome.notFound();
        }
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId.trim();
        String hash = BizKeyHasher.hashOrNull(effectiveTenant, workflowKey.trim(), bizKey.trim());
        if (hash == null) {
            return WorkflowCancelOutcome.notFound();
        }
        String targetRunId = findActiveRunIdByBizHash(hash);
        if (targetRunId == null) {
            return WorkflowCancelOutcome.notFound();
        }
        return cancelRun(targetRunId, nowMs, evaluators);
    }

    @Override
    public WorkflowRun resumeRun(String sourceRunId,
                                 String newRunId,
                                 List<String> fromNodeIds,
                                 String inputJson,
                                 boolean inputOverridden,
                                 long scheduledAt,
                                 String bizKey,
                                 String triggeredBy,
                                 long nowMs) {
        Objects.requireNonNull(sourceRunId, "sourceRunId 不能为空");
        Objects.requireNonNull(newRunId, "newRunId 不能为空");
        WorkflowDagExecutionPlanner parser = new WorkflowDagExecutionPlanner(jsonCodec, List.of());

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                WorkflowRun created = doResumeRun(
                        conn, sourceRunId.trim(), newRunId, fromNodeIds, inputJson, inputOverridden,
                        scheduledAt, bizKey, triggeredBy, nowMs, parser, externalTx);
                if (!externalTx) {
                    conn.commit();
                }
                return created;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("断点续跑派生 WorkflowRun 失败: sourceRunId=" + sourceRunId, e);
            } catch (RuntimeException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw e;
            } finally {
                if (!externalTx) {
                    JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public int reconcileRunningCounts() {
        return JdbcWorkflowQuotaAndAlertSupport.reconcileWorkflowRunningCounts(connectionProvider, dialect);
    }

    private WorkflowRun doResumeRun(Connection conn,
                                    String sourceRunId,
                                    String newRunId,
                                    List<String> fromNodeIds,
                                    String inputJson,
                                    boolean inputOverridden,
                                    long scheduledAt,
                                    String bizKey,
                                    String triggeredBy,
                                    long nowMs,
                                    WorkflowDagExecutionPlanner parser,
                                    boolean externalTx) throws SQLException {
        // 1. 读取来源 Run 并严格校验终态为 FAILED 或 CANCELLED（原实例 100% 不可变，严禁写原行）
        WorkflowRun sourceRun;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_RUN_BY_ID_SQL)) {
            ps.setString(1, sourceRunId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new JobResourceNotFoundException("未找到来源 WorkflowRun: " + sourceRunId);
                }
                sourceRun = mapRun(rs);
            }
        }
        if (sourceRun.status() != WorkflowRunStatus.FAILED && sourceRun.status() != WorkflowRunStatus.CANCELLED) {
            throw new JobConflictException(
                    JobConflictException.CODE_WORKFLOW_NOT_RESUMABLE,
                    "仅允许对终态为 FAILED 或 CANCELLED 的 WorkflowRun 执行断点续跑，当前状态: " + sourceRun.status()
            );
        }
        // 2. 校验所属 WorkflowDefinition 仍存在，避免孤儿 Run 脱离配额与告警归属
        try (PreparedStatement ps = conn.prepareStatement(EXISTS_WORKFLOW_SQL)) {
            ps.setString(1, sourceRun.workflowId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new JobResourceNotFoundException(
                            "来源 WorkflowRun 所属 WorkflowDefinition 已被删除，无法续跑: workflowId="
                                    + sourceRun.workflowId());
                }
            }
        }

        // 3. 基于来源固化 dag_snapshot_json 与原节点快照构建新节点集合（复用 SUCCEEDED，重置失败/未达或指定子图）
        List<WorkflowNodeRun> sourceNodes = loadNodesByRunId(conn, sourceRun.id());
        WorkflowDag frozenDag = parser.parseFrozenDag(sourceRun.dagSnapshotJson());
        List<WorkflowNodeRun> resumedNodes = WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                newRunId, sourceRun.tenantId(), frozenDag, sourceNodes, fromNodeIds, idGenerator::generate, nowMs);

        String effectiveInputJson = inputOverridden ? inputJson : sourceRun.inputJson();
        WorkflowRun newRun = new WorkflowRun(
                newRunId,
                sourceRun.tenantId(),
                sourceRun.workflowId(),
                sourceRun.workflowKey(),
                TriggerSource.RERUN,
                triggeredBy,
                WorkflowRunStatus.PENDING,
                sourceRun.failurePolicy(),
                scheduledAt,
                null,
                null,
                false,
                bizKey,
                effectiveInputJson,
                sourceRun.dagSnapshotJson(),
                sourceRun.id(),
                null,
                null,
                null,
                0L,
                nowMs,
                nowMs
        );
        String activeBizKeyHash = BizKeyHasher.hashOrNull(newRun.tenantId(), newRun.workflowKey(), newRun.bizKey());

        // 4. 原子写入新 Run 与新节点集合；若显式 bizKey 命中活跃唯一键冲突，回滚保存点并抛 BIZ_KEY_CONFLICT
        Savepoint sp = externalTx || activeBizKeyHash != null ? setSavepointQuietly(conn) : null;
        try {
            insertRunAndNodes(conn, newRun, activeBizKeyHash, resumedNodes, dialect);
            if (sp != null) {
                JdbcSupport.releaseSavepointQuietly(conn, sp);
            }
            return newRun;
        } catch (SQLException ex) {
            if (sp != null) {
                JdbcSupport.rollbackToSavepointQuietly(conn, sp);
            }
            if (activeBizKeyHash != null && dialect.isUniqueConstraintViolation(ex)) {
                throw new JobConflictException(
                        JobConflictException.CODE_BIZ_KEY_CONFLICT,
                        "断点续跑指定的 bizKey 与当前活跃 WorkflowRun 冲突: " + bizKey,
                        ex
                );
            }
            throw ex;
        }
    }

    private CancelTxOutcome cancelRunSingleTx(String runId, long nowMs) {
        RunMeta meta = loadRunMeta(runId);
        if (meta == null || meta.status().isTerminal()) {
            return new CancelTxOutcome(WorkflowCancelOutcome.notFound(), null);
        }
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 严格遵守单向锁序：workflow -> workflow_run -> workflow_node_run -> definition -> active -> cold
                lockWorkflowRow(conn, meta.workflowId(), dialect);
                WorkflowRun run = loadLockedRun(conn, runId);
                if (run == null || run.status().isTerminal()) {
                    conn.rollback();
                    return new CancelTxOutcome(WorkflowCancelOutcome.notFound(), null);
                }

                List<ExecutionEvent> events = new ArrayList<>();
                Set<String> wakeupGroups = new LinkedHashSet<>();

                // 1. 排队/延迟态 PENDING：尚未占用 running_count 且无派发子执行，直接原子置 CANCELLED
                if (run.status() == WorkflowRunStatus.PENDING) {
                    List<WorkflowNodeRun> nodes = loadNodesByRunId(conn, run.id());
                    String summary = "total=" + nodes.size() + ", succeeded=0, skipped=0, failed=0, cancelled=0";
                    String reason = "工作流运行实例在排队期间已取消";
                    int updated;
                    try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_RUN_TERMINAL_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setString(2, summary);
                        ps.setString(3, reason);
                        ps.setLong(4, nowMs);
                        ps.setString(5, run.id());
                        updated = ps.executeUpdate();
                    }
                    if (updated != 1) {
                        conn.rollback();
                        return new CancelTxOutcome(WorkflowCancelOutcome.notFound(), null);
                    }
                    events.add(workflowEvent(
                            ExecutionEventType.WORKFLOW_CANCELLED, run, nowMs, summary, "CANCELLED", reason));
                    conn.commit();
                    return new CancelTxOutcome(
                            WorkflowCancelOutcome.of(CancelResult.CANCELLED_IMMEDIATELY, wakeupGroups, events),
                            null);
                }

                // 2. 运行态 RUNNING：先置位 cancel_requested = 1，同步已终态子执行并取消所有 WAITING_DELAY 节点
                if (!run.cancelRequested()) {
                    try (PreparedStatement ps = conn.prepareStatement(MARK_RUN_CANCEL_REQUESTED_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setString(2, run.id());
                        ps.executeUpdate();
                    }
                    run = withCancelRequested(run, nowMs);
                }

                List<WorkflowNodeRun> nodes = loadNodesByRunId(conn, run.id());
                syncTerminalTaskExecutions(conn, nodes, nowMs);

                WorkflowDagExecutionPlanner planner = new WorkflowDagExecutionPlanner(jsonCodec, List.of());
                WorkflowDag frozenDag = planner.parseFrozenDag(run.dagSnapshotJson());
                WorkflowDagExecutionPlanner.StepPlan plan = planner.planStep(run, frozenDag, nodes, nowMs);
                applyNodeUpdates(conn, nodes, plan.directNodeUpdates());

                // 3. 按 (definition_id ASC, execution_id ASC) 级联取消全部活跃子 JobExecution
                if (plan.cascadeCancelActiveTasks()) {
                    boolean immediatelyTerminated = cascadeCancelRunningNodes(
                            conn, nodes, nowMs, "所属工作流运行实例被人工取消", wakeupGroups, events);
                    if (immediatelyTerminated) {
                        syncTerminalTaskExecutions(conn, nodes, nowMs);
                        plan = planner.planStep(run, frozenDag, nodes, nowMs);
                        applyNodeUpdates(conn, nodes, plan.directNodeUpdates());
                    }
                }

                // 4. 若全部节点已在本次级联中收敛终态，同事务结算 CANCELLED、归还槽位并准备激活排队后继
                String nextPendingRunId = null;
                if (plan.runTerminalStatus() != null) {
                    int settled = settleRunTerminal(
                            conn, run.id(), WorkflowRunStatus.CANCELLED, nowMs,
                            plan.resultSummary(), "CANCELLED",
                            plan.errorMessage() != null ? plan.errorMessage() : "工作流运行实例已取消");
                    if (settled == 1) {
                        decrementWorkflowRunningCount(conn, run.workflowId());
                        events.add(workflowEvent(
                                ExecutionEventType.WORKFLOW_CANCELLED, run, nowMs,
                                plan.resultSummary(), "CANCELLED",
                                plan.errorMessage() != null ? plan.errorMessage() : "工作流运行实例已取消"));
                        nextPendingRunId = findNextDuePendingRunId(conn, run.workflowId(), nowMs);
                        conn.commit();
                        return new CancelTxOutcome(
                                WorkflowCancelOutcome.of(CancelResult.CANCELLED_IMMEDIATELY, wakeupGroups, events),
                                nextPendingRunId);
                    }
                }

                conn.commit();
                return new CancelTxOutcome(
                        WorkflowCancelOutcome.of(CancelResult.CANCEL_REQUESTED, wakeupGroups, events),
                        null);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("取消 WorkflowRun 失败: " + runId, e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    /**
     * 在已持有 {@code workflow -> workflow_run -> workflow_node_run} 锁序的事务内，
     * 按 {@code (definition_id ASC, execution_id ASC)} 固定顺序级联取消全部在途 {@code RUNNING} 节点关联的
     * {@code JobExecution}（支持 {@code WORKFLOW_NODE} / {@code BROADCAST_PARENT} / {@code SHARD_PARENT}）。
     *
     * @return 若至少 1 条关联 {@code JobExecution} 在本次级联取消中立刻进入终态返回 {@code true}
     */
    private boolean cascadeCancelRunningNodes(Connection conn,
                                              List<WorkflowNodeRun> nodes,
                                              long nowMs,
                                              String cancelReason,
                                              Set<String> wakeupGroups,
                                              List<ExecutionEvent> events) throws SQLException {
        List<ExecCancelTarget> targets = new ArrayList<>();
        for (WorkflowNodeRun nr : nodes) {
            if (nr.status() == WorkflowNodeRunStatus.RUNNING && nr.executionId() != null) {
                ExecCancelTarget target = loadExecCancelTarget(conn, nr.executionId());
                if (target != null) {
                    targets.add(target);
                }
            }
        }
        if (targets.isEmpty()) {
            return false;
        }
        // 按 (definitionId ASC, executionId ASC) 严格排序加锁，杜绝多工作流并发级联取消跨定义死锁
        targets.sort(Comparator.comparing(ExecCancelTarget::definitionId)
                .thenComparing(ExecCancelTarget::executionId));

        boolean anyImmediatelyTerminal = false;
        String lastLockedDefId = null;
        for (ExecCancelTarget target : targets) {
            if (!target.definitionId().equals(lastLockedDefId)) {
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, target.definitionId(), dialect);
                lastLockedDefId = target.definitionId();
            }
            if (target.executionKind() == ExecutionKind.BROADCAST_PARENT) {
                CancelOutcome outcome = JdbcBroadcastSupport.cancelBroadcastParentCascade(
                        conn, target.executionId(), nowMs, idGenerator, dialect, jsonCodec, null);
                events.addAll(outcome.events());
                wakeupGroups.addAll(outcome.wakeupWorkerGroups());
                if (outcome.result() == CancelResult.CANCELLED_IMMEDIATELY
                        || outcome.result() == CancelResult.NOT_FOUND) {
                    anyImmediatelyTerminal = true;
                }
            } else if (target.executionKind() == ExecutionKind.SHARD_PARENT) {
                CancelOutcome outcome = JdbcShardingSupport.cancelShardingParentCascade(
                        conn, target.executionId(), nowMs, idGenerator, dialect, jsonCodec, null);
                events.addAll(outcome.events());
                wakeupGroups.addAll(outcome.wakeupWorkerGroups());
                if (outcome.result() == CancelResult.CANCELLED_IMMEDIATELY
                        || outcome.result() == CancelResult.NOT_FOUND) {
                    anyImmediatelyTerminal = true;
                }
            } else {
                CancelResult res = cancelSingleExecutionInTx(conn, target, nowMs, cancelReason, events);
                if (res == CancelResult.CANCELLED_IMMEDIATELY || res == CancelResult.NOT_FOUND) {
                    anyImmediatelyTerminal = true;
                }
            }
        }
        return anyImmediatelyTerminal;
    }

    private CancelResult cancelSingleExecutionInTx(Connection conn,
                                                   ExecCancelTarget target,
                                                   long nowMs,
                                                   String cancelReason,
                                                   List<ExecutionEvent> events) throws SQLException {
        JobExecutionStatus activeStatus = loadActiveExecutionStatus(conn, target.executionId());
        if (activeStatus == null) {
            return CancelResult.NOT_FOUND;
        }
        if (activeStatus == JobExecutionStatus.PENDING) {
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_EXEC_ACTIVE_SQL)) {
                ps.setString(1, target.executionId());
                deleted = ps.executeUpdate();
            }
            if (deleted == 1) {
                try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_EXEC_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setString(2, cancelReason);
                    ps.setLong(3, nowMs);
                    ps.setString(4, target.executionId());
                    ps.executeUpdate();
                }
                events.add(new ExecutionEvent(
                        ExecutionEventType.EXECUTION_CANCELLED,
                        target.executionId(),
                        target.tenantId(),
                        target.definitionKey(),
                        target.workerGroup(),
                        target.handlerName(),
                        target.attempt(),
                        nowMs,
                        null,
                        "CANCELLED",
                        cancelReason
                ));
                return CancelResult.CANCELLED_IMMEDIATELY;
            }
        }
        // 已为 RUNNING 或刚刚被 Worker 认领：双表置位 cancel_requested = 1，等待下次心跳协作退出
        int marked;
        try (PreparedStatement ps = conn.prepareStatement(MARK_RUNNING_EXEC_CANCEL_ACTIVE_SQL)) {
            ps.setString(1, target.executionId());
            marked = ps.executeUpdate();
        }
        if (marked == 1) {
            try (PreparedStatement ps = conn.prepareStatement(MARK_RUNNING_EXEC_CANCEL_COLD_SQL)) {
                ps.setLong(1, nowMs);
                ps.setString(2, target.executionId());
                ps.executeUpdate();
            }
            return CancelResult.CANCEL_REQUESTED;
        }
        return CancelResult.NOT_FOUND;
    }

    private ExecCancelTarget loadExecCancelTarget(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXEC_CANCEL_META_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecCancelTarget(
                        rs.getString("id"),
                        rs.getString("tenant_id"),
                        rs.getString("definition_id"),
                        rs.getString("definition_key"),
                        rs.getString("worker_group"),
                        rs.getString("handler_name"),
                        rs.getInt("attempt"),
                        JdbcSupport.parseEnumOrDefault(
                                rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD)
                );
            }
        }
    }

    private JobExecutionStatus loadActiveExecutionStatus(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(selectActiveExecStatusSql)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? JobExecutionStatus.valueOf(rs.getString("status")) : null;
            }
        }
    }

    private String findActiveRunIdByBizHash(String hash) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_BY_BIZ_HASH_BASE_SQL)) {
                ps.setString(1, hash);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString("id") : null;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("按活跃 bizKey 查询 WorkflowRun 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    // ===== 3. 查询接口实现 =====

    @Override
    public Optional<WorkflowRun> findById(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_RUN_BY_ID_SQL)) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(mapRun(rs)) : Optional.empty();
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 WorkflowRun 失败: " + runId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<WorkflowNodeRun> findNodesByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return List.of();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            return loadNodesByRunId(conn, runId);
        } catch (SQLException e) {
            throw new AtengJobException("查询 WorkflowNodeRun 列表失败: " + runId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public PageResult<WorkflowRun> query(WorkflowRunQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (query.tenantId() != null) {
            where.append(" AND tenant_id = ?");
            params.add(query.tenantId());
        }
        if (query.workflowKey() != null) {
            where.append(" AND workflow_key = ?");
            params.add(query.workflowKey());
        }
        if (query.status() != null) {
            where.append(" AND status = ?");
            params.add(query.status().name());
        }
        if (query.bizKey() != null) {
            where.append(" AND biz_key = ?");
            params.add(query.bizKey());
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_workflow_run" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + RUN_COLUMNS + " FROM ateng_job_workflow_run" + where
                        + " ORDER BY created_at DESC, id DESC");

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            long total;
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                JdbcSupport.bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    total = rs.next() ? rs.getLong(1) : 0L;
                }
            }
            if (total == 0L || query.offset() >= total) {
                return new PageResult<>(query.page(), query.size(), total, List.of());
            }
            List<WorkflowRun> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapRun(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 WorkflowRun 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    // ===== 4. 供同包 JdbcWorkflowDefinitionStore 复用的写入与映射原语 =====

    static void insertRunAndNodes(Connection conn,
                                  WorkflowRun run,
                                  String activeBizKeyHash,
                                  List<WorkflowNodeRun> initialNodes,
                                  SqlDialect dialect) throws SQLException {
        insertRunOnly(conn, run, activeBizKeyHash, dialect);
        if (initialNodes != null && !initialNodes.isEmpty()) {
            int clobType = dialect.clobSqlType();
            try (PreparedStatement ps = conn.prepareStatement(INSERT_NODE_SQL)) {
                for (WorkflowNodeRun node : initialNodes) {
                    bindNodeRun(ps, node, clobType);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    static void insertRunOnly(Connection conn,
                              WorkflowRun run,
                              String activeBizKeyHash,
                              SqlDialect dialect) throws SQLException {
        int clobType = dialect.clobSqlType();
        try (PreparedStatement ps = conn.prepareStatement(INSERT_RUN_SQL)) {
            int i = 1;
            ps.setString(i++, run.id());
            ps.setString(i++, run.tenantId());
            ps.setString(i++, run.workflowId());
            ps.setString(i++, run.workflowKey());
            ps.setString(i++, run.triggerSource().name());
            JdbcSupport.setNullableString(ps, i++, run.triggeredBy());
            ps.setString(i++, run.status().name());
            ps.setString(i++, run.failurePolicy().name());
            ps.setLong(i++, run.scheduledAt());
            JdbcSupport.setNullableLong(ps, i++, run.startedAt());
            JdbcSupport.setNullableLong(ps, i++, run.finishedAt());
            ps.setInt(i++, run.cancelRequested() ? 1 : 0);
            JdbcSupport.setNullableString(ps, i++, run.bizKey());
            JdbcSupport.setNullableString(ps, i++, activeBizKeyHash);
            JdbcSupport.setNullableClob(ps, i++, run.inputJson(), clobType);
            JdbcSupport.setNullableClob(ps, i++, run.dagSnapshotJson(), clobType);
            JdbcSupport.setNullableString(ps, i++, run.resumedFromRunId());
            JdbcSupport.setNullableString(ps, i++, run.resultSummary());
            JdbcSupport.setNullableString(ps, i++, run.errorCode());
            JdbcSupport.setNullableString(ps, i++, run.errorMessage());
            ps.setLong(i++, run.version());
            ps.setLong(i++, run.createdAt());
            ps.setLong(i, run.updatedAt());
            ps.executeUpdate();
        }
    }

    static List<WorkflowNodeRun> buildInitialNodeRuns(WorkflowRun run,
                                                      WorkflowDag dag,
                                                      UuidV7Generator idGenerator,
                                                      long nowMs) {
        List<WorkflowNodeRun> nodes = new ArrayList<>(dag.nodes().size());
        for (WorkflowDagNode node : dag.nodes()) {
            nodes.add(new WorkflowNodeRun(
                    idGenerator.generate(),
                    run.id(),
                    run.tenantId(),
                    node.id(),
                    node.type(),
                    WorkflowNodeRunStatus.PENDING,
                    node.definitionKey(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    0L,
                    nowMs,
                    nowMs
            ));
        }
        return nodes;
    }

    // ===== 5. 内部辅助方法 =====

    private Set<String> collectActionableRunIds(long nowMs, int batchSize) {
        Set<String> runIds = new LinkedHashSet<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            // 1. 已终态关联 JobExecution 待回传推进的工作流 Run
            collectIds(conn, selectTerminalTaskRunIdsSql, null, batchSize, runIds);
            // 2. 已置位 cancel_requested=1 且尚有待级联取消节点或已可收敛的 RUNNING Run（含 CANCEL_PREVIOUS 触发）
            if (runIds.size() < batchSize) {
                collectIds(conn, selectCancellingRunIdsSql, null, batchSize - runIds.size(), runIds);
            }
            // 3. 已到期（resume_at <= nowMs）的 WAITING_DELAY 节点所属 Run
            if (runIds.size() < batchSize) {
                collectIds(conn, selectDueDelayRunIdsSql, nowMs, batchSize - runIds.size(), runIds);
            }
            // 4. 已到期（scheduled_at <= nowMs）的 PENDING 排队/延迟 Run
            if (runIds.size() < batchSize) {
                collectIds(conn, selectDuePendingRunsSql, nowMs, batchSize - runIds.size(), runIds);
            }
            return runIds;
        } catch (SQLException e) {
            throw new AtengJobException("扫描可推进 WorkflowRun 列表失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static void collectIds(Connection conn,
                                   String sql,
                                   Long timestampParam,
                                   int limit,
                                   Set<String> target) throws SQLException {
        if (limit <= 0) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            if (timestampParam != null) {
                ps.setLong(idx++, timestampParam);
            }
            ps.setInt(idx, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    if (id != null && !id.isBlank()) {
                        target.add(id);
                    }
                }
            }
        }
    }

    private RunMeta loadRunMeta(String runId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_RUN_META_BY_ID_SQL)) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return new RunMeta(
                            rs.getString("workflow_id"),
                            WorkflowRunStatus.valueOf(rs.getString("status"))
                    );
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 WorkflowRun 元信息失败: " + runId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private WorkflowRun loadLockedRun(Connection conn, String runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(lockRunByIdSql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRun(rs) : null;
            }
        }
    }

    private ActiveRunRef findActiveRunByBizHash(Connection conn, String hash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(selectActiveByBizHashSql)) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ActiveRunRef(
                        rs.getString("id"),
                        WorkflowRunStatus.valueOf(rs.getString("status"))
                );
            }
        }
    }

    private static void lockWorkflowRow(Connection conn, String workflowId, SqlDialect dialect) throws SQLException {
        if (workflowId == null || workflowId.isBlank()) {
            return;
        }
        if (dialect.supportsSelectForUpdate()) {
            try (PreparedStatement ps = conn.prepareStatement(LOCK_WORKFLOW_FOR_UPDATE_SQL)) {
                ps.setString(1, workflowId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
            }
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(LOCK_WORKFLOW_UPDATE_SQL)) {
            ps.setString(1, workflowId);
            ps.executeUpdate();
        }
    }

    private static boolean tryAcquireWorkflowSlot(Connection conn, String workflowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(ATOMIC_ACQUIRE_WORKFLOW_SLOT_SQL)) {
            ps.setString(1, workflowId);
            if (ps.executeUpdate() == 1) {
                return true;
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(EXISTS_WORKFLOW_SQL)) {
            ps.setString(1, workflowId);
            try (ResultSet rs = ps.executeQuery()) {
                return !rs.next();
            }
        }
    }

    private static void decrementWorkflowRunningCount(Connection conn, String workflowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(DEC_WORKFLOW_RUNNING_COUNT_SQL)) {
            ps.setString(1, workflowId);
            ps.executeUpdate();
        }
    }

    private static int settleRunTerminal(Connection conn,
                                         String runId,
                                         WorkflowRunStatus status,
                                         long finishedAt,
                                         String resultSummary,
                                         String errorCode,
                                         String errorMessage) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SETTLE_RUN_TERMINAL_SQL)) {
            ps.setString(1, status.name());
            ps.setLong(2, finishedAt);
            JdbcSupport.setNullableString(ps, 3, resultSummary);
            JdbcSupport.setNullableString(ps, 4, errorCode);
            JdbcSupport.setNullableString(ps, 5, errorMessage);
            ps.setLong(6, finishedAt);
            ps.setString(7, runId);
            return ps.executeUpdate();
        }
    }

    private String findNextDuePendingRunId(Connection conn, String workflowId, long nowMs) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(selectNextPendingRunForWfSql)) {
            ps.setString(1, workflowId);
            ps.setLong(2, nowMs);
            ps.setInt(3, 1);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static List<WorkflowNodeRun> loadNodesByRunId(Connection conn, String runId) throws SQLException {
        List<WorkflowNodeRun> nodes = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_NODES_BY_RUN_ID_SQL)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    nodes.add(mapNodeRun(rs));
                }
            }
        }
        return nodes;
    }

    private void persistNodeUpdate(Connection conn, WorkflowNodeRun node) throws SQLException {
        int clobType = dialect.clobSqlType();
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_NODE_RUN_SQL)) {
            ps.setString(1, node.status().name());
            JdbcSupport.setNullableString(ps, 2, node.executionId());
            JdbcSupport.setNullableLong(ps, 3, node.resumeAt());
            JdbcSupport.setNullableClob(ps, 4, node.outputJson(), clobType);
            JdbcSupport.setNullableString(ps, 5, node.errorCode());
            JdbcSupport.setNullableString(ps, 6, node.errorMessage());
            JdbcSupport.setNullableLong(ps, 7, node.startedAt());
            JdbcSupport.setNullableLong(ps, 8, node.finishedAt());
            ps.setLong(9, node.updatedAt());
            ps.setString(10, node.id());
            ps.executeUpdate();
        }
    }

    private static ExecTerminalSnapshot loadExecutionSnapshot(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXEC_TERMINAL_SNAPSHOT_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecTerminalSnapshot(
                        JobExecutionStatus.valueOf(rs.getString("status")),
                        rs.getString("output_json"),
                        rs.getString("error_code"),
                        rs.getString("error_message"),
                        JdbcSupport.getNullableLong(rs, "started_at"),
                        JdbcSupport.getNullableLong(rs, "finished_at")
                );
            }
        }
    }

    private static TargetDefinition loadTargetDefinition(Connection conn,
                                                         String tenantId,
                                                         String definitionKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_TARGET_DEF_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, definitionKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new TargetDefinition(
                        rs.getString("id"),
                        rs.getString("tenant_id"),
                        rs.getString("definition_key"),
                        rs.getString("worker_group"),
                        rs.getString("handler_name"),
                        rs.getString("default_params"),
                        rs.getInt("max_retries"),
                        JdbcSupport.parseEnumOrDefault(
                                rs.getString("execution_mode"), ExecutionMode.class, ExecutionMode.CLUSTER)
                );
            }
        }
    }

    private static WorkflowNodeRun markNodeRunning(WorkflowNodeRun prev, String executionId, long nowMs) {
        return new WorkflowNodeRun(
                prev.id(), prev.runId(), prev.tenantId(), prev.nodeId(), prev.nodeType(),
                WorkflowNodeRunStatus.RUNNING, prev.definitionKey(), executionId, prev.reusedFromExecutionId(),
                null, null, null, null, nowMs, null, prev.version() + 1L, prev.createdAt(), nowMs
        );
    }

    private static WorkflowRun withRunningState(WorkflowRun prev, long startedAtMs) {
        return new WorkflowRun(
                prev.id(), prev.tenantId(), prev.workflowId(), prev.workflowKey(),
                prev.triggerSource(), prev.triggeredBy(), WorkflowRunStatus.RUNNING, prev.failurePolicy(),
                prev.scheduledAt(), startedAtMs, null, prev.cancelRequested(),
                prev.bizKey(), prev.inputJson(), prev.dagSnapshotJson(), prev.resumedFromRunId(),
                null, null, null, prev.version() + 1L, prev.createdAt(), startedAtMs
        );
    }

    private static WorkflowRun withCancelRequested(WorkflowRun prev, long nowMs) {
        return new WorkflowRun(
                prev.id(), prev.tenantId(), prev.workflowId(), prev.workflowKey(),
                prev.triggerSource(), prev.triggeredBy(), prev.status(), prev.failurePolicy(),
                prev.scheduledAt(), prev.startedAt(), prev.finishedAt(), true,
                prev.bizKey(), prev.inputJson(), prev.dagSnapshotJson(), prev.resumedFromRunId(),
                prev.resultSummary(), prev.errorCode(), prev.errorMessage(),
                prev.version() + 1L, prev.createdAt(), nowMs
        );
    }

    private static ExecutionEventType terminalEventType(WorkflowRunStatus status) {
        return switch (status) {
            case SUCCEEDED -> ExecutionEventType.WORKFLOW_SUCCEEDED;
            case CANCELLED -> ExecutionEventType.WORKFLOW_CANCELLED;
            default -> ExecutionEventType.WORKFLOW_FAILED;
        };
    }

    private static ExecutionEvent workflowEvent(ExecutionEventType type,
                                                WorkflowRun run,
                                                long occurredAt,
                                                String summary,
                                                String errorCode,
                                                String errorMessage) {
        return new ExecutionEvent(
                type,
                run.id(),
                run.tenantId(),
                run.workflowKey(),
                "workflow",
                run.workflowKey(),
                1,
                occurredAt,
                summary,
                errorCode,
                errorMessage
        );
    }

    private static void bindNodeRun(PreparedStatement ps, WorkflowNodeRun node, int clobType) throws SQLException {
        int i = 1;
        ps.setString(i++, node.id());
        ps.setString(i++, node.runId());
        ps.setString(i++, node.tenantId());
        ps.setString(i++, node.nodeId());
        ps.setString(i++, node.nodeType().name());
        ps.setString(i++, node.status().name());
        JdbcSupport.setNullableString(ps, i++, node.definitionKey());
        JdbcSupport.setNullableString(ps, i++, node.executionId());
        JdbcSupport.setNullableString(ps, i++, node.reusedFromExecutionId());
        JdbcSupport.setNullableLong(ps, i++, node.resumeAt());
        JdbcSupport.setNullableClob(ps, i++, node.outputJson(), clobType);
        JdbcSupport.setNullableString(ps, i++, node.errorCode());
        JdbcSupport.setNullableString(ps, i++, node.errorMessage());
        JdbcSupport.setNullableLong(ps, i++, node.startedAt());
        JdbcSupport.setNullableLong(ps, i++, node.finishedAt());
        ps.setLong(i++, node.version());
        ps.setLong(i++, node.createdAt());
        ps.setLong(i, node.updatedAt());
    }

    static WorkflowRun mapRun(ResultSet rs) throws SQLException {
        return new WorkflowRun(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("workflow_id"),
                rs.getString("workflow_key"),
                TriggerSource.valueOf(rs.getString("trigger_source")),
                rs.getString("triggered_by"),
                WorkflowRunStatus.valueOf(rs.getString("status")),
                WorkflowFailurePolicy.valueOf(rs.getString("failure_policy")),
                rs.getLong("scheduled_at"),
                JdbcSupport.getNullableLong(rs, "started_at"),
                JdbcSupport.getNullableLong(rs, "finished_at"),
                rs.getInt("cancel_requested") == 1,
                rs.getString("biz_key"),
                rs.getString("input_json"),
                rs.getString("dag_snapshot_json"),
                rs.getString("resumed_from_run_id"),
                rs.getString("result_summary"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getLong("version"),
                rs.getLong("created_at"),
                rs.getLong("updated_at")
        );
    }

    static WorkflowNodeRun mapNodeRun(ResultSet rs) throws SQLException {
        return new WorkflowNodeRun(
                rs.getString("id"),
                rs.getString("run_id"),
                rs.getString("tenant_id"),
                rs.getString("node_id"),
                WorkflowNodeType.valueOf(rs.getString("node_type")),
                WorkflowNodeRunStatus.valueOf(rs.getString("status")),
                rs.getString("definition_key"),
                rs.getString("execution_id"),
                rs.getString("reused_from_execution_id"),
                JdbcSupport.getNullableLong(rs, "resume_at"),
                rs.getString("output_json"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                JdbcSupport.getNullableLong(rs, "started_at"),
                JdbcSupport.getNullableLong(rs, "finished_at"),
                rs.getLong("version"),
                rs.getLong("created_at"),
                rs.getLong("updated_at")
        );
    }

    private <T> T executeWithTransientRetry(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (AtengJobException ex) {
                if (attempt >= MAX_TRANSIENT_RETRIES
                        || !(ex.getCause() instanceof SQLException sqlEx)
                        || !dialect.isTransientConcurrencyFailure(sqlEx)) {
                    throw ex;
                }
                long jitterNanos = ThreadLocalRandom.current().nextLong(3_000_000L);
                LockSupport.parkNanos(attempt * 8_000_000L + jitterNanos);
            }
        }
    }

    private static Savepoint setSavepointQuietly(Connection conn) {
        try {
            return conn.setSavepoint();
        } catch (SQLException ignored) {
            return null;
        }
    }

    private static void restoreIsolationQuietly(Connection conn, int prevIsolation) {
        if (conn == null) {
            return;
        }
        try {
            conn.setTransactionIsolation(prevIsolation);
        } catch (SQLException ignored) {
            // 忽略连接断开导致的还原异常
        }
    }

    private record RunMeta(String workflowId, WorkflowRunStatus status) {
    }

    private record ActiveRunRef(String id, WorkflowRunStatus status) {
    }

    private record ExecTerminalSnapshot(
            JobExecutionStatus status,
            String outputJson,
            String errorCode,
            String errorMessage,
            Long startedAt,
            Long finishedAt
    ) {
    }

    private record TargetDefinition(
            String id,
            String tenantId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            String defaultParams,
            int maxRetries,
            ExecutionMode executionMode
    ) {
    }

    private record AdvanceTxOutcome(
            boolean advanced,
            boolean terminal,
            Set<String> wakeupWorkerGroups,
            List<ExecutionEvent> events,
            String nextPendingRunId,
            boolean reAdvanceSameRun
    ) {
        AdvanceTxOutcome(boolean advanced,
                         boolean terminal,
                         Set<String> wakeupWorkerGroups,
                         List<ExecutionEvent> events,
                         String nextPendingRunId) {
            this(advanced, terminal, wakeupWorkerGroups, events, nextPendingRunId, false);
        }

        static AdvanceTxOutcome idle() {
            return new AdvanceTxOutcome(false, false, Set.of(), List.of(), null, false);
        }
    }

    private record ResolvedTaskDispatch(
            WorkflowDagExecutionPlanner.TaskDispatchCommand command,
            int nodeIndex,
            TargetDefinition targetDef
    ) {
    }

    private record CancelTxOutcome(
            WorkflowCancelOutcome outcome,
            String nextPendingRunId
    ) {
    }

    private record ExecCancelTarget(
            String executionId,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            int attempt,
            ExecutionKind executionKind
    ) {
    }
}
