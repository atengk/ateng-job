package io.github.atengk.job.storage.jdbc.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/**
 * JDBC 存储层内部共享的事务恢复、可空参数绑定与列读取辅助方法。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcSupport {

    private JdbcSupport() {
    }

    public static Long getNullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    public static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    /**
     * 按方言大文本类型码安全绑定可空 CLOB/TEXT 列（避免 PostgreSQL {@code oid} 报错与 Oracle {@code ORA-00932}）。
     *
     * @param ps          预编译语句
     * @param index       1-based 参数位置
     * @param value       文本值，可为空
     * @param clobSqlType 方言 {@code clobSqlType()} 返回的 JDBC 类型码
     * @throws SQLException 绑定失败时抛出
     */
    public static void setNullableClob(PreparedStatement ps, int index, String value, int clobSqlType)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, clobSqlType);
        } else {
            ps.setString(index, value);
        }
    }

    public static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    public static void rollbackQuietly(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // 保留原始业务或数据库异常
        }
    }

    public static void restoreAutoCommit(Connection conn, boolean autoCommit) {
        if (conn == null) {
            return;
        }
        try {
            if (conn.getAutoCommit() != autoCommit) {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException ignored) {
            // 连接已不可用时不再覆盖主流程异常
        }
    }
}
