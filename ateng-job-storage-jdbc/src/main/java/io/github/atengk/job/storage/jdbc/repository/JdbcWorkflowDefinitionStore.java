package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionDraft;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.model.WorkflowScheduleAdvanceResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.workflow.WorkflowDagValidator;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于标准 JDBC 的 {@link WorkflowDefinitionStore} 实现，兼容全部 9 套内置与 ANSI 方言。
 *
 * <p><strong>跨聚合并发与锁序契约</strong>：保存或更新 {@code WorkflowDefinition} 时，在同一数据库事务内
 * 按 {@code definition_key ASC} 顺序锁定所有被引用的同租户 {@code ateng_job_definition} 行并复核存在性，
 * 严格遵守 {@code ateng_job_definition -> ateng_job_workflow -> ateng_job_workflow_revision} 单向锁序，
 * 与 {@link JdbcJobDefinitionStore#deleteByKeyGuarded} 彻底消除并发引用删除 TOCTOU 竞态与跨表死锁。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class JdbcWorkflowDefinitionStore implements WorkflowDefinitionStore {

    private static final String SELECT_COLUMNS = """
            id, tenant_id, workflow_key, display_name, description, dag_json,
            trigger_type, trigger_config, default_input,
            overlapping_policy, misfire_policy, misfire_threshold_ms, failure_policy,
            max_concurrency, max_queue_size, running_count,
            enabled, next_fire_at, last_fire_at,
            consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
            calendar_key, source, updated_by, version, created_at, updated_at
            """;

    private static final String INSERT_SQL = """
            INSERT INTO ateng_job_workflow (
                id, tenant_id, workflow_key, display_name, description, dag_json,
                trigger_type, trigger_config, default_input,
                overlapping_policy, misfire_policy, misfire_threshold_ms, failure_policy,
                max_concurrency, max_queue_size, running_count,
                enabled, next_fire_at, last_fire_at,
                consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                calendar_key, source, updated_by, version, created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?
            )
            """;

    private static final String SELECT_BY_KEY_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_workflow WHERE tenant_id = ? AND workflow_key = ?";

    private static final String SELECT_BY_ID_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_workflow WHERE id = ?";

    private static final String SELECT_ALL_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_workflow ORDER BY tenant_id ASC, workflow_key ASC";

    private static final String SELECT_ALL_BY_TENANT_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_workflow WHERE tenant_id = ? ORDER BY workflow_key ASC";

    private static final String UPDATE_CAS_SQL = """
            UPDATE ateng_job_workflow
            SET display_name = ?, description = ?, dag_json = ?,
                trigger_type = ?, trigger_config = ?, default_input = ?,
                overlapping_policy = ?, misfire_policy = ?, misfire_threshold_ms = ?, failure_policy = ?,
                max_concurrency = ?, max_queue_size = ?,
                enabled = ?, next_fire_at = ?,
                alert_failure_threshold = ?, alert_cooldown_ms = ?, calendar_key = ?,
                updated_by = ?, version = version + 1, updated_at = ?
            WHERE tenant_id = ? AND workflow_key = ? AND version = ?
            """;

    private static final String UPDATE_ENABLED_CAS_SQL = """
            UPDATE ateng_job_workflow
            SET enabled = ?, next_fire_at = ?, updated_by = ?, version = version + 1, updated_at = ?
            WHERE tenant_id = ? AND workflow_key = ? AND version = ?
            """;

    private static final String UPDATE_NEXT_FIRE_AT_CAS_SQL = """
            UPDATE ateng_job_workflow
            SET next_fire_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND version = ? AND enabled = 1
            """;

    private static final String SELECT_ID_BY_KEY_SQL = """
            SELECT id FROM ateng_job_workflow WHERE tenant_id = ? AND workflow_key = ?
            """;

    private static final String LOCK_REFERENCED_DEF_BASE_SQL = """
            SELECT id FROM ateng_job_definition WHERE tenant_id = ? AND definition_key = ?
            """;

    private static final String DELETE_BY_KEY_IF_NO_ACTIVE_RUNS_SQL = """
            DELETE FROM ateng_job_workflow
            WHERE tenant_id = ? AND workflow_key = ?
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_workflow_run r
                  WHERE r.workflow_id = ateng_job_workflow.id
                    AND r.status IN ('PENDING', 'RUNNING')
              )
            """;

    private static final String COUNT_ACTIVE_RUNS_SQL = """
            SELECT COUNT(*) FROM ateng_job_workflow_run
            WHERE workflow_id = ? AND status IN ('PENDING', 'RUNNING')
            """;

    private static final String SELECT_ENABLED_BY_TENANT_CALENDAR_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_workflow WHERE enabled = 1 AND tenant_id = ? AND calendar_key = ? "
            + "ORDER BY workflow_key ASC";

    private static final String SELECT_ENABLED_BY_GLOBAL_CALENDAR_SQL = "SELECT "
            + "w.id, w.tenant_id, w.workflow_key, w.display_name, w.description, w.dag_json, "
            + "w.trigger_type, w.trigger_config, w.default_input, "
            + "w.overlapping_policy, w.misfire_policy, w.misfire_threshold_ms, w.failure_policy, "
            + "w.max_concurrency, w.max_queue_size, w.running_count, "
            + "w.enabled, w.next_fire_at, w.last_fire_at, "
            + "w.consecutive_failures, w.alert_failure_threshold, w.alert_cooldown_ms, w.last_alert_at, w.suppressed_alert_count, "
            + "w.calendar_key, w.source, w.updated_by, w.version, w.created_at, w.updated_at "
            + "FROM ateng_job_workflow w "
            + "WHERE w.enabled = 1 AND w.calendar_key = ? "
            + "AND (w.tenant_id = 'global' OR NOT EXISTS ("
            + "SELECT 1 FROM ateng_job_calendar tc WHERE tc.tenant_id = w.tenant_id AND tc.calendar_key = w.calendar_key"
            + ")) ORDER BY w.tenant_id ASC, w.workflow_key ASC";

    private static final String SELECT_DUE_BASE_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_workflow WHERE enabled = 1 AND next_fire_at IS NOT NULL AND next_fire_at <= ? "
            + "ORDER BY next_fire_at ASC, id ASC";

    private static final String ADVANCE_SCHEDULE_CAS_SQL = """
            UPDATE ateng_job_workflow
            SET next_fire_at = ?, last_fire_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND version = ? AND enabled = 1
            """;

    private static final String SELECT_SCHEDULE_POLICY_SQL = """
            SELECT overlapping_policy, max_queue_size, failure_policy, dag_json, default_input
            FROM ateng_job_workflow
            WHERE id = ?
            """;

    private static final String COUNT_PENDING_RUNS_SQL = """
            SELECT COUNT(*) FROM ateng_job_workflow_run
            WHERE workflow_id = ? AND status = 'PENDING'
            """;

    private static final String SELECT_PENDING_RUN_IDS_SQL = """
            SELECT id FROM ateng_job_workflow_run
            WHERE workflow_id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_PENDING_RUNS_SQL = """
            UPDATE ateng_job_workflow_run
            SET status = 'CANCELLED', cancel_requested = 1, active_biz_key_hash = NULL,
                finished_at = ?, error_code = 'CANCEL_PREVIOUS',
                error_message = '被新一轮周期触发按 CANCEL_PREVIOUS 策略取消',
                version = version + 1, updated_at = ?
            WHERE workflow_id = ? AND status = 'PENDING'
            """;

    private static final String REQUEST_CANCEL_RUNNING_RUNS_SQL = """
            UPDATE ateng_job_workflow_run
            SET cancel_requested = 1, version = version + 1, updated_at = ?
            WHERE workflow_id = ? AND status = 'RUNNING' AND cancel_requested = 0
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final JobJsonCodec jsonCodec;
    private final UuidV7Generator idGenerator;
    private final String lockReferencedDefSql;
    private final String selectDueSql;

    public JdbcWorkflowDefinitionStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider), new DefaultJobJsonCodec());
    }

    public JdbcWorkflowDefinitionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect, new DefaultJobJsonCodec());
    }

    public JdbcWorkflowDefinitionStore(ConnectionProvider connectionProvider,
                                       SqlDialect dialect,
                                       JobJsonCodec jsonCodec) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.jsonCodec = jsonCodec != null ? jsonCodec : new DefaultJobJsonCodec();
        this.idGenerator = new UuidV7Generator();
        this.lockReferencedDefSql = dialect.supportsSelectForUpdate()
                ? LOCK_REFERENCED_DEF_BASE_SQL + " FOR UPDATE"
                : LOCK_REFERENCED_DEF_BASE_SQL;
        this.selectDueSql = dialect.applyLimit(SELECT_DUE_BASE_SQL);
    }

    @Override
    public boolean supportsAtomicRevision() {
        return true;
    }

    @Override
    public boolean insertIfAbsent(WorkflowDefinition workflow) {
        return insertIfAbsentWithRevision(workflow, null);
    }

    @Override
    public boolean insertIfAbsentWithRevision(WorkflowDefinition workflow, WorkflowRevisionDraft revision) {
        Objects.requireNonNull(workflow, "workflow 不能为空");
        return executeWriteTransaction("写入 WorkflowDefinition 失败: " + workflow.workflowKey(), (conn, externalTx) -> {
            Savepoint compositeSp = externalTx ? setSavepointQuietly(conn) : null;
            try {
                // 严格按 definition_key ASC 锁定被引用的同租户 JobDefinition 行，防并发删除竞态与跨表死锁
                lockAndVerifyReferencedDefinitions(conn, workflow.tenantId(), workflow.dagJson());
                try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                    bindWorkflow(ps, workflow, dialect.clobSqlType());
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (dialect.isUniqueConstraintViolation(e)) {
                        if (compositeSp != null) {
                            JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                        } else if (!externalTx) {
                            JdbcSupport.rollbackQuietly(conn);
                        }
                        return false;
                    }
                    throw e;
                }
                if (revision != null) {
                    JdbcWorkflowRevisionSupport.insertNextRevision(
                            conn, workflow.tenantId(), workflow.id(), workflow.workflowKey(), revision, dialect);
                }
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                return true;
            } catch (SQLException | RuntimeException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                }
                throw e;
            }
        });
    }

    @Override
    public Optional<WorkflowDefinition> findByKey(String tenantId, String workflowKey) {
        if (workflowKey == null || workflowKey.isBlank()) {
            return Optional.empty();
        }
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_KEY_SQL)) {
                ps.setString(1, effectiveTenant);
                ps.setString(2, workflowKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(mapWorkflow(rs)) : Optional.empty();
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 WorkflowDefinition 失败: " + workflowKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<WorkflowDefinition> findById(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_ID_SQL)) {
                ps.setString(1, workflowId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(mapWorkflow(rs)) : Optional.empty();
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("按 ID 查询 WorkflowDefinition 失败: " + workflowId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<WorkflowDefinition> findAll() {
        List<WorkflowDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapWorkflow(rs));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询全部 WorkflowDefinition 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<WorkflowDefinition> findAllByTenant(String tenantId) {
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        List<WorkflowDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_BY_TENANT_SQL)) {
                ps.setString(1, effectiveTenant);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapWorkflow(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按租户查询 WorkflowDefinition 失败: " + effectiveTenant, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public PageResult<WorkflowDefinition> query(WorkflowDefinitionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (query.tenantId() != null && !query.tenantId().isBlank()) {
            where.append(" AND tenant_id = ?");
            params.add(query.tenantId());
        }
        if (query.keyword() != null && !query.keyword().isBlank()) {
            String escaped = "%" + escapeLike(query.keyword().trim().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (LOWER(workflow_key) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(display_name) LIKE ? ESCAPE '!')");
            params.add(escaped);
            params.add(escaped);
        }
        if (query.triggerType() != null) {
            where.append(" AND trigger_type = ?");
            params.add(query.triggerType().name());
        }
        if (query.enabled() != null) {
            where.append(" AND enabled = ?");
            params.add(query.enabled() ? 1 : 0);
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_workflow" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + SELECT_COLUMNS + " FROM ateng_job_workflow" + where
                        + " ORDER BY tenant_id ASC, workflow_key ASC");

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
            List<WorkflowDefinition> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapWorkflow(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 WorkflowDefinition 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean update(WorkflowDefinition updated, long expectedVersion) {
        return updateWithRevision(updated, expectedVersion, null);
    }

    @Override
    public boolean updateWithRevision(WorkflowDefinition updated,
                                      long expectedVersion,
                                      WorkflowRevisionDraft revision) {
        Objects.requireNonNull(updated, "updated 不能为空");
        return executeWriteTransaction("更新 WorkflowDefinition 失败: " + updated.workflowKey(), (conn, externalTx) -> {
            Savepoint compositeSp = externalTx ? setSavepointQuietly(conn) : null;
            try {
                lockAndVerifyReferencedDefinitions(conn, updated.tenantId(), updated.dagJson());
                int rows = executeCasUpdate(conn, updated, expectedVersion);
                if (rows != 1) {
                    if (compositeSp != null) {
                        JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                    }
                    return false;
                }
                if (revision != null) {
                    String workflowId = resolveWorkflowId(conn, updated.id(), updated.tenantId(), updated.workflowKey());
                    JdbcWorkflowRevisionSupport.insertNextRevision(
                            conn, updated.tenantId(), workflowId, updated.workflowKey(), revision, dialect);
                }
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                return true;
            } catch (SQLException | RuntimeException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                }
                throw e;
            }
        });
    }

    @Override
    public Optional<WorkflowRevision> updateAndAppendRevision(WorkflowDefinition updated,
                                                              long expectedVersion,
                                                              WorkflowRevisionDraft revision) {
        Objects.requireNonNull(updated, "updated 不能为空");
        Objects.requireNonNull(revision, "revision 不能为空");
        return executeWriteTransaction("回滚更新 WorkflowDefinition 失败: " + updated.workflowKey(), (conn, externalTx) -> {
            Savepoint compositeSp = externalTx ? setSavepointQuietly(conn) : null;
            try {
                lockAndVerifyReferencedDefinitions(conn, updated.tenantId(), updated.dagJson());
                int rows = executeCasUpdate(conn, updated, expectedVersion);
                if (rows != 1) {
                    if (compositeSp != null) {
                        JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                    }
                    return Optional.empty();
                }
                String workflowId = resolveWorkflowId(conn, updated.id(), updated.tenantId(), updated.workflowKey());
                WorkflowRevision inserted = JdbcWorkflowRevisionSupport.insertNextRevision(
                        conn, updated.tenantId(), workflowId, updated.workflowKey(), revision, dialect);
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                return Optional.of(inserted);
            } catch (SQLException | RuntimeException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                }
                throw e;
            }
        });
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
        return executeWriteTransaction("切换 WorkflowDefinition 启停状态失败: " + workflowKey, (conn, externalTx) -> {
            Savepoint compositeSp = externalTx ? setSavepointQuietly(conn) : null;
            try {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement(UPDATE_ENABLED_CAS_SQL)) {
                    ps.setInt(1, enabled ? 1 : 0);
                    JdbcSupport.setNullableLong(ps, 2, nextFireAt);
                    JdbcSupport.setNullableString(ps, 3, updatedBy);
                    ps.setLong(4, updatedAt);
                    ps.setString(5, tenantId);
                    ps.setString(6, workflowKey);
                    ps.setLong(7, expectedVersion);
                    rows = ps.executeUpdate();
                }
                if (rows != 1) {
                    if (compositeSp != null) {
                        JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                    }
                    return false;
                }
                if (revision != null) {
                    String workflowId = resolveWorkflowId(conn, null, tenantId, workflowKey);
                    JdbcWorkflowRevisionSupport.insertNextRevision(
                            conn, tenantId, workflowId, workflowKey, revision, dialect);
                }
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                return true;
            } catch (SQLException | RuntimeException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                }
                throw e;
            }
        });
    }

    @Override
    public boolean deleteByKeyIfNoActiveRuns(String tenantId, String workflowKey) {
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        return executeWriteTransaction("删除 WorkflowDefinition 失败: " + workflowKey, (conn, externalTx) -> {
            try (PreparedStatement ps = conn.prepareStatement(DELETE_BY_KEY_IF_NO_ACTIVE_RUNS_SQL)) {
                ps.setString(1, effectiveTenant);
                ps.setString(2, workflowKey);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public long countActiveRuns(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return 0L;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(COUNT_ACTIVE_RUNS_SQL)) {
                ps.setString(1, workflowId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("统计工作流活跃运行实例数失败: " + workflowId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<WorkflowDefinition> findEnabledByCalendarKey(String calendarTenantId, String calendarKey) {
        if (calendarKey == null || calendarKey.isBlank()) {
            return List.of();
        }
        String effectiveTenant = (calendarTenantId == null || calendarTenantId.isBlank())
                ? TenantScope.DEFAULT_ID
                : calendarTenantId;
        List<WorkflowDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            if (TenantScope.GLOBAL_ID.equals(effectiveTenant)) {
                try (PreparedStatement ps = conn.prepareStatement(SELECT_ENABLED_BY_GLOBAL_CALENDAR_SQL)) {
                    ps.setString(1, calendarKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            result.add(mapWorkflow(rs));
                        }
                    }
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement(SELECT_ENABLED_BY_TENANT_CALENDAR_SQL)) {
                    ps.setString(1, effectiveTenant);
                    ps.setString(2, calendarKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            result.add(mapWorkflow(rs));
                        }
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按排除日历查询启用中 WorkflowDefinition 失败: " + calendarKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean updateNextFireAt(String workflowId, long expectedVersion, Long nextFireAt, long updatedAt) {
        return executeWriteTransaction("联动更新 WorkflowDefinition next_fire_at 失败: " + workflowId, (conn, externalTx) -> {
            try (PreparedStatement ps = conn.prepareStatement(UPDATE_NEXT_FIRE_AT_CAS_SQL)) {
                JdbcSupport.setNullableLong(ps, 1, nextFireAt);
                ps.setLong(2, updatedAt);
                ps.setString(3, workflowId);
                ps.setLong(4, expectedVersion);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public List<WorkflowDefinition> findByReferencedDefinitionKey(String tenantId, String definitionKey) {
        if (definitionKey == null || definitionKey.isBlank()) {
            return List.of();
        }
        String targetKey = definitionKey.trim();
        List<WorkflowDefinition> tenantWorkflows = findAllByTenant(tenantId);
        List<WorkflowDefinition> matched = new ArrayList<>();
        for (WorkflowDefinition wf : tenantWorkflows) {
            Set<String> refs = WorkflowDagValidator.extractReferencedDefinitionKeys(wf.dagJson(), jsonCodec);
            if (refs.contains(targetKey)) {
                matched.add(wf);
            }
        }
        return matched;
    }

    @Override
    public List<WorkflowDefinition> findDueWorkflows(long nowMs, int batchSize) {
        if (batchSize <= 0) {
            return List.of();
        }
        List<WorkflowDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectDueSql)) {
                ps.setLong(1, nowMs);
                ps.setInt(2, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapWorkflow(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描到期 WorkflowDefinition 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public WorkflowScheduleAdvanceResult advanceScheduleWithPolicy(WorkflowDefinition workflow,
                                                                   Long nextFireAt,
                                                                   Long lastFireAt,
                                                                   long updatedAt,
                                                                   WorkflowRun runTemplate,
                                                                   List<WorkflowNodeRun> initialNodes) {
        Objects.requireNonNull(workflow, "workflow 不能为空");
        return executeWriteTransaction("推进 WorkflowDefinition 周期计划失败: " + workflow.workflowKey(), (conn, externalTx) -> {
            // 1. 先按乐观锁版本抢占并推进周期指针
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(ADVANCE_SCHEDULE_CAS_SQL)) {
                JdbcSupport.setNullableLong(ps, 1, nextFireAt);
                JdbcSupport.setNullableLong(ps, 2, lastFireAt);
                ps.setLong(3, updatedAt);
                ps.setString(4, workflow.id());
                ps.setLong(5, workflow.version());
                updated = ps.executeUpdate();
            }
            if (updated != 1) {
                return WorkflowScheduleAdvanceResult.notAdvanced();
            }
            if (runTemplate == null) {
                return WorkflowScheduleAdvanceResult.advancedNoDispatch();
            }

            // 2. 同事务回读 DB-Wins 最新策略、固化最新 dag_snapshot_json 与默认入参
            OverlappingPolicy policy = workflow.overlappingPolicy();
            int maxQueueSize = workflow.maxQueueSize();
            WorkflowFailurePolicy failurePolicy = workflow.failurePolicy();
            String latestDagJson = runTemplate.dagSnapshotJson();
            String latestDefaultInput = runTemplate.inputJson();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_SCHEDULE_POLICY_SQL)) {
                ps.setString(1, workflow.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        policy = OverlappingPolicy.valueOf(rs.getString("overlapping_policy"));
                        maxQueueSize = rs.getInt("max_queue_size");
                        failurePolicy = WorkflowFailurePolicy.valueOf(rs.getString("failure_policy"));
                        latestDagJson = rs.getString("dag_json");
                        latestDefaultInput = rs.getString("default_input");
                    }
                }
            }

            WorkflowRun effectiveRun = new WorkflowRun(
                    runTemplate.id(), runTemplate.tenantId(), runTemplate.workflowId(), runTemplate.workflowKey(),
                    runTemplate.triggerSource(), runTemplate.triggeredBy(), WorkflowRunStatus.PENDING,
                    failurePolicy, runTemplate.scheduledAt(), null, null, false,
                    null, latestDefaultInput, latestDagJson, null,
                    null, null, null, 0L, updatedAt, updatedAt
            );

            // 3. 按 OverlappingPolicy 裁决：SKIP / QUEUE 丢弃写 DISCARDED；CANCEL_PREVIOUS 取消前序
            List<ExecutionEvent> policyEvents = List.of();
            if (policy == OverlappingPolicy.SKIP) {
                if (countSingleLong(conn, COUNT_ACTIVE_RUNS_SQL, workflow.id()) > 0L) {
                    WorkflowRun discarded = asDiscardedRun(
                            effectiveRun, updatedAt, "OVERLAP_SKIPPED", "前序 WorkflowRun 仍活跃，按 SKIP 策略丢弃");
                    JdbcWorkflowRunStore.insertRunOnly(conn, discarded, null, dialect);
                    return WorkflowScheduleAdvanceResult.discarded(discarded.id(), List.of());
                }
            } else if (policy == OverlappingPolicy.QUEUE) {
                if (maxQueueSize > 0 && countSingleLong(conn, COUNT_PENDING_RUNS_SQL, workflow.id()) >= maxQueueSize) {
                    WorkflowRun discarded = asDiscardedRun(
                            effectiveRun, updatedAt, "QUEUE_FULL",
                            "待运行 WorkflowRun 队列已达上限 " + maxQueueSize + "，按 QUEUE 策略丢弃");
                    JdbcWorkflowRunStore.insertRunOnly(conn, discarded, null, dialect);
                    return WorkflowScheduleAdvanceResult.discarded(discarded.id(), List.of());
                }
            } else if (policy == OverlappingPolicy.CANCEL_PREVIOUS) {
                List<String> pendingRunIds = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(SELECT_PENDING_RUN_IDS_SQL)) {
                    ps.setString(1, workflow.id());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            pendingRunIds.add(rs.getString(1));
                        }
                    }
                }
                int cancelledPending;
                try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_RUNS_SQL)) {
                    ps.setLong(1, updatedAt);
                    ps.setLong(2, updatedAt);
                    ps.setString(3, workflow.id());
                    cancelledPending = ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(REQUEST_CANCEL_RUNNING_RUNS_SQL)) {
                    ps.setLong(1, updatedAt);
                    ps.setString(2, workflow.id());
                    ps.executeUpdate();
                }
                if (cancelledPending > 0 && !pendingRunIds.isEmpty()) {
                    List<ExecutionEvent> cancelEvents = new ArrayList<>(pendingRunIds.size());
                    for (String cancelledId : pendingRunIds) {
                        cancelEvents.add(new ExecutionEvent(
                                ExecutionEventType.WORKFLOW_CANCELLED,
                                cancelledId,
                                workflow.tenantId(),
                                workflow.workflowKey(),
                                "workflow",
                                workflow.workflowKey(),
                                1,
                                updatedAt,
                                "被新一轮周期触发按 CANCEL_PREVIOUS 策略取消",
                                "CANCEL_PREVIOUS",
                                "被新一轮周期触发按 CANCEL_PREVIOUS 策略取消"
                        ));
                    }
                    policyEvents = cancelEvents;
                }
            }

            List<WorkflowNodeRun> nodesToInsert = initialNodes;
            if (nodesToInsert == null || !Objects.equals(latestDagJson, runTemplate.dagSnapshotJson())) {
                WorkflowDag latestDag = new WorkflowDagValidator(jsonCodec, Integer.MAX_VALUE, List.of())
                        .parseFrozenStructure(latestDagJson);
                nodesToInsert = JdbcWorkflowRunStore.buildInitialNodeRuns(effectiveRun, latestDag, idGenerator, updatedAt);
            }
            JdbcWorkflowRunStore.insertRunAndNodes(conn, effectiveRun, null, nodesToInsert, dialect);
            return WorkflowScheduleAdvanceResult.dispatched(effectiveRun.id(), policyEvents);
        });
    }

    private static long countSingleLong(Connection conn, String sql, String param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static WorkflowRun asDiscardedRun(WorkflowRun template,
                                              long nowMs,
                                              String errorCode,
                                              String errorMessage) {
        return new WorkflowRun(
                template.id(), template.tenantId(), template.workflowId(), template.workflowKey(),
                template.triggerSource(), template.triggeredBy(), WorkflowRunStatus.DISCARDED,
                template.failurePolicy(), template.scheduledAt(), null, nowMs, false,
                null, template.inputJson(), template.dagSnapshotJson(), null,
                null, errorCode, errorMessage, 0L, nowMs, nowMs
        );
    }

    // ===== 内部辅助与映射 =====

    private void lockAndVerifyReferencedDefinitions(Connection conn, String tenantId, String dagJson) throws SQLException {
        Set<String> refs = WorkflowDagValidator.extractReferencedDefinitionKeys(dagJson, jsonCodec);
        if (refs.isEmpty()) {
            return;
        }
        List<String> sortedKeys = new ArrayList<>(refs);
        Collections.sort(sortedKeys);
        for (String defKey : sortedKeys) {
            try (PreparedStatement ps = conn.prepareStatement(lockReferencedDefSql)) {
                ps.setString(1, tenantId);
                ps.setString(2, defKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new JobValidationException(
                                JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND,
                                "TASK 节点引用了同租户下不存在的 JobDefinition: tenantId=" + tenantId
                                        + ", definitionKey=" + defKey
                        );
                    }
                }
            }
        }
    }

    private int executeCasUpdate(Connection conn, WorkflowDefinition updated, long expectedVersion) throws SQLException {
        int clobType = dialect.clobSqlType();
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_CAS_SQL)) {
            int i = 1;
            ps.setString(i++, updated.displayName());
            JdbcSupport.setNullableString(ps, i++, updated.description());
            JdbcSupport.setNullableClob(ps, i++, updated.dagJson(), clobType);
            ps.setString(i++, updated.triggerType().name());
            JdbcSupport.setNullableClob(ps, i++, updated.triggerConfig(), clobType);
            JdbcSupport.setNullableClob(ps, i++, updated.defaultInput(), clobType);
            ps.setString(i++, updated.overlappingPolicy().name());
            ps.setString(i++, updated.misfirePolicy().name());
            ps.setLong(i++, updated.misfireThresholdMs());
            ps.setString(i++, updated.failurePolicy().name());
            ps.setInt(i++, updated.maxConcurrency());
            ps.setInt(i++, updated.maxQueueSize());
            ps.setInt(i++, updated.enabled() ? 1 : 0);
            JdbcSupport.setNullableLong(ps, i++, updated.nextFireAt());
            ps.setInt(i++, updated.alertFailureThreshold());
            ps.setLong(i++, updated.alertCooldownMs());
            JdbcSupport.setNullableString(ps, i++, updated.calendarKey());
            JdbcSupport.setNullableString(ps, i++, updated.updatedBy());
            ps.setLong(i++, updated.updatedAt());
            ps.setString(i++, updated.tenantId());
            ps.setString(i++, updated.workflowKey());
            ps.setLong(i, expectedVersion);
            return ps.executeUpdate();
        }
    }

    private static void bindWorkflow(PreparedStatement ps, WorkflowDefinition wf, int clobType) throws SQLException {
        int i = 1;
        ps.setString(i++, wf.id());
        ps.setString(i++, wf.tenantId());
        ps.setString(i++, wf.workflowKey());
        ps.setString(i++, wf.displayName());
        JdbcSupport.setNullableString(ps, i++, wf.description());
        JdbcSupport.setNullableClob(ps, i++, wf.dagJson(), clobType);
        ps.setString(i++, wf.triggerType().name());
        JdbcSupport.setNullableClob(ps, i++, wf.triggerConfig(), clobType);
        JdbcSupport.setNullableClob(ps, i++, wf.defaultInput(), clobType);
        ps.setString(i++, wf.overlappingPolicy().name());
        ps.setString(i++, wf.misfirePolicy().name());
        ps.setLong(i++, wf.misfireThresholdMs());
        ps.setString(i++, wf.failurePolicy().name());
        ps.setInt(i++, wf.maxConcurrency());
        ps.setInt(i++, wf.maxQueueSize());
        ps.setInt(i++, wf.runningCount());
        ps.setInt(i++, wf.enabled() ? 1 : 0);
        JdbcSupport.setNullableLong(ps, i++, wf.nextFireAt());
        JdbcSupport.setNullableLong(ps, i++, wf.lastFireAt());
        ps.setInt(i++, wf.consecutiveFailures());
        ps.setInt(i++, wf.alertFailureThreshold());
        ps.setLong(i++, wf.alertCooldownMs());
        JdbcSupport.setNullableLong(ps, i++, wf.lastAlertAt());
        ps.setInt(i++, wf.suppressedAlertCount());
        JdbcSupport.setNullableString(ps, i++, wf.calendarKey());
        ps.setString(i++, wf.source().name());
        JdbcSupport.setNullableString(ps, i++, wf.updatedBy());
        ps.setLong(i++, wf.version());
        ps.setLong(i++, wf.createdAt());
        ps.setLong(i, wf.updatedAt());
    }

    private static WorkflowDefinition mapWorkflow(ResultSet rs) throws SQLException {
        return new WorkflowDefinition(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("workflow_key"),
                rs.getString("display_name"),
                rs.getString("description"),
                rs.getString("dag_json"),
                TriggerType.valueOf(rs.getString("trigger_type")),
                rs.getString("trigger_config"),
                rs.getString("default_input"),
                OverlappingPolicy.valueOf(rs.getString("overlapping_policy")),
                MisfirePolicy.valueOf(rs.getString("misfire_policy")),
                rs.getLong("misfire_threshold_ms"),
                WorkflowFailurePolicy.valueOf(rs.getString("failure_policy")),
                rs.getInt("max_concurrency"),
                rs.getInt("max_queue_size"),
                rs.getInt("running_count"),
                rs.getInt("enabled") == 1,
                JdbcSupport.getNullableLong(rs, "next_fire_at"),
                JdbcSupport.getNullableLong(rs, "last_fire_at"),
                rs.getInt("consecutive_failures"),
                rs.getInt("alert_failure_threshold"),
                rs.getLong("alert_cooldown_ms"),
                JdbcSupport.getNullableLong(rs, "last_alert_at"),
                rs.getInt("suppressed_alert_count"),
                rs.getString("calendar_key"),
                JdbcSupport.parseEnumOrDefault(rs.getString("source"), DefinitionSource.class, DefinitionSource.API),
                rs.getString("updated_by"),
                rs.getLong("version"),
                rs.getLong("created_at"),
                rs.getLong("updated_at")
        );
    }

    private static String resolveWorkflowId(Connection conn,
                                            String candidateId,
                                            String tenantId,
                                            String workflowKey) throws SQLException {
        if (candidateId != null && !candidateId.isBlank()) {
            return candidateId;
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ID_BY_KEY_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, workflowKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        }
        throw new AtengJobException("无法解析 WorkflowDefinition 主键 ID: tenantId=" + tenantId + ", workflowKey=" + workflowKey);
    }

    private <T> T executeWriteTransaction(String errorMessage, SqlTransactionAction<T> action) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                prevIsolation = conn.getTransactionIsolation();
                if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                        && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                    conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    switchedIsolation = true;
                }
                conn.setAutoCommit(false);
            }
            try {
                T result = action.execute(conn, externalTx);
                if (!externalTx) {
                    conn.commit();
                }
                return result;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException(errorMessage, e);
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
            if (switchedIsolation) {
                try {
                    conn.setTransactionIsolation(prevIsolation);
                } catch (SQLException ignored) {
                    // 连接可能已断开，忽略隔离级别还原异常
                }
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private static Savepoint setSavepointQuietly(Connection conn) {
        try {
            return conn.setSavepoint();
        } catch (SQLException ignored) {
            return null;
        }
    }

    private static String escapeLike(String raw) {
        return raw.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    @FunctionalInterface
    private interface SqlTransactionAction<T> {
        T execute(Connection conn, boolean externalTx) throws SQLException;
    }
}
