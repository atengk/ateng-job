package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.SQLException;
import java.sql.Types;

/**
 * Oracle 19c/21c/23ai 方言实现（标准 ANSI SQL + 乐观锁 CAS 降级路径 + JDBC {@code Savepoint} 冲突恢复）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class OracleDialect implements SqlDialect {

    private static final String ORACLE_SCHEMA_VERSION_TABLE_SQL = """
            CREATE TABLE ateng_job_schema_version (
                version      VARCHAR2(32)  NOT NULL,
                description  VARCHAR2(255) NOT NULL,
                checksum     VARCHAR2(64)  NOT NULL,
                installed_at NUMBER(19)    NOT NULL,
                execution_ms NUMBER(19)    NOT NULL,
                success      NUMBER(5)     NOT NULL,
                PRIMARY KEY (version)
            )
            """;

    @Override
    public String name() {
        return "oracle";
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
        return SqlStateMatcher.hasErrorCode(ex, 1) || SqlStateMatcher.hasSqlState(ex, "23000");
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 955);
    }

    @Override
    public boolean isIndexAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 955, 1408);
    }

    @Override
    public boolean isColumnAlreadyExists(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 1430);
    }

    @Override
    public boolean isTransientConcurrencyFailure(SQLException ex) {
        return SqlStateMatcher.hasErrorCode(ex, 60);
    }

    @Override
    public String createSchemaVersionTableSql() {
        return ORACLE_SCHEMA_VERSION_TABLE_SQL;
    }

    @Override
    public boolean wrapExportedDdlWithPlSqlIdempotency() {
        return true;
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
