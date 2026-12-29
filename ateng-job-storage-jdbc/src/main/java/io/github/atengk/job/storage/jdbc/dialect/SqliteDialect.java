package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;
import java.util.Locale;

/**
 * SQLite 方言实现（面向本地开发与单测：乐观锁 CAS + {@code ON CONFLICT DO NOTHING}，禁用 {@code FOR UPDATE}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class SqliteDialect implements SqlDialect {

    @Override
    public String name() {
        return "sqlite";
    }

    @Override
    public ActiveInsertConflictStrategy activeInsertConflictStrategy() {
        return ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING;
    }

    @Override
    public String limitClause() {
        return "LIMIT ?";
    }

    @Override
    public String pageClause() {
        return "LIMIT ? OFFSET ?";
    }

    @Override
    public boolean isLimitBeforeOffset() {
        return true;
    }

    @Override
    public boolean supportsSelectForUpdate() {
        return false;
    }

    @Override
    public String currentTimestampSql() {
        return "SELECT CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)";
    }

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        return SqlStateMatcher.matches(ex, sqlEx -> {
            String state = sqlEx.getSQLState();
            if ("23505".equals(state)) {
                return true;
            }
            if (sqlEx.getErrorCode() == 19 || "23000".equals(state)) {
                String msg = sqlEx.getMessage() == null ? "" : sqlEx.getMessage().toLowerCase(Locale.ROOT);
                return msg.contains("unique") || msg.contains("primary key");
            }
            return false;
        });
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return SqlStateMatcher.matches(ex, sqlEx -> {
            String msg = sqlEx.getMessage() == null ? "" : sqlEx.getMessage().toLowerCase(Locale.ROOT);
            return msg.contains("already exists");
        });
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        return SqlStateMatcher.matches(ex, sqlEx -> {
            String msg = sqlEx.getMessage() == null ? "" : sqlEx.getMessage().toLowerCase(Locale.ROOT);
            return msg.contains("duplicate column name");
        });
    }

    @Override
    public boolean isTransientConcurrencyFailure(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 5, 6);
    }

    @Override
    public String seedSchemaVersionSql(String version, String description, String checksum) {
        return "INSERT INTO ateng_job_schema_version "
                + "(version, description, checksum, installed_at, execution_ms, success)\n"
                + "VALUES ('" + SqlDialect.escapeSqlLiteral(version) + "', '"
                + SqlDialect.escapeSqlLiteral(description) + "', '"
                + SqlDialect.escapeSqlLiteral(checksum) + "', 0, 0, 1)\n"
                + "ON CONFLICT (version) DO NOTHING;";
    }
}
