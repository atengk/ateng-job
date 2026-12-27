package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.JobLogStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 基于 {@code ateng_job_execution_log} 裁剪日志表的默认 {@link JobLogStore} 实现。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobLogStore implements JobLogStore {

    private static final String INSERT_LOG_SQL = """
            INSERT INTO ateng_job_execution_log (
                execution_id, attempt, seq, tenant_id, level, logged_at, message
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String QUERY_LOGS_SQL = """
            SELECT execution_id, attempt, seq, tenant_id, level, logged_at, message
            FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ? AND seq > ?
            ORDER BY seq ASC
            FETCH FIRST ? ROWS ONLY
            """;

    private final ConnectionProvider connectionProvider;

    public JdbcJobLogStore(ConnectionProvider connectionProvider) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
    }

    @Override
    public void appendBatch(List<ExecutionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(INSERT_LOG_SQL)) {
                for (ExecutionLogEntry entry : entries) {
                    ps.setString(1, entry.executionId());
                    ps.setInt(2, entry.attempt());
                    ps.setLong(3, entry.seq());
                    ps.setString(4, entry.tenantId());
                    ps.setString(5, entry.level().name());
                    ps.setLong(6, entry.loggedAt());
                    ps.setString(7, entry.message());
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("批量写入执行日志失败", e);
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
    public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<ExecutionLogEntry> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(QUERY_LOGS_SQL)) {
                ps.setString(1, executionId);
                ps.setInt(2, attempt);
                ps.setLong(3, afterSeq);
                ps.setInt(4, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new ExecutionLogEntry(
                                rs.getString("execution_id"),
                                rs.getInt("attempt"),
                                rs.getLong("seq"),
                                rs.getString("tenant_id"),
                                LogLevel.valueOf(rs.getString("level")),
                                rs.getLong("logged_at"),
                                rs.getString("message")
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询执行日志失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }
}
