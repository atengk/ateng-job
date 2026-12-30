package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRevisionDraft;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;

/**
 * JDBC 存储层内部共享的 {@code ateng_job_workflow_revision} 写入与映射辅助类。
 *
 * <p>MySQL / MariaDB 默认处于 {@code REPEATABLE READ} 隔离级别，采用当前读 {@code LIMIT 1 FOR UPDATE}
 * 穿透外部事务 MVCC 快照获取最新 {@code revision_no}；其余方言结合唯一约束有界 Savepoint 重试，
 * 确保 9 套方言并发写入下 {@code (workflow_id, revision_no)} 严格单调递增且零事务污染。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class JdbcWorkflowRevisionSupport {

    static final String SELECT_COLUMNS = """
            id, tenant_id, workflow_id, workflow_key, revision_no, action,
            rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
            """;

    private static final String SELECT_MAX_REVISION_NO_SQL = """
            SELECT COALESCE(MAX(revision_no), 0)
            FROM ateng_job_workflow_revision
            WHERE workflow_id = ?
            """;

    private static final String SELECT_LATEST_FOR_UPDATE_MYSQL_SQL = """
            SELECT revision_no
            FROM ateng_job_workflow_revision
            WHERE workflow_id = ?
            ORDER BY revision_no DESC
            LIMIT 1 FOR UPDATE
            """;

    private static final String INSERT_REVISION_SQL = """
            INSERT INTO ateng_job_workflow_revision (
                id, tenant_id, workflow_id, workflow_key, revision_no, action,
                rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final int MAX_REVISION_INSERT_ATTEMPTS = 5;

    private JdbcWorkflowRevisionSupport() {
    }

    /**
     * 在既有数据库事务连接内为指定 {@code workflowId} 分配下一个单调递增的 1-based {@code revision_no}
     * 并插入不可变修订记录。
     */
    static WorkflowRevision insertNextRevision(Connection conn,
                                               String tenantId,
                                               String workflowId,
                                               String workflowKey,
                                               WorkflowRevisionDraft draft,
                                               SqlDialect dialect) throws SQLException {
        long nextRevisionNo = queryCurrentMaxRevisionNo(conn, workflowId, dialect) + 1L;
        int clobType = dialect.clobSqlType();
        for (int attempt = 0; attempt < MAX_REVISION_INSERT_ATTEMPTS; attempt++) {
            Savepoint sp = setSavepointQuietly(conn);
            try (PreparedStatement insertPs = conn.prepareStatement(INSERT_REVISION_SQL)) {
                int i = 1;
                insertPs.setString(i++, draft.id());
                insertPs.setString(i++, tenantId);
                insertPs.setString(i++, workflowId);
                insertPs.setString(i++, workflowKey);
                insertPs.setLong(i++, nextRevisionNo);
                insertPs.setString(i++, draft.action().name());
                JdbcSupport.setNullableLong(insertPs, i++, draft.rollbackFromRevision());
                JdbcSupport.setNullableString(insertPs, i++, draft.reason());
                JdbcSupport.setNullableString(insertPs, i++, draft.operator());
                JdbcSupport.setNullableClob(insertPs, i++, draft.snapshotJson(), clobType);
                JdbcSupport.setNullableClob(insertPs, i++, draft.diffSummary(), clobType);
                insertPs.setLong(i, draft.createdAt());
                insertPs.executeUpdate();
                JdbcSupport.releaseSavepointQuietly(conn, sp);
                return draft.materialize(tenantId, workflowId, workflowKey, nextRevisionNo);
            } catch (SQLException e) {
                if (dialect.isUniqueConstraintViolation(e) && attempt + 1 < MAX_REVISION_INSERT_ATTEMPTS && sp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, sp);
                    long refreshedMax = queryCurrentMaxRevisionNo(conn, workflowId, dialect);
                    nextRevisionNo = Math.max(nextRevisionNo + 1L, refreshedMax + 1L);
                    continue;
                }
                if (sp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, sp);
                }
                throw e;
            }
        }
        throw new SQLException("连续发生 revision_no 唯一键冲突，未能分配工作流新版本号: workflowId=" + workflowId);
    }

    private static long queryCurrentMaxRevisionNo(Connection conn, String workflowId, SqlDialect dialect)
            throws SQLException {
        if (usesMySqlCurrentRead(dialect)) {
            try (PreparedStatement ps = conn.prepareStatement(SELECT_LATEST_FOR_UPDATE_MYSQL_SQL)) {
                ps.setString(1, workflowId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        }
        try (PreparedStatement maxPs = conn.prepareStatement(SELECT_MAX_REVISION_NO_SQL)) {
            maxPs.setString(1, workflowId);
            try (ResultSet rs = maxPs.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static boolean usesMySqlCurrentRead(SqlDialect dialect) {
        String name = dialect.name();
        return "mysql".equals(name) || "mariadb".equals(name);
    }

    private static Savepoint setSavepointQuietly(Connection conn) {
        try {
            return conn.setSavepoint();
        } catch (SQLException ignored) {
            return null;
        }
    }

    static WorkflowRevision mapRevision(ResultSet rs) throws SQLException {
        return new WorkflowRevision(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("workflow_id"),
                rs.getString("workflow_key"),
                rs.getLong("revision_no"),
                WorkflowRevisionAction.valueOf(rs.getString("action")),
                JdbcSupport.getNullableLong(rs, "rollback_from_revision"),
                rs.getString("reason"),
                rs.getString("operator"),
                rs.getString("snapshot_json"),
                rs.getString("diff_summary"),
                rs.getLong("created_at")
        );
    }
}
