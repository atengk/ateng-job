package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;

/**
 * PostgreSQL 14+ 方言实现：单语句 CTE {@code FOR UPDATE OF a SKIP LOCKED ... RETURNING} 快路径与
 * {@code ON CONFLICT DO NOTHING} 无事务污染入队。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class PostgresDialect implements SqlDialect {

    @Override
    public String name() {
        return "postgresql";
    }

    @Override
    public ClaimStrategy claimStrategy() {
        return ClaimStrategy.POSTGRES_CTE_SKIP_LOCKED;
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
    public String currentTimestampSql() {
        return "SELECT CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000 AS BIGINT)";
    }

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "23505");
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "42P07");
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "42701");
    }

    @Override
    public boolean isTransientConcurrencyFailure(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "40P01", "40001");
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
