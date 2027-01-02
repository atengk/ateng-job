package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Optional;

/**
 * 关系数据库方言适配器接口，隔离 DDL 类型、分页语法、并发抢占策略与异常码差异。
 *
 * <p>双阶梯兼容策略：</p>
 * <ol>
 *   <li>快路径：PostgreSQL 14+ 走单语句 CTE {@code FOR UPDATE OF a SKIP LOCKED ... RETURNING}，
 *       MySQL 8.0+ / MariaDB 10.6+ 走短事务单表 {@code FOR UPDATE SKIP LOCKED}；</li>
 *   <li>降级路径：达梦 DM8 / 人大金仓 KingbaseES / Oracle / SQLite / H2 走标准 ANSI SQL + 乐观锁 {@code version} CAS。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface SqlDialect {

    /**
     * 默认 ANSI {@code ateng_job_schema_version} 建表语句（适用于 PG / MySQL / MariaDB / DM8 / KingbaseES / H2 / SQLite）。
     */
    String DEFAULT_SCHEMA_VERSION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS ateng_job_schema_version (
                version      VARCHAR(32)  NOT NULL,
                description  VARCHAR(255) NOT NULL,
                checksum     VARCHAR(64)  NOT NULL,
                installed_at BIGINT       NOT NULL,
                execution_ms BIGINT       NOT NULL,
                success      SMALLINT     NOT NULL,
                PRIMARY KEY (version)
            )
            """;

    /**
     * 方言规范标识名称。
     *
     * @return 方言名称，如 {@code postgresql} / {@code mysql} / {@code mariadb} / {@code dm8} /
     * {@code kingbase} / {@code oracle} / {@code h2} / {@code sqlite}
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
     * 判断数据库异常是否表示索引已存在（重复执行建索引 DDL 容错）。
     *
     * @param ex SQL 异常
     * @return 索引已存在时返回 {@code true}
     */
    default boolean isIndexAlreadyExists(SQLException ex) {
        return isTableAlreadyExists(ex);
    }

    /**
     * 判断数据库异常是否表示列已存在（增量 {@code ALTER TABLE ... ADD COLUMN} 重复执行容错）。
     *
     * @param ex SQL 异常
     * @return 列已存在时返回 {@code true}
     */
    default boolean isColumnAlreadyExists(SQLException ex) {
        return false;
    }

    /**
     * 判断数据库异常是否属于瞬时并发锁冲突或死锁（可安全回滚并短暂重试）。
     *
     * @param ex SQL 异常
     * @return 瞬时并发冲突时返回 {@code true}
     */
    default boolean isTransientConcurrencyFailure(SQLException ex) {
        return false;
    }

    /**
     * 返回查询数据库服务端当前 UTC 时间的 SQL 语句。
     *
     * @return 返回单行单列纪元毫秒数或 UTC 时间戳的 SQL
     */
    default String currentTimestampSql() {
        return "SELECT CURRENT_TIMESTAMP";
    }

    /**
     * 返回执行实例认领策略（双阶梯快路径 vs ANSI 乐观锁 CAS）。
     *
     * @return 认领策略
     */
    default ClaimStrategy claimStrategy() {
        return ClaimStrategy.OPTIMISTIC_CAS;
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
     * 返回单占位符行上限子句（如 {@code LIMIT ?} 或 {@code FETCH FIRST ? ROWS ONLY}）。
     *
     * @return 分页限制 SQL 片段
     */
    default String limitClause() {
        return "FETCH FIRST ? ROWS ONLY";
    }

    /**
     * 返回双占位符标准分页子句（用于 {@code LIMIT ? OFFSET ?} 或 ANSI {@code OFFSET ? ROWS FETCH NEXT ? ROWS ONLY}）。
     *
     * @return 分页 SQL 片段
     */
    default String pageClause() {
        return "OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";
    }

    /**
     * 指示 {@link #pageClause()} 的占位符绑定顺序是否为 {@code (limit, offset)}。
     *
     * @return {@code LIMIT ? OFFSET ?} 方言返回 {@code true}；ANSI {@code OFFSET ? ROWS FETCH NEXT ? ROWS ONLY} 返回 {@code false}
     */
    default boolean isLimitBeforeOffset() {
        return false;
    }

    /**
     * 将单占位符行上限语法应用到基础查询 SQL 上。
     *
     * <p>默认在基础查询末尾拼接 {@link #limitClause()}；不支持尾部限流语法的旧版数据库
     * （如 Oracle 11g {@code ROWNUM} 或旧版 SQL Server）可覆写此方法重写整段包装 SQL。</p>
     *
     * @param baseSql 已包含 {@code ORDER BY} 的基础查询 SQL
     * @return 带单个行上限占位符 {@code ?} 的完整 SQL
     */
    default String applyLimit(String baseSql) {
        return baseSql.stripTrailing() + " " + limitClause();
    }

    /**
     * 将双占位符标准分页语法应用到基础查询 SQL 上（参数绑定委托给 {@link #bindPageParams}）。
     *
     * <p>默认在基础查询末尾拼接 {@link #pageClause()}；不支持尾部分页语法的数据库（如 Oracle 11g {@code ROWNUM}）
     * 可联合覆写本方法与 {@link #bindPageParams} 完成任意分页形态适配。</p>
     *
     * @param baseSql 已包含 {@code ORDER BY} 的基础查询 SQL
     * @return 带分页占位符 {@code ?} 的完整 SQL
     */
    default String applyPage(String baseSql) {
        return baseSql.stripTrailing() + " " + pageClause();
    }

    /**
     * 绑定 {@link #applyPage(String)} 所需的分页参数（缺省按 {@link #isLimitBeforeOffset()} 绑定
     * {@code (limit, offset)} 或 {@code (offset, limit)}）。
     *
     * <p>需使用上下界行号（如 {@code ROWNUM <= offset + limit} 与 {@code rn > offset}）的旧版数据库
     * 可覆写此方法自定义参数绑定顺序与计算值。</p>
     *
     * @param ps         预编译语句
     * @param startIndex 起始 1-based 参数位置
     * @param limit      单页返回上限
     * @param offset     跳过行数
     * @return 下一个可用 1-based 参数位置
     * @throws SQLException 参数绑定失败时抛出
     */
    default int bindPageParams(PreparedStatement ps, int startIndex, int limit, long offset) throws SQLException {
        if (isLimitBeforeOffset()) {
            ps.setInt(startIndex, limit);
            ps.setLong(startIndex + 1, offset);
        } else {
            ps.setLong(startIndex, offset);
            ps.setInt(startIndex + 1, limit);
        }
        return startIndex + 2;
    }

    /**
     * 当前数据库是否支持标准行锁 {@code SELECT ... FOR UPDATE}。
     *
     * @return 支持返回 {@code true}；SQLite 等库级锁数据库返回 {@code false}
     */
    default boolean supportsSelectForUpdate() {
        return true;
    }

    /**
     * 绑定大文本快照列（如 {@code default_params} / {@code error_stack} / {@code message}）时使用的 JDBC 类型码。
     *
     * <p>Oracle / DM8 返回 {@link Types#CLOB}；PostgreSQL / MySQL / MariaDB / SQLite / H2 / KingbaseES
     * 返回 {@link Types#VARCHAR} 以规避 PG {@code oid} 误判。</p>
     *
     * @return JDBC {@link Types} 常量
     */
    default int clobSqlType() {
        return Types.VARCHAR;
    }

    /**
     * 返回指定迁移版本号对应的方言专属 DDL 类路径资源位置。
     *
     * @param version 迁移版本号，如 {@code V001}
     * @return 类路径资源路径
     */
    default String ddlResourcePath(String version) {
        String suffix = switch (version) {
            case "V001" -> "__init_ateng_job_schema.sql";
            case "V002" -> "__m2_governance_and_broadcast.sql";
            case "V003" -> "__m3_sharding_and_workflow.sql";
            case "V004" -> "__v1_1_worker_node_observability_and_lease_index.sql";
            default -> "__migration.sql";
        };
        return "io/github/atengk/job/storage/jdbc/migration/" + name() + "/" + version + suffix;
    }

    /**
     * 可选直接提供指定版本的 DDL 脚本文本（内联/外部自定义来源口子）。
     *
     * <p>返回非空 {@link Optional} 时，{@code JdbcSchemaMigrator} 与 {@code SchemaDdlExporter}
     * 优先使用该脚本内容而不再查找类路径文件。</p>
     *
     * @param version 迁移版本号，如 {@code V001}
     * @return 自定义 DDL 脚本文本；为空表示回退类路径资源加载
     */
    default Optional<String> loadDdlScript(String version) {
        return Optional.empty();
    }

    /**
     * 返回当前方言对应的 {@code ateng_job_schema_version} 版本账本建表语句。
     *
     * @return 建表 SQL
     */
    default String createSchemaVersionTableSql() {
        return DEFAULT_SCHEMA_VERSION_TABLE_SQL;
    }

    /**
     * 返回导出 DDL 末尾用于幂等入账迁移版本的 SQL 语句。
     *
     * @param version     迁移版本号（如 {@code V001}）
     * @param description 迁移描述
     * @param checksum    原始脚本 UTF-8 SHA-256 十六进制校验和
     * @return 可重复执行的版本入账 SQL（含尾部分号）
     */
    default String seedSchemaVersionSql(String version, String description, String checksum) {
        return "INSERT INTO ateng_job_schema_version "
                + "(version, description, checksum, installed_at, execution_ms, success)\n"
                + "SELECT '" + escapeSqlLiteral(version) + "', '" + escapeSqlLiteral(description)
                + "', '" + escapeSqlLiteral(checksum) + "', 0, 0, 1\n"
                + "WHERE NOT EXISTS (SELECT 1 FROM ateng_job_schema_version WHERE version = '"
                + escapeSqlLiteral(version) + "');";
    }

    /**
     * 导出供 DBA 执行的 SQL 文件时，是否需要使用 PL/SQL 异常块包装建表/建索引语句以实现幂等重复执行。
     *
     * @return 仅 Oracle 返回 {@code true}
     */
    default boolean wrapExportedDdlWithPlSqlIdempotency() {
        return false;
    }

    /**
     * SQL 单引号字面量安全转义辅助方法。
     *
     * @param value 原始文本
     * @return 转义后的文本
     */
    static String escapeSqlLiteral(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    /**
     * 执行实例并发认领策略。
     */
    enum ClaimStrategy {
        /**
         * PostgreSQL 14+ 单语句 CTE {@code FOR UPDATE OF a SKIP LOCKED ... RETURNING} 快路径。
         */
        POSTGRES_CTE_SKIP_LOCKED,
        /**
         * MySQL 8.0+ / MariaDB 10.6+ 短事务单表 {@code FOR UPDATE SKIP LOCKED} 快路径。
         */
        MYSQL_SKIP_LOCKED,
        /**
         * 达梦 DM8 / 人大金仓 KingbaseES / Oracle / H2 / SQLite 标准 ANSI SQL + 乐观锁 CAS 降级路径。
         */
        OPTIMISTIC_CAS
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
         * PostgreSQL / SQLite 的 {@code ON CONFLICT (active_biz_key_hash) DO NOTHING} 快路径。
         */
        ON_CONFLICT_DO_NOTHING,
        /**
         * MySQL / MariaDB 的 {@code INSERT IGNORE} 快路径。
         */
        INSERT_IGNORE
    }
}
