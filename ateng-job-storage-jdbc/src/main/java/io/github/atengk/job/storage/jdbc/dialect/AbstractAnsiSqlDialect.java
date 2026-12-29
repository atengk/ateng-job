package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;
import java.util.function.Predicate;

/**
 * 面向自定义数据库方言开发者的 ANSI SQL 抽象基类。
 *
 * <p>默认采用标准 ANSI SQL + 乐观锁 {@code version} CAS 认领、JDBC {@code Savepoint} 冲突恢复、
 * 标准 {@code FETCH FIRST ? ROWS ONLY} / {@code OFFSET ? ROWS FETCH NEXT ? ROWS ONLY} 分页，
 * 以及常见标准 SQLState 异常分类（{@code 23505}/{@code 23000} 唯一约束冲突、{@code 42S01}/{@code 42P07}/{@code X0Y32}
 * 对象已存在、{@code 40001}/{@code 40P01} 并发序列化/死锁冲突），开发者通常仅需覆盖少量差异方法即可完成新库适配。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public abstract class AbstractAnsiSqlDialect implements SqlDialect {

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        // 精确匹配唯一/主键冲突 SQLState，避免误把 23502(NOT NULL) 或 23503(外键) 归为唯一键冲突
        return hasSqlState(ex, "23505", "23000");
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return hasSqlState(ex, "42S01", "42P07", "X0Y32");
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        return hasSqlState(ex, "42S21", "42701") || hasErrorCode(ex, 42121);
    }

    @Override
    public boolean isTransientConcurrencyFailure(SQLException ex) {
        return hasSqlState(ex, "40001", "40P01");
    }

    /**
     * 在异常链（{@code getNextException()} 与 {@code getCause()}）中匹配指定 SQLState。
     *
     * @param ex           SQL 异常
     * @param targetStates 目标 SQLState 集合
     * @return 命中任意状态码返回 {@code true}
     */
    protected static boolean hasSqlState(SQLException ex, String... targetStates) {
        return SqlStateMatcher.hasSqlState(ex, targetStates);
    }

    /**
     * 在异常链中匹配指定数据库厂商错误码。
     *
     * @param ex          SQL 异常
     * @param targetCodes 目标错误码集合
     * @return 命中任意错误码返回 {@code true}
     */
    protected static boolean hasErrorCode(SQLException ex, int... targetCodes) {
        return SqlStateMatcher.hasErrorCode(ex, targetCodes);
    }

    /**
     * 在异常链中执行自定义断言匹配。
     *
     * @param ex        SQL 异常
     * @param predicate 匹配谓词
     * @return 任意异常节点满足条件返回 {@code true}
     */
    protected static boolean matchesException(SQLException ex, Predicate<SQLException> predicate) {
        return SqlStateMatcher.matches(ex, predicate);
    }
}
