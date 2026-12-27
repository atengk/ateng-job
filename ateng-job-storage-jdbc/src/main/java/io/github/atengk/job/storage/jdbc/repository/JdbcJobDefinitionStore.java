package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.AdvanceScheduleResult;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的 {@link JobDefinitionStore} 实现，严格守护 DB-Wins 首次建档语义。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobDefinitionStore implements JobDefinitionStore {

    private static final String INSERT_SQL = """
            INSERT INTO ateng_job_definition (
                id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                trigger_type, trigger_config, default_params, params_schema,
                overlapping_policy, misfire_policy, misfire_threshold_ms,
                max_concurrency, max_queue_size, running_count,
                max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                enabled, next_fire_at, last_fire_at,
                consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                calendar_key, source, updated_by, version, created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?
            )
            """;

    private static final String SELECT_BY_KEY_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                   trigger_type, trigger_config, default_params, params_schema,
                   overlapping_policy, misfire_policy, misfire_threshold_ms,
                   max_concurrency, max_queue_size, running_count,
                   max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                   enabled, next_fire_at, last_fire_at,
                   consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                   calendar_key, source, updated_by, version, created_at, updated_at
            FROM ateng_job_definition
            WHERE tenant_id = ? AND definition_key = ?
            """;

    private static final String SELECT_ALL_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                   trigger_type, trigger_config, default_params, params_schema,
                   overlapping_policy, misfire_policy, misfire_threshold_ms,
                   max_concurrency, max_queue_size, running_count,
                   max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                   enabled, next_fire_at, last_fire_at,
                   consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                   calendar_key, source, updated_by, version, created_at, updated_at
            FROM ateng_job_definition
            ORDER BY tenant_id ASC, definition_key ASC
            """;

    private static final String SELECT_ALL_BY_TENANT_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                   trigger_type, trigger_config, default_params, params_schema,
                   overlapping_policy, misfire_policy, misfire_threshold_ms,
                   max_concurrency, max_queue_size, running_count,
                   max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                   enabled, next_fire_at, last_fire_at,
                   consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                   calendar_key, source, updated_by, version, created_at, updated_at
            FROM ateng_job_definition
            WHERE tenant_id = ?
            ORDER BY definition_key ASC
            """;

    private static final String SELECT_DUE_BASE_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                   trigger_type, trigger_config, default_params, params_schema,
                   overlapping_policy, misfire_policy, misfire_threshold_ms,
                   max_concurrency, max_queue_size, running_count,
                   max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                   enabled, next_fire_at, last_fire_at,
                   consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                   calendar_key, source, updated_by, version, created_at, updated_at
            FROM ateng_job_definition
            WHERE enabled = 1 AND next_fire_at IS NOT NULL AND next_fire_at <= ?
            ORDER BY next_fire_at ASC, id ASC
            """;

    private static final String ADVANCE_SCHEDULE_CAS_SQL = """
            UPDATE ateng_job_definition
            SET next_fire_at = ?, last_fire_at = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND version = ? AND enabled = 1
            """;

    private static final String SELECT_POLICY_SQL = """
            SELECT overlapping_policy, max_queue_size, trigger_type, trigger_config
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

    private static final String COUNT_PENDING_BY_DEF_SQL = """
            SELECT COUNT(*) FROM ateng_job_execution_active WHERE definition_id = ? AND status = 'PENDING'
            """;

    private static final String SELECT_ACTIVE_BY_DEF_AND_STATUS_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, attempt
            FROM ateng_job_execution_active
            WHERE definition_id = ? AND status = ?
            """;

    private static final String DELETE_PENDING_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_PENDING_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String REQUEST_CANCEL_RUNNING_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String REQUEST_CANCEL_RUNNING_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String selectDueSql;
    private final TriggerScheduleCalculator scheduleCalculator;

    public JdbcJobDefinitionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect, new DefaultJobJsonCodec());
    }

    public JdbcJobDefinitionStore(ConnectionProvider connectionProvider, SqlDialect dialect, JobJsonCodec jsonCodec) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.selectDueSql = SELECT_DUE_BASE_SQL + dialect.limitClause();
        this.scheduleCalculator = new TriggerScheduleCalculator(
                Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空"));
    }

    @Override
    public boolean insertIfAbsent(JobDefinition definition) {
        Objects.requireNonNull(definition, "definition 不能为空");
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                bindDefinition(ps, definition, dialect.clobSqlType());
                ps.executeUpdate();
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                if (dialect.isUniqueConstraintViolation(e)) {
                    // DB-Wins：已存在定义绝不被启动期代码元数据覆盖
                    return false;
                }
                throw new AtengJobException("插入 JobDefinition 失败: " + definition.definitionKey(), e);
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
        try {
            conn = connectionProvider.getConnection();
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

                // 2. 同事务读取 DB-Wins 最新策略、队列上限与触发配置
                OverlappingPolicy policy = definition.overlappingPolicy();
                int maxQueueSize = definition.maxQueueSize();
                TriggerType triggerType = definition.triggerType();
                String triggerConfig = definition.triggerConfig();
                try (PreparedStatement ps = conn.prepareStatement(SELECT_POLICY_SQL)) {
                    ps.setString(1, definition.id());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            policy = OverlappingPolicy.valueOf(rs.getString("overlapping_policy"));
                            maxQueueSize = rs.getInt("max_queue_size");
                            triggerType = TriggerType.valueOf(rs.getString("trigger_type"));
                            triggerConfig = rs.getString("trigger_config");
                        }
                    }
                }

                // 3. 按 OverlappingPolicy 裁决：丢弃仅写冷表且绝不告警
                if (policy == OverlappingPolicy.SKIP) {
                    if (countRows(conn, COUNT_ACTIVE_BY_DEF_SQL, definition.id()) > 0) {
                        JobExecution discarded = asDiscarded(
                                executionToDispatch, updatedAt, "OVERLAP_SKIPPED", "前序实例仍活跃，按 SKIP 策略丢弃");
                        JdbcExecutionWriter.insertColdOnly(conn, discarded, dialect);
                        rearmFixedDelayAfterDiscard(conn, definition.id(), triggerType, triggerConfig, nextFireAt, updatedAt);
                        conn.commit();
                        return AdvanceScheduleResult.discarded(discardedEvent(discarded));
                    }
                    JdbcExecutionWriter.insertActiveAndCold(conn, executionToDispatch, dialect);
                    conn.commit();
                    return AdvanceScheduleResult.dispatched(List.of());
                }

                if (policy == OverlappingPolicy.QUEUE) {
                    if (maxQueueSize > 0
                            && countRows(conn, COUNT_PENDING_BY_DEF_SQL, definition.id()) >= maxQueueSize) {
                        JobExecution discarded = asDiscarded(
                                executionToDispatch,
                                updatedAt,
                                "QUEUE_FULL",
                                "待执行队列已达上限 " + maxQueueSize + "，按 QUEUE 策略丢弃");
                        JdbcExecutionWriter.insertColdOnly(conn, discarded, dialect);
                        rearmFixedDelayAfterDiscard(conn, definition.id(), triggerType, triggerConfig, nextFireAt, updatedAt);
                        conn.commit();
                        return AdvanceScheduleResult.discarded(discardedEvent(discarded));
                    }
                    JdbcExecutionWriter.insertActiveAndCold(conn, executionToDispatch, dialect);
                    conn.commit();
                    return AdvanceScheduleResult.dispatched(List.of());
                }

                if (policy == OverlappingPolicy.CANCEL_PREVIOUS) {
                    List<ExecutionEvent> events = cancelPreviousExecutions(conn, definition.id(), updatedAt);
                    JdbcExecutionWriter.insertActiveAndCold(conn, executionToDispatch, dialect);
                    conn.commit();
                    return AdvanceScheduleResult.dispatched(events);
                }

                // CONCURRENT：直接入热冷双表，由认领阶段原子 running_count 配额控制并发
                JdbcExecutionWriter.insertActiveAndCold(conn, executionToDispatch, dialect);
                conn.commit();
                return AdvanceScheduleResult.dispatched(List.of());
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("按重叠策略推进 JobDefinition 失败: " + definition.id(), e);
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

    private List<ExecutionEvent> cancelPreviousExecutions(Connection conn, String definitionId, long nowMs)
            throws SQLException {
        List<ExecutionEvent> events = new ArrayList<>();
        // 1. 立即取消全部活跃 PENDING 实例（删热表 + 冷表置 CANCELLED）
        List<ActiveBrief> pendingRows = queryActiveByStatus(conn, definitionId, JobExecutionStatus.PENDING);
        for (ActiveBrief row : pendingRows) {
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

        // 2. 向全部活跃 RUNNING 实例双表置位 cancel_requested=1（新实例须等前序退出槽位后方可认领）
        List<ActiveBrief> runningRows = queryActiveByStatus(conn, definitionId, JobExecutionStatus.RUNNING);
        for (ActiveBrief row : runningRows) {
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(REQUEST_CANCEL_RUNNING_ACTIVE_SQL)) {
                ps.setString(1, row.id());
                updated = ps.executeUpdate();
            }
            if (updated == 1) {
                try (PreparedStatement ps = conn.prepareStatement(REQUEST_CANCEL_RUNNING_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setString(2, row.id());
                    ps.executeUpdate();
                }
            }
        }
        return events;
    }

    private List<ActiveBrief> queryActiveByStatus(Connection conn, String definitionId, JobExecutionStatus status)
            throws SQLException {
        List<ActiveBrief> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_BY_DEF_AND_STATUS_SQL)) {
            ps.setString(1, definitionId);
            ps.setString(2, status.name());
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
                                             TriggerType triggerType,
                                             String triggerConfig,
                                             Long dispatchedNextFireAt,
                                             long updatedAt) throws SQLException {
        // FIXED_DELAY 在派发时会将 next_fire_at 置空；若因活跃 MANUAL/ONE_SHOT 导致本次 SCHEDULED 被丢弃，
        // 必须在同事务立即回填下次触发时间，避免后续再无 SCHEDULED 终态触发回填而永久停摆
        if (triggerType != TriggerType.FIXED_DELAY || dispatchedNextFireAt != null) {
            return;
        }
        Long recomputed = scheduleCalculator.computeNextAfterCompletion(triggerType, triggerConfig, updatedAt);
        if (recomputed == null) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(REARM_FIXED_DELAY_AFTER_DISCARD_SQL)) {
            ps.setLong(1, recomputed);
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

    private static JobExecution asDiscarded(JobExecution exec, long finishedAt, String errorCode, String errorMessage) {
        return new JobExecution(
                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                JobExecutionStatus.DISCARDED, exec.scheduledAt(), null, finishedAt,
                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), null,
                false, exec.bizKey(), exec.paramsSnapshot(), null,
                errorCode, errorMessage, null, exec.traceParent(),
                exec.targetNodeId(), exec.parentExecutionId(), exec.rootExecutionId(),
                exec.createdAt(), finishedAt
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
        ps.setLong(i, def.updatedAt());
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
                rs.getLong("updated_at")
        );
    }
}
