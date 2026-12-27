package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;

/**
 * 关系数据库方言适配器接口，隔离 SQL 语法与并发抢占策略差异。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface SqlDialect {

    /**
     * 方言标识名称。
     *
     * @return 方言名称，如 {@code h2}
     */
    String name();

    /**
     * 判断数据库异常是否表示主键或唯一约束冲突。
     *
     * @param ex SQL 异常
     * @return 唯一约束冲突时返回 {@code true}
     */
    boolean isUniqueConstraintViolation(SQLException ex);

    /**
     * 判断数据库异常是否表示表已存在（并发建表竞赛容错）。
     *
     * @param ex SQL 异常
     * @return 表已存在时返回 {@code true}
     */
    boolean isTableAlreadyExists(SQLException ex);
}
