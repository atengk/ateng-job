package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;
import java.sql.Types;

/**
 * 达梦 DM8 方言实现（标准 ANSI SQL + 乐观锁 CAS 降级路径 + JDBC {@code Savepoint} 冲突恢复）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class Dm8Dialect implements SqlDialect {

    @Override
    public String name() {
        return "dm8";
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
        return "SELECT SYS_EXTRACT_UTC(SYSTIMESTAMP) FROM DUAL";
    }

    @Override
    public int clobSqlType() {
        return Types.CLOB;
    }

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "23000") || SqlStateMatcher.hasErrorCode(ex, -6602, -6601);
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasSqlState(ex, "42S01") || SqlStateMatcher.hasErrorCode(ex, -2103);
    }

    @Override
    public boolean isIndexAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, -3215, -2103) || isTableAlreadyExists(ex);
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        // DM8 错误码：-2116（列已存在）、-2114（重复的列名）
        return SqlStateMatcher.hasSqlState(ex, "42S21") || SqlStateMatcher.hasErrorCode(ex, -2116, -2114);
    }

    @Override
    public String seedSchemaVersionSql(String version, String description, String checksum) {
        String ver = SqlDialect.escapeSqlLiteral(version);
        String desc = SqlDialect.escapeSqlLiteral(description);
        String sum = SqlDialect.escapeSqlLiteral(checksum);
        return "MERGE INTO ateng_job_schema_version t\n"
                + "USING (SELECT '" + ver + "' AS version, '" + desc + "' AS description, '"
                + sum + "' AS checksum FROM DUAL) s\n"
                + "ON (t.version = s.version)\n"
                + "WHEN NOT MATCHED THEN\n"
                + "    INSERT (version, description, checksum, installed_at, execution_ms, success)\n"
                + "    VALUES (s.version, s.description, s.checksum, 0, 0, 1);";
    }
}
