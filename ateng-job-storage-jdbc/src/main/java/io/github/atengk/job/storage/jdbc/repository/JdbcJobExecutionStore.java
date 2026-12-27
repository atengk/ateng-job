package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.JobExecutionStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的热冷双表 {@link JobExecutionStore} 实现。
 *
 * <p>入队逻辑复用 {@link JdbcExecutionWriter} 严格保证“先热后冷”。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobExecutionStore implements JobExecutionStore {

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

    private static final String SELECT_COLD_BY_DEF_SQL = """
            SELECT id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                   trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                   attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                   biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                   trace_parent, target_node_id, parent_execution_id, root_execution_id,
                   created_at, updated_at
            FROM ateng_job_execution
            WHERE tenant_id = ? AND definition_key = ?
            ORDER BY created_at ASC, id ASC
            FETCH FIRST ? ROWS ONLY
            """;

    private static final String EXISTS_ACTIVE_SQL = "SELECT 1 FROM ateng_job_execution_active WHERE id = ?";

    private final ConnectionProvider connectionProvider;

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
    }

    @Override
    public String enqueue(JobExecution execution) {
        Objects.requireNonNull(execution, "execution 不能为空");
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                JdbcExecutionWriter.insertActiveAndCold(conn, execution);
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

    @Override
    public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<JobExecution> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_COLD_BY_DEF_SQL)) {
                ps.setString(1, tenantId);
                ps.setString(2, definitionKey);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapColdExecution(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按定义查询 JobExecution 列表失败: " + definitionKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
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
}
