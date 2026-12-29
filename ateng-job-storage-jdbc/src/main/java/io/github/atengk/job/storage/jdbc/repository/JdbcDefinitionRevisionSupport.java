package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;

/**
 * JDBC 存储层内部共享的 {@code ateng_job_definition_revision} 写入与映射辅助类。
 *
 * <p>MySQL / MariaDB 默认处于 {@code REPEATABLE READ} 隔离级别，使用当前读 {@code LIMIT 1 FOR UPDATE}
 * 穿透外部事务 MVCC 快照获取最新 {@code revision_no}；其余方言结合唯一约束有界 Savepoint 重试，
 * 确保 9 套方言并发写入下 {@code (definition_id, revision_no)} 严格单调递增且零事务污染。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class JdbcDefinitionRevisionSupport {

    static final String SELECT_COLUMNS = """
            id, tenant_id, definition_id, definition_key, revision_no, action,
            rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
            """;

    private static final String SELECT_MAX_REVISION_NO_SQL = """
            SELECT COALESCE(MAX(revision_no), 0)
            FROM ateng_job_definition_revision
            WHERE definition_id = ?
            """;

    private static final String SELECT_LATEST_FOR_UPDATE_MYSQL_SQL = """
            SELECT revision_no
            FROM ateng_job_definition_revision
            WHERE definition_id = ?
            ORDER BY revision_no DESC
            LIMIT 1 FOR UPDATE
            """;

    private static final String INSERT_REVISION_SQL = """
            INSERT INTO ateng_job_definition_revision (
                id, tenant_id, definition_id, definition_key, revision_no, action,
                rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final int MAX_REVISION_INSERT_ATTEMPTS = 5;

    private JdbcDefinitionRevisionSupport() {
    }

    /**
     * 在既有数据库事务连接内为指定 {@code definitionId} 分配下一个单调递增的 1-based {@code revision_no}
     * 并插入不可变修订记录。
     */
    static DefinitionRevision insertNextRevision(Connection conn,
                                                 String tenantId,
                                                 String definitionId,
                                                 String definitionKey,
                                                 DefinitionRevisionDraft draft,
                                                 SqlDialect dialect) throws SQLException {
        long nextRevisionNo = queryCurrentMaxRevisionNo(conn, definitionId, dialect) + 1L;
        int clobType = dialect.clobSqlType();
        for (int attempt = 0; attempt < MAX_REVISION_INSERT_ATTEMPTS; attempt++) {
            // 使用 Savepoint 隔离单次唯一键冲突重试，避免 PostgreSQL/KingbaseES 事务中止（25P02）
            Savepoint sp = setSavepointQuietly(conn);
            try (PreparedStatement insertPs = conn.prepareStatement(INSERT_REVISION_SQL)) {
                int i = 1;
                insertPs.setString(i++, draft.id());
                insertPs.setString(i++, tenantId);
                insertPs.setString(i++, definitionId);
                insertPs.setString(i++, definitionKey);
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
                return draft.materialize(tenantId, definitionId, definitionKey, nextRevisionNo);
            } catch (SQLException e) {
                if (dialect.isUniqueConstraintViolation(e) && attempt + 1 < MAX_REVISION_INSERT_ATTEMPTS && sp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, sp);
                    long refreshedMax = queryCurrentMaxRevisionNo(conn, definitionId, dialect);
                    nextRevisionNo = Math.max(nextRevisionNo + 1L, refreshedMax + 1L);
                    continue;
                }
                if (sp != null) {
                    JdbcSupport.rollbackToSavepointQuietly(conn, sp);
                }
                throw e;
            }
        }
        throw new SQLException("连续发生 revision_no 唯一键冲突，未能分配新版本号: definitionId=" + definitionId);
    }

    private static long queryCurrentMaxRevisionNo(Connection conn, String definitionId, SqlDialect dialect)
            throws SQLException {
        // MySQL / MariaDB 在默认 REPEATABLE READ 下用 LIMIT 1 FOR UPDATE 当前读穿透外部事务 MVCC 快照
        if (usesMySqlCurrentRead(dialect)) {
            try (PreparedStatement ps = conn.prepareStatement(SELECT_LATEST_FOR_UPDATE_MYSQL_SQL)) {
                ps.setString(1, definitionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        }
        try (PreparedStatement maxPs = conn.prepareStatement(SELECT_MAX_REVISION_NO_SQL)) {
            maxPs.setString(1, definitionId);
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

    static DefinitionRevision mapRevision(ResultSet rs) throws SQLException {
        return new DefinitionRevision(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("definition_id"),
                rs.getString("definition_key"),
                rs.getLong("revision_no"),
                DefinitionRevisionAction.valueOf(rs.getString("action")),
                JdbcSupport.getNullableLong(rs, "rollback_from_revision"),
                rs.getString("reason"),
                rs.getString("operator"),
                rs.getString("snapshot_json"),
                rs.getString("diff_summary"),
                rs.getLong("created_at")
        );
    }
}
