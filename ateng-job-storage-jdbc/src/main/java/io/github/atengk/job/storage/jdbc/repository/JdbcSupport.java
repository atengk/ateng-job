package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Types;
import java.util.Collection;
import java.util.List;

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

    public static Integer getNullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    /**
     * 安全解析数据库枚举列文本；为空或全空白时回落至指定默认值。
     *
     * @param raw          列原始文本，可为空
     * @param enumType     目标枚举类型
     * @param defaultValue 缺省回落值
     * @param <E>          枚举类型参数
     * @return 解析后的枚举常量
     */
    public static <E extends Enum<E>> E parseEnumOrDefault(String raw, Class<E> enumType, E defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return Enum.valueOf(enumType, raw.trim());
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

    public static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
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

    /**
     * 静默回滚至指定 JDBC {@link Savepoint}，用于外部事务内局部隔离失败而不污染外层事务。
     */
    public static void rollbackToSavepointQuietly(Connection conn, Savepoint sp) {
        if (conn == null || sp == null) {
            return;
        }
        try {
            conn.rollback(sp);
        } catch (SQLException ignored) {
            // 保留原始业务或数据库异常
        }
    }

    /**
     * 静默释放 JDBC {@link Savepoint}（忽略 Oracle 等不支持显式释放的方言异常）。
     */
    public static void releaseSavepointQuietly(Connection conn, Savepoint sp) {
        if (conn == null || sp == null) {
            return;
        }
        try {
            conn.releaseSavepoint(sp);
        } catch (SQLException ignored) {
            // 部分方言（如 Oracle）不支持显式释放 Savepoint，静默忽略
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

    /**
     * 按方言占位符顺序绑定分页参数 {@code limit} 与 {@code offset}。
     *
     * @param ps         预编译语句
     * @param startIndex 起始 1-based 参数位置
     * @param dialect    数据库方言
     * @param limit      单页返回上限
     * @param offset     跳过行数
     * @return 下一个可用参数位置
     * @throws SQLException 绑定失败时抛出
     */
    public static int bindPageParams(PreparedStatement ps,
                                     int startIndex,
                                     SqlDialect dialect,
                                     int limit,
                                     long offset) throws SQLException {
        return dialect.bindPageParams(ps, startIndex, limit, offset);
    }

    /**
     * 向 {@code WHERE} 子句追加参数化 {@code column IN (?, ?, ...)} 过滤片段。
     *
     * @param sql    SQL 构建器
     * @param column 列名（由内部常量传入）
     * @param values 过滤值集合
     * @param params 绑定参数列表
     */
    public static void appendInClause(StringBuilder sql,
                                      String column,
                                      Collection<String> values,
                                      List<Object> params) {
        sql.append(" AND ").append(column).append(" IN (");
        boolean first = true;
        for (String value : values) {
            if (!first) {
                sql.append(", ");
            }
            sql.append('?');
            params.add(value);
            first = false;
        }
        sql.append(')');
    }

    /**
     * 将参数列表按顺序绑定至 {@link PreparedStatement}（支持 {@link String}、{@link Integer}、{@link Long}）。
     *
     * @param ps     预编译语句
     * @param params 参数列表
     * @return 下一个可用 1-based 参数位置
     * @throws SQLException 绑定失败时抛出
     */
    public static int bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        int index = 1;
        for (Object param : params) {
            if (param instanceof String str) {
                ps.setString(index++, str);
            } else if (param instanceof Integer num) {
                ps.setInt(index++, num);
            } else if (param instanceof Long num) {
                ps.setLong(index++, num);
            } else {
                ps.setObject(index++, param);
            }
        }
        return index;
    }
}
