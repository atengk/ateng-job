package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 基于标准 ANSI SQL 的低冲击小批量 {@link RetentionStore} 实现。
 *
 * <p>采用“先按批查主键（{@code FETCH FIRST ? ROWS ONLY}）、再同事务批量按主键删除且二次附加安全谓词”策略，
 * 避免大范围长锁与 Oracle 1000-IN 限制，严禁删除仍处于 {@code PENDING}/{@code RUNNING} 的活跃记录或活跃任务日志。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcRetentionStore implements RetentionStore {

    private static final String SELECT_EXPIRED_EXECUTIONS_BASE_SQL = """
            SELECT e.id
            FROM ateng_job_execution e
            WHERE e.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'DISCARDED')
              AND e.finished_at IS NOT NULL
              AND e.finished_at < ?
              AND (e.parent_execution_id IS NULL
                   OR NOT EXISTS (
                       SELECT 1 FROM ateng_job_execution_active p WHERE p.id = e.parent_execution_id
                   ))
            ORDER BY e.finished_at ASC, e.id ASC
            """;

    private static final String DELETE_EXECUTION_BY_ID_SQL = """
            DELETE FROM ateng_job_execution
            WHERE id = ?
              AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'DISCARDED')
              AND finished_at IS NOT NULL
              AND finished_at < ?
              AND (parent_execution_id IS NULL
                   OR NOT EXISTS (
                       SELECT 1 FROM ateng_job_execution_active p WHERE p.id = ateng_job_execution.parent_execution_id
                   ))
            """;

    private static final String SELECT_EXPIRED_LOGS_BASE_SQL = """
            SELECT l.execution_id, l.attempt, l.seq
            FROM ateng_job_execution_log l
            WHERE l.logged_at < ?
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a WHERE a.id = l.execution_id
              )
            ORDER BY l.logged_at ASC, l.execution_id ASC, l.attempt ASC, l.seq ASC
            """;

    private static final String DELETE_LOG_BY_PK_SQL = """
            DELETE FROM ateng_job_execution_log
            WHERE execution_id = ? AND attempt = ? AND seq = ?
              AND logged_at < ?
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active a WHERE a.id = ateng_job_execution_log.execution_id
              )
            """;

    private static final String SELECT_EXPIRED_NODES_BASE_SQL = """
            SELECT node_id
            FROM ateng_job_worker_node
            WHERE status = 'OFFLINE' AND last_heartbeat_at < ?
            ORDER BY last_heartbeat_at ASC, node_id ASC
            """;

    private static final String DELETE_NODE_BY_ID_SQL = """
            DELETE FROM ateng_job_worker_node
            WHERE node_id = ? AND status = 'OFFLINE' AND last_heartbeat_at < ?
            """;

    private static final String SELECT_OVERFLOW_REVISION_DEFS_BASE_SQL = """
            SELECT definition_id
            FROM ateng_job_definition_revision
            GROUP BY definition_id
            HAVING COUNT(*) > ?
            ORDER BY definition_id ASC
            """;

    private static final String SELECT_REVISION_CUTOFF_BASE_SQL = """
            SELECT revision_no
            FROM ateng_job_definition_revision
            WHERE definition_id = ?
            ORDER BY revision_no DESC
            """;

    private static final String SELECT_EXCESS_REVISION_IDS_BASE_SQL = """
            SELECT id
            FROM ateng_job_definition_revision
            WHERE definition_id = ? AND revision_no < ?
            ORDER BY revision_no ASC, id ASC
            """;

    private static final String DELETE_EXCESS_REVISION_BY_ID_SQL = """
            DELETE FROM ateng_job_definition_revision
            WHERE id = ? AND definition_id = ? AND revision_no < ?
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String selectExpiredExecutionsSql;
    private final String selectExpiredLogsSql;
    private final String selectExpiredNodesSql;
    private final String selectOverflowRevisionDefsSql;
    private final String selectRevisionCutoffSql;
    private final String selectExcessRevisionIdsSql;

    public JdbcRetentionStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider));
    }

    public JdbcRetentionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        SqlDialect effectiveDialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.dialect = effectiveDialect;
        this.selectExpiredExecutionsSql = effectiveDialect.applyLimit(SELECT_EXPIRED_EXECUTIONS_BASE_SQL);
        this.selectExpiredLogsSql = effectiveDialect.applyLimit(SELECT_EXPIRED_LOGS_BASE_SQL);
        this.selectExpiredNodesSql = effectiveDialect.applyLimit(SELECT_EXPIRED_NODES_BASE_SQL);
        this.selectOverflowRevisionDefsSql = effectiveDialect.applyLimit(SELECT_OVERFLOW_REVISION_DEFS_BASE_SQL);
        this.selectRevisionCutoffSql = effectiveDialect.applyPage(SELECT_REVISION_CUTOFF_BASE_SQL);
        this.selectExcessRevisionIdsSql = effectiveDialect.applyLimit(SELECT_EXCESS_REVISION_IDS_BASE_SQL);
    }

    @Override
    public int deleteExpiredTerminalExecutions(long finishedBeforeMs, int batchSize) {
        if (batchSize <= 0) {
            return 0;
        }
        return deleteSingleKeyBatch(
                selectExpiredExecutionsSql,
                DELETE_EXECUTION_BY_ID_SQL,
                finishedBeforeMs,
                batchSize,
                "清理超期终态 JobExecution 失败"
        );
    }

    @Override
    public int deleteExpiredLogs(long loggedBeforeMs, int batchSize) {
        if (batchSize <= 0) {
            return 0;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<LogPk> keys = new ArrayList<>();
                try (PreparedStatement selectPs = conn.prepareStatement(selectExpiredLogsSql)) {
                    selectPs.setLong(1, loggedBeforeMs);
                    selectPs.setInt(2, batchSize);
                    try (ResultSet rs = selectPs.executeQuery()) {
                        while (rs.next()) {
                            keys.add(new LogPk(
                                    rs.getString("execution_id"),
                                    rs.getInt("attempt"),
                                    rs.getLong("seq")
                            ));
                        }
                    }
                }
                if (keys.isEmpty()) {
                    conn.rollback();
                    return 0;
                }
                int deleted;
                try (PreparedStatement deletePs = conn.prepareStatement(DELETE_LOG_BY_PK_SQL)) {
                    for (LogPk key : keys) {
                        deletePs.setString(1, key.executionId());
                        deletePs.setInt(2, key.attempt());
                        deletePs.setLong(3, key.seq());
                        deletePs.setLong(4, loggedBeforeMs);
                        deletePs.addBatch();
                    }
                    deleted = sumBatchCounts(deletePs.executeBatch());
                }
                conn.commit();
                return deleted;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("清理超期执行日志失败", e);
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
    public int deleteExpiredOfflineWorkerNodes(long lastHeartbeatBeforeMs, int batchSize) {
        if (batchSize <= 0) {
            return 0;
        }
        return deleteSingleKeyBatch(
                selectExpiredNodesSql,
                DELETE_NODE_BY_ID_SQL,
                lastHeartbeatBeforeMs,
                batchSize,
                "清理超期离线 WorkerNode 失败"
        );
    }

    @Override
    public int deleteExcessDefinitionRevisions(int maxRevisionsPerDefinition, int batchSize) {
        if (maxRevisionsPerDefinition <= 0 || batchSize <= 0) {
            return 0;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 1. 找出版本数超出保留上限的 definition_id（纯 ANSI SQL，零窗口函数方言差异）
                List<String> overflowDefIds = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(selectOverflowRevisionDefsSql)) {
                    ps.setInt(1, maxRevisionsPerDefinition);
                    ps.setInt(2, batchSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            overflowDefIds.add(rs.getString(1));
                        }
                    }
                }
                if (overflowDefIds.isEmpty()) {
                    conn.rollback();
                    return 0;
                }

                // 2. 逐定义定位保留边界 cutoffRevisionNo，按最旧 revision_no ASC 收集不超过 batchSize 条待删主键
                List<ExcessRevisionTarget> targets = new ArrayList<>(batchSize);
                long offset = maxRevisionsPerDefinition - 1L;
                for (String definitionId : overflowDefIds) {
                    int remaining = batchSize - targets.size();
                    if (remaining <= 0) {
                        break;
                    }
                    Long cutoffRevisionNo = findRevisionRetentionCutoff(conn, definitionId, offset);
                    if (cutoffRevisionNo == null) {
                        continue;
                    }
                    try (PreparedStatement ps = conn.prepareStatement(selectExcessRevisionIdsSql)) {
                        ps.setString(1, definitionId);
                        ps.setLong(2, cutoffRevisionNo);
                        ps.setInt(3, remaining);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                targets.add(new ExcessRevisionTarget(rs.getString(1), definitionId, cutoffRevisionNo));
                            }
                        }
                    }
                }
                if (targets.isEmpty()) {
                    conn.rollback();
                    return 0;
                }

                // 3. 按主键批量删除并二次附加 revision_no < cutoff 安全谓词，彻底规避 MySQL/MariaDB 1093 与并发误删
                int deleted;
                try (PreparedStatement deletePs = conn.prepareStatement(DELETE_EXCESS_REVISION_BY_ID_SQL)) {
                    for (ExcessRevisionTarget target : targets) {
                        deletePs.setString(1, target.id());
                        deletePs.setString(2, target.definitionId());
                        deletePs.setLong(3, target.cutoffRevisionNo());
                        deletePs.addBatch();
                    }
                    deleted = sumBatchCounts(deletePs.executeBatch());
                }
                conn.commit();
                return deleted;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("裁剪超额 DefinitionRevision 失败", e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private Long findRevisionRetentionCutoff(Connection conn, String definitionId, long offset) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(selectRevisionCutoffSql)) {
            ps.setString(1, definitionId);
            JdbcSupport.bindPageParams(ps, 2, dialect, 1, offset);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private int deleteSingleKeyBatch(String selectSql,
                                     String deleteSql,
                                     long cutoffMs,
                                     int batchSize,
                                     String errorMsg) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>();
                try (PreparedStatement selectPs = conn.prepareStatement(selectSql)) {
                    selectPs.setLong(1, cutoffMs);
                    selectPs.setInt(2, batchSize);
                    try (ResultSet rs = selectPs.executeQuery()) {
                        while (rs.next()) {
                            ids.add(rs.getString(1));
                        }
                    }
                }
                if (ids.isEmpty()) {
                    conn.rollback();
                    return 0;
                }
                int deleted;
                try (PreparedStatement deletePs = conn.prepareStatement(deleteSql)) {
                    for (String id : ids) {
                        deletePs.setString(1, id);
                        deletePs.setLong(2, cutoffMs);
                        deletePs.addBatch();
                    }
                    deleted = sumBatchCounts(deletePs.executeBatch());
                }
                conn.commit();
                return deleted;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException(errorMsg, e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static int sumBatchCounts(int[] counts) {
        int total = 0;
        for (int count : counts) {
            if (count > 0) {
                total += count;
            } else if (count == Statement.SUCCESS_NO_INFO) {
                total += 1;
            }
        }
        return total;
    }

    private record LogPk(String executionId, int attempt, long seq) {
    }

    private record ExcessRevisionTarget(String id, String definitionId, long cutoffRevisionNo) {
    }
}
