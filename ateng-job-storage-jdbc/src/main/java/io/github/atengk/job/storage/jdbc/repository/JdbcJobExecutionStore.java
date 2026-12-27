package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.id.BizKeyHasher;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.JobExecutionStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的热冷双表 {@link JobExecutionStore} 实现。
 *
 * <p>严格遵守 ADR-0008 写入顺序：同事务内先写活跃热表 {@code ateng_job_execution_active}，
 * 确认影响行数为 {@code 1} 后再写冷表 {@code ateng_job_execution}，杜绝冷表孤儿记录。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobExecutionStore implements JobExecutionStore {

    private static final String INSERT_ACTIVE_SQL = """
            INSERT INTO ateng_job_execution_active (
                id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
                biz_key, active_biz_key_hash, target_node_id, version, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, 0, ?)
            """;

    private static final String INSERT_COLD_SQL = """
            INSERT INTO ateng_job_execution (
                id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                trace_parent, target_node_id, parent_execution_id, root_execution_id,
                created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?
            )
            """;

    private static final String SELECT_COLD_BY_ID_SQL = """
            SELECT id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                   trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                   attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                   biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                   trace_parent, target_node_id, parent_execution_id, root_execution_id,
                   created_at, updated_at
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String EXISTS_ACTIVE_SQL = "SELECT 1 FROM ateng_job_execution_active WHERE id = ?";

    private final ConnectionProvider connectionProvider;

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
    }

    @Override
    public String enqueue(JobExecution execution) {
        Objects.requireNonNull(execution, "execution 不能为空");
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                execution.tenantId(), execution.definitionKey(), execution.bizKey());

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int activeRows;
                try (PreparedStatement activePs = conn.prepareStatement(INSERT_ACTIVE_SQL)) {
                    activePs.setString(1, execution.id());
                    activePs.setString(2, execution.tenantId());
                    activePs.setString(3, execution.definitionId());
                    activePs.setString(4, execution.definitionKey());
                    activePs.setString(5, execution.workerGroup());
                    activePs.setString(6, execution.handlerName());
                    activePs.setString(7, execution.status().name());
                    activePs.setLong(8, execution.scheduledAt());
                    activePs.setInt(9, execution.attempt());
                    setNullableString(activePs, 10, execution.leaseOwner());
                    activePs.setInt(11, execution.cancelRequested() ? 1 : 0);
                    setNullableString(activePs, 12, execution.bizKey());
                    setNullableString(activePs, 13, activeBizKeyHash);
                    setNullableString(activePs, 14, execution.targetNodeId());
                    activePs.setLong(15, execution.createdAt());
                    activeRows = activePs.executeUpdate();
                }

                // 仅当活跃热表成功写入 1 行时才落冷表
                if (activeRows == 1) {
                    try (PreparedStatement coldPs = conn.prepareStatement(INSERT_COLD_SQL)) {
                        bindColdExecution(coldPs, execution);
                        coldPs.executeUpdate();
                    }
                }
                conn.commit();
                return execution.id();
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("入队 JobExecution 失败: " + execution.id(), e);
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
    public Optional<JobExecution> findById(String executionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_COLD_BY_ID_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(mapColdExecution(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 JobExecution 失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean isActive(String executionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(EXISTS_ACTIVE_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询活跃热表状态失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static void bindColdExecution(PreparedStatement ps, JobExecution exec) throws SQLException {
        int i = 1;
        ps.setString(i++, exec.id());
        ps.setString(i++, exec.tenantId());
        ps.setString(i++, exec.definitionId());
        ps.setString(i++, exec.definitionKey());
        ps.setString(i++, exec.workerGroup());
        ps.setString(i++, exec.handlerName());
        ps.setString(i++, exec.triggerSource().name());
        setNullableString(ps, i++, exec.triggeredBy());
        ps.setString(i++, exec.status().name());
        ps.setLong(i++, exec.scheduledAt());
        setNullableLong(ps, i++, exec.startedAt());
        setNullableLong(ps, i++, exec.finishedAt());
        ps.setInt(i++, exec.attempt());
        ps.setInt(i++, exec.maxRetries());
        ps.setInt(i++, exec.failoverAttempts());
        setNullableString(ps, i++, exec.leaseOwner());
        ps.setInt(i++, exec.cancelRequested() ? 1 : 0);
        setNullableString(ps, i++, exec.bizKey());
        setNullableString(ps, i++, exec.paramsSnapshot());
        setNullableString(ps, i++, exec.resultSummary());
        setNullableString(ps, i++, exec.errorCode());
        setNullableString(ps, i++, exec.errorMessage());
        setNullableString(ps, i++, exec.errorStack());
        setNullableString(ps, i++, exec.traceParent());
        setNullableString(ps, i++, exec.targetNodeId());
        setNullableString(ps, i++, exec.parentExecutionId());
        setNullableString(ps, i++, exec.rootExecutionId());
        ps.setLong(i++, exec.createdAt());
        ps.setLong(i, exec.updatedAt());
    }

    private static JobExecution mapColdExecution(ResultSet rs) throws SQLException {
        return new JobExecution(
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
                JdbcSupport.getNullableLong(rs, "started_at"),
                JdbcSupport.getNullableLong(rs, "finished_at"),
                rs.getInt("attempt"),
                rs.getInt("max_retries"),
                rs.getInt("failover_attempts"),
                rs.getString("lease_owner"),
                rs.getInt("cancel_requested") == 1,
                rs.getString("biz_key"),
                rs.getString("params_snapshot"),
                rs.getString("result_summary"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getString("error_stack"),
                rs.getString("trace_parent"),
                rs.getString("target_node_id"),
                rs.getString("parent_execution_id"),
                rs.getString("root_execution_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at")
        );
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }
}
