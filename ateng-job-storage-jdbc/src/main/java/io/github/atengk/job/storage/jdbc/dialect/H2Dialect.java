package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;

/**
 * H2 内存与嵌入式数据库方言实现（走标准 ANSI SQL + 乐观锁 CAS 路径）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class H2Dialect implements SqlDialect {

    @Override
    public String name() {
        return "h2";
    }

    @Override
    public String currentTimestampSql() {
        return "SELECT CURRENT_TIMESTAMP(3)";
    }

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        SQLException current = ex;
        while (current != null) {
            if ("23505".equals(current.getSQLState()) || current.getErrorCode() == 23505) {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        SQLException current = ex;
        while (current != null) {
            if ("42S01".equals(current.getSQLState()) || current.getErrorCode() == 42101) {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "42S21") || SqlStateMatcher.hasErrorCode(ex, 42121);
    }
}
