package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.AdvanceScheduleResult;
import io.github.atengk.job.core.model.DefinitionQuery;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.workflow.WorkflowDagValidator;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的 {@link JobDefinitionStore} 实现，严格守护 DB-Wins 首次建档语义。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobDefinitionStore implements JobDefinitionStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcJobDefinitionStore.class);

    private static final String INSERT_SQL = """
            INSERT INTO ateng_job_definition (
                id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                trigger_type, trigger_config, default_params, params_schema,
                overlapping_policy, misfire_policy, misfire_threshold_ms,
                max_concurrency, max_queue_size, running_count,
                max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                enabled, next_fire_at, last_fire_at,
                consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                calendar_key, source, updated_by, version, created_at, updated_at, execution_mode,
                shard_max_concurrency, shard_fail_fast, shard_reduce_on_partial_failure
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?
            )
            """;

    private static final String SELECT_COLUMNS = """
            id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
            trigger_type, trigger_config, default_params, params_schema,
            overlapping_policy, misfire_policy, misfire_threshold_ms,
            max_concurrency, max_queue_size, running_count,
            max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
            enabled, next_fire_at, last_fire_at,
            consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
            calendar_key, source, updated_by, version, created_at, updated_at, execution_mode,
            shard_max_concurrency, shard_fail_fast, shard_reduce_on_partial_failure
            """;

    private static final String SELECT_BY_KEY_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_definition WHERE tenant_id = ? AND definition_key = ?";

    private static final String SELECT_ALL_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_definition ORDER BY tenant_id ASC, definition_key ASC";

    private static final String SELECT_ALL_BY_TENANT_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_definition WHERE tenant_id = ? ORDER BY definition_key ASC";

    private static final String SELECT_DUE_BASE_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_definition WHERE enabled = 1 AND next_fire_at IS NOT NULL AND next_fire_at <= ? "
            + "ORDER BY next_fire_at ASC, id ASC ";

    private static final String UPDATE_DEFINITION_CAS_SQL = """
            UPDATE ateng_job_definition
            SET worker_group = ?, handler_name = ?, display_name = ?, description = ?,
                trigger_type = ?, trigger_config = ?, default_params = ?, params_schema = ?,
                overlapping_policy = ?, misfire_policy = ?, misfire_threshold_ms = ?,
                max_concurrency = ?, max_queue_size = ?,
                max_retries = ?, retry_backoff_ms = ?, failover_max_retries = ?, timeout_ms = ?,
                enabled = ?, next_fire_at = ?,
                alert_failure_threshold = ?, alert_cooldown_ms = ?, calendar_key = ?, execution_mode = ?,
                shard_max_concurrency = ?, shard_fail_fast = ?, shard_reduce_on_partial_failure = ?,
                updated_by = ?, version = version + 1, updated_at = ?
            WHERE tenant_id = ? AND definition_key = ? AND version = ?
            """;

    private static final String UPDATE_ENABLED_SQL = """
            UPDATE ateng_job_definition
            SET enabled = ?, next_fire_at = ?, updated_by = ?, version = version + 1, updated_at = ?
            WHERE tenant_id = ? AND definition_key = ?
            """;

    private static final String UPDATE_ENABLED_CAS_SQL = """
            UPDATE ateng_job_definition
            SET enabled = ?, next_fire_at = ?, updated_by = ?, version = version + 1, updated_at = ?
            WHERE tenant_id = ? AND definition_key = ? AND version = ?
            """;

    private static final String SELECT_ID_BY_KEY_SQL = """
            SELECT id FROM ateng_job_definition WHERE tenant_id = ? AND definition_key = ?
            """;

    private static final String SELECT_WORKFLOW_DAGS_BY_TENANT_SQL = """
            SELECT dag_json FROM ateng_job_workflow WHERE tenant_id = ?
            """;

    private static final String DELETE_BY_KEY_SQL = """
            DELETE FROM ateng_job_definition WHERE tenant_id = ? AND definition_key = ?
            """;

    private static final String DELETE_BY_KEY_IF_NO_ACTIVE_SQL = """
            DELETE FROM ateng_job_definition
            WHERE tenant_id = ? AND definition_key = ?
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a WHERE a.definition_id = ateng_job_definition.id
              )
            """;

    private static final String SELECT_DISTINCT_TENANTS_SQL = """
            SELECT DISTINCT tenant_id FROM ateng_job_definition ORDER BY tenant_id ASC
            """;

    private static final String SELECT_ENABLED_BY_TENANT_CALENDAR_SQL = "SELECT " + SELECT_COLUMNS
            + " FROM ateng_job_definition WHERE enabled = 1 AND tenant_id = ? AND calendar_key = ? "
            + "ORDER BY definition_key ASC";

    private static final String SELECT_ENABLED_BY_GLOBAL_CALENDAR_SQL = "SELECT "
            + "d.id, d.tenant_id, d.definition_key, d.worker_group, d.handler_name, d.display_name, d.description, "
            + "d.trigger_type, d.trigger_config, d.default_params, d.params_schema, "
            + "d.overlapping_policy, d.misfire_policy, d.misfire_threshold_ms, "
            + "d.max_concurrency, d.max_queue_size, d.running_count, "
            + "d.max_retries, d.retry_backoff_ms, d.failover_max_retries, d.timeout_ms, "
            + "d.enabled, d.next_fire_at, d.last_fire_at, "
            + "d.consecutive_failures, d.alert_failure_threshold, d.alert_cooldown_ms, d.last_alert_at, d.suppressed_alert_count, "
            + "d.calendar_key, d.source, d.updated_by, d.version, d.created_at, d.updated_at, d.execution_mode, "
            + "d.shard_max_concurrency, d.shard_fail_fast, d.shard_reduce_on_partial_failure "
            + "FROM ateng_job_definition d "
            + "WHERE d.enabled = 1 AND d.calendar_key = ? "
            + "AND (d.tenant_id = 'global' OR NOT EXISTS ("
            + "SELECT 1 FROM ateng_job_calendar tc WHERE tc.tenant_id = d.tenant_id AND tc.calendar_key = d.calendar_key"
            + ")) ORDER BY d.tenant_id ASC, d.definition_key ASC";

    private static final String UPDATE_NEXT_FIRE_AT_CAS_SQL = """
            UPDATE ateng_job_definition
            SET next_fire_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND version = ? AND enabled = 1
            """;

    private static final String ADVANCE_SCHEDULE_CAS_SQL = """
            UPDATE ateng_job_definition
            SET next_fire_at = ?, last_fire_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND version = ? AND enabled = 1
            """;

    private static final String SELECT_POLICY_SQL = """
            SELECT tenant_id, definition_key, calendar_key, overlapping_policy, max_queue_size, max_concurrency,
                   running_count, trigger_type, trigger_config, execution_mode, worker_group, handler_name
            FROM ateng_job_definition
            WHERE id = ?
            """;

    private static final String REARM_FIXED_DELAY_AFTER_DISCARD_SQL = """
            UPDATE ateng_job_definition
            SET next_fire_at = ?, updated_at = ?
            WHERE id = ? AND trigger_type = 'FIXED_DELAY' AND enabled = 1 AND next_fire_at IS NULL
            """;

    private static final String COUNT_ACTIVE_BY_DEF_SQL = """
            SELECT COUNT(*) FROM ateng_job_execution_active WHERE definition_id = ?
            """;

    private static final String COUNT_ACTIVE_SCHEDULED_BY_DEF_SQL = """
            SELECT COUNT(*)
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.definition_id = ? AND e.trigger_source = 'SCHEDULED'
            """;

    private static final String COUNT_PENDING_NON_CHILD_BY_DEF_SQL = """
            SELECT COUNT(*)
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.definition_id = ? AND a.status = 'PENDING'
              AND e.execution_kind NOT IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE')
            """;

    private static final String COUNT_PENDING_BY_DEF_SQL = """
            SELECT COUNT(*) FROM ateng_job_execution_active WHERE definition_id = ? AND status = 'PENDING'
            """;

    private static final String SELECT_PENDING_NON_CHILD_BY_DEF_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, attempt
            FROM ateng_job_execution_active
            WHERE definition_id = ? AND status = 'PENDING'
              AND execution_kind NOT IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE')
            """;

    private static final String DELETE_PENDING_CHILDREN_BY_DEF_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE definition_id = ? AND status = 'PENDING'
              AND execution_kind IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE')
            """;

    private static final String CANCEL_PENDING_CHILDREN_BY_DEF_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?,
                error_code = 'CANCEL_PREVIOUS', error_message = '被新一轮触发按 CANCEL_PREVIOUS 策略取消',
                updated_at = ?
            WHERE definition_id = ? AND status = 'PENDING'
              AND execution_kind IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE')
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a WHERE a.id = ateng_job_execution.id
              )
            """;

    private static final String REQUEST_CANCEL_RUNNING_BY_DEF_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE definition_id = ? AND status = 'RUNNING' AND cancel_requested = 0
            """;

    private static final String REQUEST_CANCEL_RUNNING_BY_DEF_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE definition_id = ? AND status = 'RUNNING' AND cancel_requested = 0
              AND EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a
                  WHERE a.id = ateng_job_execution.id AND a.cancel_requested = 1
              )
            """;

    private static final String DELETE_PENDING_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_PENDING_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String selectDueSql;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final UuidV7Generator idGenerator;

    public JdbcJobDefinitionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect, new DefaultJobJsonCodec(), Clock.systemUTC());
    }

    public JdbcJobDefinitionStore(ConnectionProvider connectionProvider, SqlDialect dialect, JobJsonCodec jsonCodec) {
        this(connectionProvider, dialect, jsonCodec, Clock.systemUTC());
    }

    public JdbcJobDefinitionStore(ConnectionProvider connectionProvider,
                                  SqlDialect dialect,
                                  JobJsonCodec jsonCodec,
                                  Clock clock) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.selectDueSql = dialect.applyLimit(SELECT_DUE_BASE_SQL);
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = new TriggerScheduleCalculator(this.jsonCodec);
        this.idGenerator = new UuidV7Generator(clock != null ? clock : Clock.systemUTC());
    }

    @Override
    public boolean supportsAtomicRevision() {
        return true;
    }

    @Override
    public boolean insertIfAbsent(JobDefinition definition) {
        return insertIfAbsentWithRevision(definition, null);
    }

    @Override
    public boolean insertIfAbsentWithRevision(JobDefinition definition, DefinitionRevisionDraft revision) {
        Objects.requireNonNull(definition, "definition 不能为空");
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                // MySQL/MariaDB 推进与 CANCEL_PREVIOUS 切至 READ COMMITTED，防旧 Read View 漏看活跃子分片
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            // 参与外部事务时以最外层复合 Savepoint 包裹“写定义 + 写修订”，避免异常被外层吞掉后产生半写态或 PG 25P02
            Savepoint compositeSp = externalTx ? conn.setSavepoint() : null;
            try {
                try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                    bindDefinition(ps, definition, dialect.clobSqlType());
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (dialect.isUniqueConstraintViolation(e)) {
                        if (compositeSp != null) {
                            JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                        } else if (!externalTx) {
                            JdbcSupport.rollbackQuietly(conn);
                        }
                        // DB-Wins：已存在定义绝不被启动期代码元数据覆盖，且绝不追加多余修订
                        return false;
                    }
                    throw e;
                }
                if (revision != null) {
                    JdbcDefinitionRevisionSupport.insertNextRevision(
                            conn, definition.tenantId(), definition.id(), definition.definitionKey(), revision, dialect);
                }
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                if (!externalTx) {
                    conn.commit();
                }
                return true;
            } catch (SQLException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                } else if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("插入 JobDefinition 失败: " + definition.definitionKey(), e);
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
    public Optional<JobDefinition> findByKey(String tenantId, String definitionKey) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_KEY_SQL)) {
                ps.setString(1, tenantId);
                ps.setString(2, definitionKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(mapDefinition(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 JobDefinition 失败: " + definitionKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<JobDefinition> findDueDefinitions(long nowMs, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<JobDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectDueSql)) {
                ps.setLong(1, nowMs);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapDefinition(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描到期 JobDefinition 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean advanceSchedule(String definitionId,
                                   long expectedVersion,
                                   Long nextFireAt,
                                   Long lastFireAt,
                                   long updatedAt,
                                   JobExecution executionToDispatch) {
        Objects.requireNonNull(definitionId, "definitionId 不能为空");
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement(ADVANCE_SCHEDULE_CAS_SQL)) {
                    JdbcSupport.setNullableLong(ps, 1, nextFireAt);
                    JdbcSupport.setNullableLong(ps, 2, lastFireAt);
                    ps.setLong(3, updatedAt);
                    ps.setString(4, definitionId);
                    ps.setLong(5, expectedVersion);
                    updated = ps.executeUpdate();
                }
                if (updated != 1) {
                    conn.rollback();
                    return false;
                }
                if (executionToDispatch != null) {
                    JdbcExecutionWriter.insertActiveAndCold(conn, executionToDispatch, dialect);
                }
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("推进 JobDefinition 调度计划失败: " + definitionId, e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public AdvanceScheduleResult advanceScheduleWithPolicy(JobDefinition definition,
                                                           Long nextFireAt,
                                                           Long lastFireAt,
                                                           long updatedAt,
                                                           JobExecution executionToDispatch) {
        Objects.requireNonNull(definition, "definition 不能为空");
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                // MySQL/MariaDB 推进与 CANCEL_PREVIOUS 切至 READ COMMITTED，防旧 Read View 漏看活跃子分片
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 1. 先按严格锁序锁定并 CAS 推进父定义计划
                int updated;
                try (PreparedStatement ps = conn.prepareStatement(ADVANCE_SCHEDULE_CAS_SQL)) {
                    JdbcSupport.setNullableLong(ps, 1, nextFireAt);
                    JdbcSupport.setNullableLong(ps, 2, lastFireAt);
                    ps.setLong(3, updatedAt);
                    ps.setString(4, definition.id());
                    ps.setLong(5, definition.version());
                    updated = ps.executeUpdate();
                }
                if (updated != 1) {
                    conn.rollback();
                    return AdvanceScheduleResult.notAdvanced();
                }
                if (executionToDispatch == null) {
                    conn.commit();
                    return AdvanceScheduleResult.advancedNoDispatch();
                }

                // 2. 同事务读取 DB-Wins 最新策略、并发配置、执行分发模式、排除日历与触发配置
                String tenantId = definition.tenantId();
                String definitionKey = definition.definitionKey();
                String calendarKey = definition.calendarKey();
                OverlappingPolicy policy = definition.overlappingPolicy();
                int maxQueueSize = definition.maxQueueSize();
                int maxConcurrency = definition.maxConcurrency();
                int runningCount = definition.runningCount();
                TriggerType triggerType = definition.triggerType();
                String triggerConfig = definition.triggerConfig();
                ExecutionMode executionMode = definition.executionMode();
                String workerGroup = definition.workerGroup();
                String handlerName = definition.handlerName();
                try (PreparedStatement ps = conn.prepareStatement(SELECT_POLICY_SQL)) {
                    ps.setString(1, definition.id());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            tenantId = rs.getString("tenant_id");
                            definitionKey = rs.getString("definition_key");
                            calendarKey = rs.getString("calendar_key");
                            policy = OverlappingPolicy.valueOf(rs.getString("overlapping_policy"));
                            maxQueueSize = rs.getInt("max_queue_size");
                            maxConcurrency = rs.getInt("max_concurrency");
                            runningCount = rs.getInt("running_count");
                            triggerType = TriggerType.valueOf(rs.getString("trigger_type"));
                            triggerConfig = rs.getString("trigger_config");
                            executionMode = JdbcSupport.parseEnumOrDefault(
                                    rs.getString("execution_mode"), ExecutionMode.class, ExecutionMode.CLUSTER);
                            workerGroup = rs.getString("worker_group");
                            handlerName = rs.getString("handler_name");
                        }
                    }
                }

                // 3. 按 OverlappingPolicy 裁决：丢弃仅写冷表且绝不告警
                boolean broadcast = executionMode == ExecutionMode.BROADCAST;
                boolean sharding = executionMode == ExecutionMode.SHARDING;
                ExecutionKind discardedKind = broadcast
                        ? ExecutionKind.BROADCAST_PARENT
                        : (sharding ? ExecutionKind.SHARD_PARENT : ExecutionKind.STANDARD);
                List<ExecutionEvent> events = new ArrayList<>();

                if (policy == OverlappingPolicy.SKIP) {
                    if (countRows(conn, COUNT_ACTIVE_BY_DEF_SQL, definition.id()) > 0) {
                        JobExecution discarded = asDiscarded(
                                executionToDispatch, discardedKind, updatedAt,
                                "OVERLAP_SKIPPED", "前序实例仍活跃，按 SKIP 策略丢弃");
                        JdbcExecutionWriter.insertColdOnly(conn, discarded, dialect);
                        rearmFixedDelayAfterDiscard(
                                conn, definition.id(), tenantId, definitionKey, calendarKey,
                                triggerType, triggerConfig, nextFireAt, updatedAt);
                        conn.commit();
                        return AdvanceScheduleResult.discarded(discardedEvent(discarded));
                    }
                } else if (policy == OverlappingPolicy.QUEUE) {
                    long queued = (broadcast || sharding)
                            ? countRows(conn, COUNT_PENDING_NON_CHILD_BY_DEF_SQL, definition.id())
                            : countRows(conn, COUNT_PENDING_BY_DEF_SQL, definition.id());
                    if (maxQueueSize > 0 && queued >= maxQueueSize) {
                        JobExecution discarded = asDiscarded(
                                executionToDispatch, discardedKind, updatedAt,
                                "QUEUE_FULL", "待执行队列已达上限 " + maxQueueSize + "，按 QUEUE 策略丢弃");
                        JdbcExecutionWriter.insertColdOnly(conn, discarded, dialect);
                        rearmFixedDelayAfterDiscard(
                                conn, definition.id(), tenantId, definitionKey, calendarKey,
                                triggerType, triggerConfig, nextFireAt, updatedAt);
                        conn.commit();
                        return AdvanceScheduleResult.discarded(discardedEvent(discarded));
                    }
                } else if (policy == OverlappingPolicy.CANCEL_PREVIOUS) {
                    events.addAll(cancelPreviousExecutions(conn, definition.id(), updatedAt));
                    // 前序若为 BROADCAST / SHARDING 且全部子执行均在 PENDING 态被取消，需立即收口前序父实例并释放槽位
                    events.addAll(JdbcBroadcastSupport.settleCompletedParentsForDefinition(
                            conn, definition.id(), updatedAt, dialect));
                    events.addAll(JdbcShardingSupport.settleCompletedParentsForDefinition(
                            conn, definition.id(), updatedAt, dialect, jsonCodec));
                }

                // 4. 分发执行：CLUSTER 写单实例；SHARDING 经 tryAcquireSlot 裁决（有槽位即派发 SHARD_MAP，满槽位/未到期转 PENDING 排队）；
                //    BROADCAST 同样严格经 tryAcquireSlot 裁决并按在线节点快照扇出
                if (!broadcast && !sharding) {
                    JdbcExecutionWriter.insertActiveAndCold(conn, executionToDispatch, dialect);
                    conn.commit();
                    return AdvanceScheduleResult.dispatched(events);
                }

                if (sharding) {
                    if (executionToDispatch.scheduledAt() > updatedAt
                            || !JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, definition.id())) {
                        JobExecution pendingParent = JdbcShardingSupport.asPendingShardingParent(executionToDispatch);
                        JdbcExecutionWriter.insertActiveAndCold(conn, pendingParent, dialect);
                        conn.commit();
                        return new AdvanceScheduleResult(true, false, events);
                    }
                    JobExecution activeParent = JdbcShardingSupport.asActiveShardingParent(executionToDispatch, updatedAt);
                    JdbcExecutionWriter.insertActiveAndCold(conn, activeParent, dialect);
                    JdbcShardingSupport.insertShardMapChild(conn, activeParent, updatedAt, idGenerator, dialect);
                    conn.commit();
                    return AdvanceScheduleResult.dispatched(events);
                }

                if (executionToDispatch.scheduledAt() > updatedAt
                        || !JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, definition.id())) {
                    // 延迟未到期或定义级槽位已被前序占满（QUEUE / CANCEL_PREVIOUS 等待前序退出 / CONCURRENT 满额）：
                    // 先以 PENDING BROADCAST_PARENT 排队，待前序释放槽位或到期时自动原子扇出，严禁重叠执行
                    JobExecution pendingParent = JdbcBroadcastSupport.asPendingBroadcastParent(executionToDispatch);
                    JdbcExecutionWriter.insertActiveAndCold(conn, pendingParent, dialect);
                    conn.commit();
                    return new AdvanceScheduleResult(true, false, events);
                }

                List<String> onlineNodes = JdbcBroadcastSupport.findOnlineEligibleNodeIds(
                        conn, workerGroup, handlerName, jsonCodec);
                if (onlineNodes.isEmpty()) {
                    JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, definition.id());
                    events.addAll(JdbcBroadcastSupport.persistNoOnlineWorkersAndAlert(
                            conn, executionToDispatch, updatedAt, dialect));
                    rearmFixedDelayAfterDiscard(
                            conn, definition.id(), tenantId, definitionKey, calendarKey,
                            triggerType, triggerConfig, nextFireAt, updatedAt);
                    conn.commit();
                    return new AdvanceScheduleResult(true, false, events);
                }

                JobExecution activeParent = JdbcBroadcastSupport.asActiveBroadcastParent(executionToDispatch, updatedAt);
                JdbcExecutionWriter.insertActiveAndCold(conn, activeParent, dialect);
                JdbcBroadcastSupport.fanOutChildren(conn, activeParent, onlineNodes, idGenerator, dialect);
                conn.commit();
                return AdvanceScheduleResult.dispatched(events);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("按重叠策略推进 JobDefinition 失败: " + definition.id(), e);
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
                try {
                    conn.setTransactionIsolation(prevIsolation);
                } catch (SQLException ignored) {
                    // 连接可能已断开，忽略隔离级别还原异常交由连接池驱逐
                }
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public int reconcileRunningCounts() {
        return JdbcDefinitionQuotaAndAlertSupport.reconcileRunningCounts(connectionProvider, dialect);
    }

    @Override
    public List<JobDefinition> findAll() {
        List<JobDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapDefinition(rs));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询全部 JobDefinition 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<JobDefinition> findAllByTenant(String tenantId) {
        List<JobDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_BY_TENANT_SQL)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapDefinition(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按租户查询 JobDefinition 失败: " + tenantId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public PageResult<JobDefinition> query(DefinitionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (query.tenantId() != null && !query.tenantId().isBlank()) {
            where.append(" AND tenant_id = ?");
            params.add(query.tenantId());
        }
        if (!query.allowedWorkerGroups().isEmpty()) {
            JdbcSupport.appendInClause(where, "worker_group", query.allowedWorkerGroups(), params);
        }
        if (query.workerGroup() != null && !query.workerGroup().isBlank()) {
            where.append(" AND worker_group = ?");
            params.add(query.workerGroup());
        }
        if (query.keyword() != null && !query.keyword().isBlank()) {
            // 统一使用非反斜杠 ANSI 转义符 '!'，规避 MySQL/MariaDB 默认关闭 NO_BACKSLASH_ESCAPES 时的语法错误
            String escaped = "%" + escapeLike(query.keyword().trim().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (LOWER(definition_key) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(display_name) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(handler_name) LIKE ? ESCAPE '!')");
            params.add(escaped);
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

        String countSql = "SELECT COUNT(*) FROM ateng_job_definition" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + SELECT_COLUMNS + " FROM ateng_job_definition" + where
                        + " ORDER BY tenant_id ASC, definition_key ASC");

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
            List<JobDefinition> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapDefinition(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 JobDefinition 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean update(JobDefinition updated, long expectedVersion) {
        return executeUpdateWithRevision(updated, expectedVersion, null).updated();
    }

    @Override
    public boolean updateWithRevision(JobDefinition updated,
                                      long expectedVersion,
                                      DefinitionRevisionDraft revision) {
        return executeUpdateWithRevision(updated, expectedVersion, revision).updated();
    }

    @Override
    public Optional<DefinitionRevision> updateAndAppendRevision(JobDefinition updated,
                                                                long expectedVersion,
                                                                DefinitionRevisionDraft revision) {
        Objects.requireNonNull(revision, "revision 不能为空");
        UpdateWithRevisionOutcome outcome = executeUpdateWithRevision(updated, expectedVersion, revision);
        return outcome.updated() ? Optional.ofNullable(outcome.revision()) : Optional.empty();
    }

    private UpdateWithRevisionOutcome executeUpdateWithRevision(JobDefinition updated,
                                                                long expectedVersion,
                                                                DefinitionRevisionDraft revision) {
        Objects.requireNonNull(updated, "updated 不能为空");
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
            Savepoint compositeSp = externalTx ? conn.setSavepoint() : null;
            try {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement(UPDATE_DEFINITION_CAS_SQL)) {
                    int clobType = dialect.clobSqlType();
                    ps.setString(1, updated.workerGroup());
                    ps.setString(2, updated.handlerName());
                    ps.setString(3, updated.displayName());
                    JdbcSupport.setNullableString(ps, 4, updated.description());
                    ps.setString(5, updated.triggerType().name());
                    JdbcSupport.setNullableClob(ps, 6, updated.triggerConfig(), clobType);
                    JdbcSupport.setNullableClob(ps, 7, updated.defaultParams(), clobType);
                    JdbcSupport.setNullableClob(ps, 8, updated.paramsSchema(), clobType);
                    ps.setString(9, updated.overlappingPolicy().name());
                    ps.setString(10, updated.misfirePolicy().name());
                    ps.setLong(11, updated.misfireThresholdMs());
                    ps.setInt(12, updated.maxConcurrency());
                    ps.setInt(13, updated.maxQueueSize());
                    ps.setInt(14, updated.maxRetries());
                    ps.setLong(15, updated.retryBackoffMs());
                    ps.setInt(16, updated.failoverMaxRetries());
                    ps.setLong(17, updated.timeoutMs());
                    ps.setInt(18, updated.enabled() ? 1 : 0);
                    JdbcSupport.setNullableLong(ps, 19, updated.nextFireAt());
                    ps.setInt(20, updated.alertFailureThreshold());
                    ps.setLong(21, updated.alertCooldownMs());
                    JdbcSupport.setNullableString(ps, 22, updated.calendarKey());
                    ps.setString(23, updated.executionMode().name());
                    ps.setInt(24, updated.shardMaxConcurrency());
                    ps.setInt(25, updated.shardFailFast() ? 1 : 0);
                    ps.setInt(26, updated.shardReduceOnPartialFailure() ? 1 : 0);
                    JdbcSupport.setNullableString(ps, 27, updated.updatedBy());
                    ps.setLong(28, updated.updatedAt());
                    ps.setString(29, updated.tenantId());
                    ps.setString(30, updated.definitionKey());
                    ps.setLong(31, expectedVersion);
                    rows = ps.executeUpdate();
                }
                if (rows != 1) {
                    if (compositeSp != null) {
                        JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                    } else if (!externalTx) {
                        conn.rollback();
                    }
                    return new UpdateWithRevisionOutcome(false, null);
                }
                DefinitionRevision inserted = null;
                if (revision != null) {
                    // 持有定义行写锁的同事务内顺序追加修订，确保 revision_no 单调递增且与定义修改原子提交
                    String definitionId = resolveDefinitionId(conn, updated.id(), updated.tenantId(), updated.definitionKey());
                    inserted = JdbcDefinitionRevisionSupport.insertNextRevision(
                            conn, updated.tenantId(), definitionId, updated.definitionKey(), revision, dialect);
                }
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                if (!externalTx) {
                    conn.commit();
                }
                return new UpdateWithRevisionOutcome(true, inserted);
            } catch (SQLException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                } else if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("更新 JobDefinition 失败: " + updated.definitionKey(), e);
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

    private record UpdateWithRevisionOutcome(boolean updated, DefinitionRevision revision) {
    }

    @Override
    public boolean setEnabled(String tenantId,
                              String definitionKey,
                              boolean enabled,
                              Long nextFireAt,
                              String updatedBy,
                              long updatedAt) {
        return executeSetEnabled(tenantId, definitionKey, null, enabled, nextFireAt, updatedBy, updatedAt, null);
    }

    @Override
    public boolean setEnabledWithRevision(String tenantId,
                                          String definitionKey,
                                          long expectedVersion,
                                          boolean enabled,
                                          Long nextFireAt,
                                          String updatedBy,
                                          long updatedAt,
                                          DefinitionRevisionDraft revision) {
        return executeSetEnabled(
                tenantId, definitionKey, expectedVersion, enabled, nextFireAt, updatedBy, updatedAt, revision);
    }

    private boolean executeSetEnabled(String tenantId,
                                      String definitionKey,
                                      Long expectedVersion,
                                      boolean enabled,
                                      Long nextFireAt,
                                      String updatedBy,
                                      long updatedAt,
                                      DefinitionRevisionDraft revision) {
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
            Savepoint compositeSp = externalTx ? conn.setSavepoint() : null;
            try {
                int rows;
                String sql = expectedVersion == null ? UPDATE_ENABLED_SQL : UPDATE_ENABLED_CAS_SQL;
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setInt(1, enabled ? 1 : 0);
                    JdbcSupport.setNullableLong(ps, 2, nextFireAt);
                    JdbcSupport.setNullableString(ps, 3, updatedBy);
                    ps.setLong(4, updatedAt);
                    ps.setString(5, tenantId);
                    ps.setString(6, definitionKey);
                    if (expectedVersion != null) {
                        ps.setLong(7, expectedVersion);
                    }
                    rows = ps.executeUpdate();
                }
                if (rows != 1) {
                    if (compositeSp != null) {
                        JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                    } else if (!externalTx) {
                        conn.rollback();
                    }
                    return false;
                }
                if (revision != null) {
                    String definitionId = resolveDefinitionId(conn, null, tenantId, definitionKey);
                    JdbcDefinitionRevisionSupport.insertNextRevision(
                            conn, tenantId, definitionId, definitionKey, revision, dialect);
                }
                if (compositeSp != null) {
                    JdbcSupport.releaseSavepointQuietly(conn, compositeSp);
                }
                if (!externalTx) {
                    conn.commit();
                }
                return true;
            } catch (SQLException e) {
                if (compositeSp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, compositeSp);
                } else if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("切换 JobDefinition 启停状态失败: " + definitionKey, e);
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

    private static String resolveDefinitionId(Connection conn,
                                              String candidateId,
                                              String tenantId,
                                              String definitionKey) throws SQLException {
        if (candidateId != null && !candidateId.isBlank()) {
            return candidateId;
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ID_BY_KEY_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, definitionKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        }
        throw new AtengJobException("无法解析 JobDefinition 主键 ID: tenantId=" + tenantId + ", definitionKey=" + definitionKey);
    }

    @Override
    public long countActiveExecutions(String definitionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(COUNT_ACTIVE_BY_DEF_SQL)) {
                ps.setString(1, definitionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("统计定义活跃执行数失败: " + definitionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public long countActiveScheduledExecutions(String definitionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(COUNT_ACTIVE_SCHEDULED_BY_DEF_SQL)) {
                ps.setString(1, definitionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("统计定义活跃周期执行数失败: " + definitionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean deleteByKeyIfNoActive(String tenantId, String definitionKey) {
        return deleteByKeyGuarded(tenantId, definitionKey) == DeleteResult.DELETED;
    }

    @Override
    public DeleteResult deleteByKeyGuarded(String tenantId, String definitionKey) {
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        String lockSql = dialect.supportsSelectForUpdate()
                ? SELECT_ID_BY_KEY_SQL + " FOR UPDATE"
                : SELECT_ID_BY_KEY_SQL;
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
                // 1. 严格遵守 definition -> workflow / active 锁序：先行锁定目标 JobDefinition 行
                String definitionId;
                try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
                    ps.setString(1, effectiveTenant);
                    ps.setString(2, definitionKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            if (!externalTx) {
                                conn.commit();
                            }
                            return DeleteResult.NOT_FOUND;
                        }
                        definitionId = rs.getString(1);
                    }
                }
                // 2. 跨聚合引用保护：核验同租户下无任意 WorkflowDefinition 的 TASK 节点引用该定义
                if (isReferencedByAnyWorkflow(conn, effectiveTenant, definitionKey)) {
                    if (!externalTx) {
                        conn.commit();
                    }
                    return DeleteResult.REFERENCED_BY_WORKFLOW;
                }
                // 3. 核验热表无活跃执行实例后执行原子删除
                long activeCount;
                try (PreparedStatement ps = conn.prepareStatement(COUNT_ACTIVE_BY_DEF_SQL)) {
                    ps.setString(1, definitionId);
                    try (ResultSet rs = ps.executeQuery()) {
                        activeCount = rs.next() ? rs.getLong(1) : 0L;
                    }
                }
                if (activeCount > 0L) {
                    if (!externalTx) {
                        conn.commit();
                    }
                    return DeleteResult.ACTIVE_EXECUTIONS_EXIST;
                }
                int deletedRows;
                try (PreparedStatement ps = conn.prepareStatement(DELETE_BY_KEY_IF_NO_ACTIVE_SQL)) {
                    ps.setString(1, effectiveTenant);
                    ps.setString(2, definitionKey);
                    deletedRows = ps.executeUpdate();
                }
                if (!externalTx) {
                    conn.commit();
                }
                return deletedRows == 1 ? DeleteResult.DELETED : DeleteResult.ACTIVE_EXECUTIONS_EXIST;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("受保护删除 JobDefinition 失败: " + definitionKey, e);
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

    private boolean isReferencedByAnyWorkflow(Connection conn, String tenantId, String definitionKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_WORKFLOW_DAGS_BY_TENANT_SQL)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String dagJson = rs.getString(1);
                    if (WorkflowDagValidator.extractReferencedDefinitionKeys(dagJson, jsonCodec).contains(definitionKey)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Override
    public boolean deleteByKey(String tenantId, String definitionKey) {
        return executeDelete(DELETE_BY_KEY_SQL, tenantId, definitionKey);
    }

    private boolean executeDelete(String sql, String tenantId, String definitionKey) {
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
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, tenantId);
                ps.setString(2, definitionKey);
                int rows = ps.executeUpdate();
                if (!externalTx) {
                    conn.commit();
                }
                return rows == 1;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("删除 JobDefinition 失败: " + definitionKey, e);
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
    public List<String> findDistinctTenants() {
        List<String> tenants = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_DISTINCT_TENANTS_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tenantId = rs.getString(1);
                    if (tenantId != null && !tenantId.isBlank()) {
                        tenants.add(tenantId);
                    }
                }
            }
            return tenants;
        } catch (SQLException e) {
            throw new AtengJobException("查询已存在租户列表失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<JobDefinition> findEnabledByCalendarKey(String calendarTenantId, String calendarKey) {
        if (calendarKey == null || calendarKey.isBlank()) {
            return List.of();
        }
        String effectiveTenant = (calendarTenantId == null || calendarTenantId.isBlank())
                ? TenantScope.DEFAULT_ID
                : calendarTenantId;
        List<JobDefinition> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            if (TenantScope.GLOBAL_ID.equals(effectiveTenant)) {
                try (PreparedStatement ps = conn.prepareStatement(SELECT_ENABLED_BY_GLOBAL_CALENDAR_SQL)) {
                    ps.setString(1, calendarKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            result.add(mapDefinition(rs));
                        }
                    }
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement(SELECT_ENABLED_BY_TENANT_CALENDAR_SQL)) {
                    ps.setString(1, effectiveTenant);
                    ps.setString(2, calendarKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            result.add(mapDefinition(rs));
                        }
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按排除日历查询受影响启用定义失败: " + calendarKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean updateNextFireAt(String definitionId, long expectedVersion, Long nextFireAt, long updatedAt) {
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
            try (PreparedStatement ps = conn.prepareStatement(UPDATE_NEXT_FIRE_AT_CAS_SQL)) {
                JdbcSupport.setNullableLong(ps, 1, nextFireAt);
                ps.setLong(2, updatedAt);
                ps.setString(3, definitionId);
                ps.setLong(4, expectedVersion);
                int rows = ps.executeUpdate();
                if (!externalTx) {
                    conn.commit();
                }
                return rows == 1;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("联动更新 JobDefinition next_fire_at 失败: " + definitionId, e);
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

    private static String escapeLike(String raw) {
        return raw.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private List<ExecutionEvent> cancelPreviousExecutions(Connection conn, String definitionId, long nowMs)
            throws SQLException {
        List<ExecutionEvent> events = new ArrayList<>();
        // 1. 立即取消全部非子级（STANDARD / BROADCAST_PARENT / SHARD_PARENT）活跃 PENDING 实例并记录父/独立级取消事件
        List<ActiveBrief> pendingParentsOrStandard = queryPendingNonChildByDef(conn, definitionId);
        for (ActiveBrief row : pendingParentsOrStandard) {
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_ACTIVE_SQL)) {
                ps.setString(1, row.id());
                deleted = ps.executeUpdate();
            }
            if (deleted == 1) {
                try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setLong(2, nowMs);
                    ps.setString(3, row.id());
                    ps.executeUpdate();
                }
                events.add(new ExecutionEvent(
                        ExecutionEventType.EXECUTION_CANCELLED,
                        row.id(),
                        row.tenantId(),
                        row.definitionKey(),
                        row.workerGroup(),
                        row.handlerName(),
                        row.attempt(),
                        nowMs,
                        null,
                        "CANCEL_PREVIOUS",
                        "被新一轮触发按 CANCEL_PREVIOUS 策略取消"
                ));
            }
        }

        // 2. 集合级 O(1) 批量取消全部活跃 PENDING 子执行（防万片级 SHARD_TASK 逐行删改与万条事件风暴）
        int deletedChildren;
        try (PreparedStatement ps = conn.prepareStatement(DELETE_PENDING_CHILDREN_BY_DEF_ACTIVE_SQL)) {
            ps.setString(1, definitionId);
            deletedChildren = ps.executeUpdate();
        }
        if (deletedChildren > 0) {
            try (PreparedStatement ps = conn.prepareStatement(CANCEL_PENDING_CHILDREN_BY_DEF_COLD_SQL)) {
                ps.setLong(1, nowMs);
                ps.setLong(2, nowMs);
                ps.setString(3, definitionId);
                ps.executeUpdate();
            }
        }

        // 3. 集合级 O(1) 向全部活跃 RUNNING 实例双表置位 cancel_requested=1（新实例须等前序退出槽位后方可认领）
        int markedRunning;
        try (PreparedStatement ps = conn.prepareStatement(REQUEST_CANCEL_RUNNING_BY_DEF_ACTIVE_SQL)) {
            ps.setString(1, definitionId);
            markedRunning = ps.executeUpdate();
        }
        if (markedRunning > 0) {
            try (PreparedStatement ps = conn.prepareStatement(REQUEST_CANCEL_RUNNING_BY_DEF_COLD_SQL)) {
                ps.setLong(1, nowMs);
                ps.setString(2, definitionId);
                ps.executeUpdate();
            }
        }
        return events;
    }

    private List<ActiveBrief> queryPendingNonChildByDef(Connection conn, String definitionId)
            throws SQLException {
        List<ActiveBrief> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_PENDING_NON_CHILD_BY_DEF_SQL)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ActiveBrief(
                            rs.getString("id"),
                            rs.getString("tenant_id"),
                            rs.getString("definition_key"),
                            rs.getString("worker_group"),
                            rs.getString("handler_name"),
                            rs.getInt("attempt")
                    ));
                }
            }
        }
        return rows;
    }

    private void rearmFixedDelayAfterDiscard(Connection conn,
                                             String definitionId,
                                             String tenantId,
                                             String definitionKey,
                                             String calendarKey,
                                             TriggerType triggerType,
                                             String triggerConfig,
                                             Long dispatchedNextFireAt,
                                             long updatedAt) throws SQLException {
        // FIXED_DELAY 在派发时会将 next_fire_at 置空；若因活跃 MANUAL/ONE_SHOT 或 0 节点广播导致本次 SCHEDULED 被丢弃，
        // 必须在同事务立即回填下次触发时间（叠加排除日历），避免后续再无 SCHEDULED 终态触发回填而永久停摆
        if (triggerType != TriggerType.FIXED_DELAY || dispatchedNextFireAt != null) {
            return;
        }
        ExclusionCalendarEvaluator evaluator = JdbcCalendarSupport.resolveEvaluator(
                conn, tenantId, calendarKey, jsonCodec).orElse(null);
        TriggerScheduleCalculator.ProbeResult probe = scheduleCalculator.probeNextAfterCompletion(
                triggerType, triggerConfig, updatedAt, evaluator);
        if (probe.limitExceeded()) {
            log.warn("ateng-job FIXED_DELAY 丢弃回填命中排除日历 366 天 / 1000 次探查上限，已暂停自动推进: "
                    + "tenantId={}, definitionKey={}, calendarKey={}", tenantId, definitionKey, calendarKey);
        }
        if (probe.nextFireAt() == null) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(REARM_FIXED_DELAY_AFTER_DISCARD_SQL)) {
            ps.setLong(1, probe.nextFireAt());
            ps.setLong(2, updatedAt);
            ps.setString(3, definitionId);
            ps.executeUpdate();
        }
    }

    private static long countRows(Connection conn, String sql, String definitionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static JobExecution asDiscarded(JobExecution exec,
                                            ExecutionKind executionKind,
                                            long finishedAt,
                                            String errorCode,
                                            String errorMessage) {
        return new JobExecution(
                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                JobExecutionStatus.DISCARDED, exec.scheduledAt(), null, finishedAt,
                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), null,
                false, exec.bizKey(), exec.paramsSnapshot(), null,
                errorCode, errorMessage, null, exec.traceParent(),
                exec.targetNodeId(), exec.parentExecutionId(), exec.rootExecutionId(),
                exec.createdAt(), finishedAt, executionKind
        );
    }

    private static ExecutionEvent discardedEvent(JobExecution discarded) {
        return new ExecutionEvent(
                ExecutionEventType.EXECUTION_DISCARDED,
                discarded.id(),
                discarded.tenantId(),
                discarded.definitionKey(),
                discarded.workerGroup(),
                discarded.handlerName(),
                discarded.attempt(),
                discarded.finishedAt() != null ? discarded.finishedAt() : discarded.updatedAt(),
                null,
                discarded.errorCode(),
                discarded.errorMessage()
        );
    }

    private record ActiveBrief(
            String id,
            String tenantId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            int attempt
    ) {
    }

    private static void bindDefinition(PreparedStatement ps, JobDefinition def, int clobSqlType) throws SQLException {
        int i = 1;
        ps.setString(i++, def.id());
        ps.setString(i++, def.tenantId());
        ps.setString(i++, def.definitionKey());
        ps.setString(i++, def.workerGroup());
        ps.setString(i++, def.handlerName());
        ps.setString(i++, def.displayName());
        JdbcSupport.setNullableString(ps, i++, def.description());
        ps.setString(i++, def.triggerType().name());
        JdbcSupport.setNullableClob(ps, i++, def.triggerConfig(), clobSqlType);
        JdbcSupport.setNullableClob(ps, i++, def.defaultParams(), clobSqlType);
        JdbcSupport.setNullableClob(ps, i++, def.paramsSchema(), clobSqlType);
        ps.setString(i++, def.overlappingPolicy().name());
        ps.setString(i++, def.misfirePolicy().name());
        ps.setLong(i++, def.misfireThresholdMs());
        ps.setInt(i++, def.maxConcurrency());
        ps.setInt(i++, def.maxQueueSize());
        ps.setInt(i++, def.runningCount());
        ps.setInt(i++, def.maxRetries());
        ps.setLong(i++, def.retryBackoffMs());
        ps.setInt(i++, def.failoverMaxRetries());
        ps.setLong(i++, def.timeoutMs());
        ps.setInt(i++, def.enabled() ? 1 : 0);
        JdbcSupport.setNullableLong(ps, i++, def.nextFireAt());
        JdbcSupport.setNullableLong(ps, i++, def.lastFireAt());
        ps.setInt(i++, def.consecutiveFailures());
        ps.setInt(i++, def.alertFailureThreshold());
        ps.setLong(i++, def.alertCooldownMs());
        JdbcSupport.setNullableLong(ps, i++, def.lastAlertAt());
        ps.setInt(i++, def.suppressedAlertCount());
        JdbcSupport.setNullableString(ps, i++, def.calendarKey());
        ps.setString(i++, def.source().name());
        JdbcSupport.setNullableString(ps, i++, def.updatedBy());
        ps.setLong(i++, def.version());
        ps.setLong(i++, def.createdAt());
        ps.setLong(i++, def.updatedAt());
        ps.setString(i++, def.executionMode().name());
        ps.setInt(i++, def.shardMaxConcurrency());
        ps.setInt(i++, def.shardFailFast() ? 1 : 0);
        ps.setInt(i, def.shardReduceOnPartialFailure() ? 1 : 0);
    }

    private static JobDefinition mapDefinition(ResultSet rs) throws SQLException {
        return new JobDefinition(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("definition_key"),
                rs.getString("worker_group"),
                rs.getString("handler_name"),
                rs.getString("display_name"),
                rs.getString("description"),
                TriggerType.valueOf(rs.getString("trigger_type")),
                rs.getString("trigger_config"),
                rs.getString("default_params"),
                rs.getString("params_schema"),
                OverlappingPolicy.valueOf(rs.getString("overlapping_policy")),
                MisfirePolicy.valueOf(rs.getString("misfire_policy")),
                rs.getLong("misfire_threshold_ms"),
                rs.getInt("max_concurrency"),
                rs.getInt("max_queue_size"),
                rs.getInt("running_count"),
                rs.getInt("max_retries"),
                rs.getLong("retry_backoff_ms"),
                rs.getInt("failover_max_retries"),
                rs.getLong("timeout_ms"),
                rs.getInt("enabled") == 1,
                JdbcSupport.getNullableLong(rs, "next_fire_at"),
                JdbcSupport.getNullableLong(rs, "last_fire_at"),
                rs.getInt("consecutive_failures"),
                rs.getInt("alert_failure_threshold"),
                rs.getLong("alert_cooldown_ms"),
                JdbcSupport.getNullableLong(rs, "last_alert_at"),
                rs.getInt("suppressed_alert_count"),
                rs.getString("calendar_key"),
                DefinitionSource.valueOf(rs.getString("source")),
                rs.getString("updated_by"),
                rs.getLong("version"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                JdbcSupport.parseEnumOrDefault(rs.getString("execution_mode"), ExecutionMode.class, ExecutionMode.CLUSTER),
                rs.getInt("shard_max_concurrency"),
                rs.getInt("shard_fail_fast") == 1,
                rs.getInt("shard_reduce_on_partial_failure") == 1
        );
    }
}
