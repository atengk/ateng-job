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

    /**
     * 返回查询数据库服务端当前 UTC 时间的 SQL 语句。
     *
     * @return 返回单行单列时间戳或纪元毫秒数的 SQL
     */
    default String currentTimestampSql() {
        return "SELECT CURRENT_TIMESTAMP";
    }

    /**
     * 返回热表活跃 {@code bizKey} 插入冲突时使用的无事务污染恢复策略。
     *
     * <p>默认使用标准 JDBC {@link ActiveInsertConflictStrategy#SAVEPOINT}（适配 H2 / Oracle / 达梦 DM8 / 人大金仓等）。</p>
     *
     * @return 冲突恢复策略
     */
    default ActiveInsertConflictStrategy activeInsertConflictStrategy() {
        return ActiveInsertConflictStrategy.SAVEPOINT;
    }

    /**
     * 活跃热表 {@code active_biz_key_hash} 唯一冲突恢复策略。
     */
    enum ActiveInsertConflictStrategy {
        /**
         * 通过 JDBC {@code Savepoint} 局部回滚唯一键冲突，避免中止调用方外层事务。
         */
        SAVEPOINT,
        /**
         * 预留给 PostgreSQL / SQLite 的 {@code ON CONFLICT DO NOTHING} 快路径。
         */
        ON_CONFLICT_DO_NOTHING,
        /**
         * 预留给 MySQL / MariaDB 的 {@code INSERT IGNORE} 快路径。
         */
        INSERT_IGNORE
    }
}
