package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;
import java.util.function.Predicate;

/**
 * 内部 JDBC {@link SQLException} 链（{@code getNextException()} 与 {@code getCause()}）安全匹配辅助类。
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class SqlStateMatcher {

    private static final int MAX_DEPTH = 16;

    private SqlStateMatcher() {
    }

    static boolean matches(SQLException ex, Predicate<SQLException> predicate) {
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth < MAX_DEPTH) {
            depth++;
            if (current instanceof SQLException sqlEx) {
                if (predicate.test(sqlEx)) {
                    return true;
                }
                SQLException next = sqlEx.getNextException();
                if (next != null && next != current) {
                    current = next;
                    continue;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    static boolean hasSqlState(SQLException ex, String... targetStates) {
        return matches(ex, sqlEx -> {
            String state = sqlEx.getSQLState();
            if (state == null) {
                return false;
            }
            for (String target : targetStates) {
                if (target.equals(state)) {
                    return true;
                }
            }
            return false;
        });
    }

    static boolean hasErrorCode(SQLException ex, int... targetCodes) {
        return matches(ex, sqlEx -> {
            int code = sqlEx.getErrorCode();
            for (int target : targetCodes) {
                if (target == code) {
                    return true;
                }
            }
            return false;
        });
    }
}
