package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;

/**
 * 人大金仓 KingbaseES 方言实现（标准 ANSI SQL + 乐观锁 CAS 降级路径 + JDBC {@code Savepoint} 冲突恢复）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class KingbaseDialect implements SqlDialect {

    @Override
    public String name() {
        return "kingbase";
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
        return "SELECT CURRENT_TIMESTAMP(3)";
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
}
