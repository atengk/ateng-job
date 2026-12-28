package io.github.atengk.job.storage.jdbc.dialect;

/**
 * 显式可选的通用 ANSI SQL 方言（名称 {@code ansi}），作为未内置标准关系数据库的零代码应急兜底方言。
 *
 * <p>仅在显式配置 {@code ateng.job.storage.dialect=ansi}（或调用 {@code DialectDetector.forName("ansi")}）时启用，
 * 不会在 {@code auto} 模式下静默猜选；默认采用 ANSI 乐观锁 CAS 认领、JDBC {@code Savepoint} 冲突恢复与
 * 标准 ANSI 分页语法，可配合 {@code auto-migrate=false} 与 {@code SchemaDdlExporter --dialect ansi} 交付 DBA 建表。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class AnsiSqlDialect extends AbstractAnsiSqlDialect {

    public static final String NAME = "ansi";

    @Override
    public String name() {
        return NAME;
    }
}
