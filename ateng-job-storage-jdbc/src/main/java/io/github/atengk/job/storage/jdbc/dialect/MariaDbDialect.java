package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;

/**
 * MariaDB 10.6+ 方言实现：短事务单表 {@code FOR UPDATE SKIP LOCKED} 快路径与 {@code INSERT IGNORE} 冲突恢复。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class MariaDbDialect implements SqlDialect {

    @Override
    public String name() {
        return "mariadb";
    }

    @Override
    public ClaimStrategy claimStrategy() {
        return ClaimStrategy.MYSQL_SKIP_LOCKED;
    }

    @Override
    public ActiveInsertConflictStrategy activeInsertConflictStrategy() {
        return ActiveInsertConflictStrategy.INSERT_IGNORE;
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
    public String currentTimestampSql() {
        return "SELECT CAST(ROUND(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000) AS SIGNED)";
    }

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 1062);
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "42S01") || SqlStateMatcher.hasErrorCode(ex, 1050);
    }

    @Override
    public boolean isIndexAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 1061) || isTableAlreadyExists(ex);
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "42S21") || SqlStateMatcher.hasErrorCode(ex, 1060);
    }

    @Override
    public boolean isTransientConcurrencyFailure(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "40001") || SqlStateMatcher.hasErrorCode(ex, 1213, 1205);
    }

    @Override
    public String seedSchemaVersionSql(String version, String description, String checksum) {
        return "INSERT IGNORE INTO ateng_job_schema_version "
                + "(version, description, checksum, installed_at, execution_ms, success)\n"
                + "VALUES ('" + SqlDialect.escapeSqlLiteral(version) + "', '"
                + SqlDialect.escapeSqlLiteral(description) + "', '"
                + SqlDialect.escapeSqlLiteral(checksum) + "', 0, 0, 1);";
    }
}
