package io.github.atengk.job.storage.jdbc.dialect;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 双阶梯 8 库方言识别、异常分类、全方言 DDL 契约、{@link SchemaDdlExporter} 与 {@code auto-migrate=false} 测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AllDialectsAndDdlTest {

    private static final List<String> REQUIRED_TABLES = List.of(
            "ateng_job_schema_version",
            "ateng_job_definition",
            "ateng_job_execution_active",
            "ateng_job_execution",
            "ateng_job_execution_log",
            "ateng_job_worker_node"
    );

    private static final List<String> REQUIRED_RESERVED_COLUMNS = List.of(
            "tenant_id",
            "worker_group",
            "calendar_key",
            "biz_key",
            "active_biz_key_hash",
            "target_node_id",
            "parent_execution_id",
            "root_execution_id",
            "running_count",
            "failover_max_retries",
            "consecutive_failures",
            "last_alert_at",
            "suppressed_alert_count"
    );

    @Test
    void detectsAllEightDialectsWithStrictPriorityOrdering() {
        assertThat(DialectDetector.allDialects()).hasSize(8)
                .extracting(SqlDialect::name)
                .containsExactly("postgresql", "mysql", "mariadb", "dm8", "kingbase", "oracle", "h2", "sqlite");

        // MariaDB 必须优先于 MySQL，KingbaseES 必须优先于 PostgreSQL
        assertThat(DialectDetector.detectByProductName("MariaDB").name()).isEqualTo("mariadb");
        assertThat(DialectDetector.detectByProductName("MariaDB (MySQL compatible)").name()).isEqualTo("mariadb");
        assertThat(DialectDetector.detectByProductName("MySQL").name()).isEqualTo("mysql");
        assertThat(DialectDetector.detectByProductName("KingbaseES").name()).isEqualTo("kingbase");
        assertThat(DialectDetector.detectByProductName("KingbaseES (PostgreSQL compatible)").name()).isEqualTo("kingbase");
        assertThat(DialectDetector.detectByProductName("PostgreSQL").name()).isEqualTo("postgresql");
        assertThat(DialectDetector.detectByProductName("DM DBMS").name()).isEqualTo("dm8");
        assertThat(DialectDetector.detectByProductName("Oracle").name()).isEqualTo("oracle");
        assertThat(DialectDetector.detectByProductName("H2").name()).isEqualTo("h2");
        assertThat(DialectDetector.detectByProductName("SQLite").name()).isEqualTo("sqlite");

        // 验证常见 CLI 别名解析
        assertThat(DialectDetector.forName("pg").name()).isEqualTo("postgresql");
        assertThat(DialectDetector.forName("postgres").name()).isEqualTo("postgresql");
        assertThat(DialectDetector.forName("mysql8").name()).isEqualTo("mysql");
        assertThat(DialectDetector.forName("dm").name()).isEqualTo("dm8");
        assertThat(DialectDetector.forName("dameng").name()).isEqualTo("dm8");
        assertThat(DialectDetector.forName("kingbasees").name()).isEqualTo("kingbase");
        assertThat(DialectDetector.forName("sqlite3").name()).isEqualTo("sqlite");

        assertThatThrownBy(() -> DialectDetector.detectByProductName("UnknownDB"))
                .isInstanceOf(AtengJobException.class);
        assertThatThrownBy(() -> DialectDetector.forName("unknown"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verifiesDualTierStrategiesAndErrorCodeClassification() {
        SqlDialect pg = new PostgresDialect();
        assertThat(pg.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.POSTGRES_CTE_SKIP_LOCKED);
        assertThat(pg.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING);
        assertThat(pg.clobSqlType()).isEqualTo(Types.VARCHAR);
        assertThat(pg.isUniqueConstraintViolation(new SQLException("dup", "23505"))).isTrue();
        assertThat(pg.isTableAlreadyExists(new SQLException("exists", "42P07"))).isTrue();
        assertThat(pg.isTransientConcurrencyFailure(new SQLException("deadlock", "40P01"))).isTrue();

        SqlDialect mysql = new MySqlDialect();
        assertThat(mysql.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED);
        assertThat(mysql.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.INSERT_IGNORE);
        assertThat(mysql.isUniqueConstraintViolation(new SQLException("dup", "23000", 1062))).isTrue();
        assertThat(mysql.isIndexAlreadyExists(new SQLException("dup idx", "42000", 1061))).isTrue();
        assertThat(mysql.isTransientConcurrencyFailure(new SQLException("deadlock", "40001", 1213))).isTrue();

        SqlDialect maria = new MariaDbDialect();
        assertThat(maria.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED);
        assertThat(maria.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.INSERT_IGNORE);

        SqlDialect dm8 = new Dm8Dialect();
        assertThat(dm8.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(dm8.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);
        assertThat(dm8.clobSqlType()).isEqualTo(Types.CLOB);
        assertThat(dm8.isUniqueConstraintViolation(new SQLException("dup", "HY000", -6602))).isTrue();
        assertThat(dm8.isIndexAlreadyExists(new SQLException("dup idx", "HY000", -3215))).isTrue();

        SqlDialect kingbase = new KingbaseDialect();
        assertThat(kingbase.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(kingbase.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);

        SqlDialect oracle = new OracleDialect();
        assertThat(oracle.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(oracle.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);
        assertThat(oracle.clobSqlType()).isEqualTo(Types.CLOB);
        assertThat(oracle.wrapExportedDdlWithPlSqlIdempotency()).isTrue();
        assertThat(oracle.isUniqueConstraintViolation(new SQLException("ORA-00001", "23000", 1))).isTrue();
        assertThat(oracle.isTableAlreadyExists(new SQLException("ORA-00955", "42000", 955))).isTrue();
        assertThat(oracle.isIndexAlreadyExists(new SQLException("ORA-01408", "42000", 1408))).isTrue();

        SqlDialect sqlite = new SqliteDialect();
        assertThat(sqlite.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(sqlite.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING);
        assertThat(sqlite.supportsSelectForUpdate()).isFalse();
        assertThat(sqlite.isUniqueConstraintViolation(
                new SQLException("[SQLITE_CONSTRAINT_UNIQUE] UNIQUE constraint failed", "23000", 19))).isTrue();
        assertThat(sqlite.isTransientConcurrencyFailure(new SQLException("busy", "HY000", 5))).isTrue();
    }

    @Test
    void exportsAllEightIdempotentDdlsWithMatchingChecksumsAndContracts(@TempDir Path tempDir) throws IOException {
        List<Path> exportedFiles = SchemaDdlExporter.exportAll(tempDir);
        assertThat(exportedFiles).hasSize(8);

        for (SqlDialect dialect : DialectDetector.allDialects()) {
            Path file = tempDir.resolve("ateng-job-" + dialect.name() + "-V001.sql");
            assertThat(file).exists();

            String sql = Files.readString(file, StandardCharsets.UTF_8);
            assertThat(sql).doesNotContain("\r\n");
            for (String table : REQUIRED_TABLES) {
                assertThat(sql).as("%s DDL 必须包含表 %s", dialect.name(), table).contains(table);
            }
            for (String col : REQUIRED_RESERVED_COLUMNS) {
                assertThat(sql).as("%s DDL 必须包含预留列 %s", dialect.name(), col).contains(col);
            }
            String expectedChecksum = JdbcSchemaMigrator.computeChecksum(dialect, "V001");
            assertThat(sql).contains(expectedChecksum);
            assertThat(sql).contains("uk_ateng_job_exec_active_biz");

            if ("oracle".equals(dialect.name())) {
                assertThat(sql).contains("VARCHAR2(36)").contains("NUMBER(19)").contains("NUMBER(5)")
                        .contains("BEGIN\n    EXECUTE IMMEDIATE").contains("MERGE INTO ateng_job_schema_version");
            } else {
                assertThat(sql).contains("VARCHAR(36)").contains("BIGINT").contains("SMALLINT");
            }
            if ("mysql".equals(dialect.name()) || "mariadb".equals(dialect.name())) {
                assertThat(sql).doesNotContain("CREATE INDEX IF NOT EXISTS")
                        .contains("INDEX idx_ateng_job_active_claim")
                        .contains("INSERT IGNORE INTO ateng_job_schema_version");
            }
            if ("postgresql".equals(dialect.name()) || "sqlite".equals(dialect.name())) {
                assertThat(sql).contains("ON CONFLICT (version) DO NOTHING");
            }
            if ("dm8".equals(dialect.name())) {
                assertThat(sql).contains("MERGE INTO ateng_job_schema_version");
            }
        }
    }

    @Test
    void skipsAllConnectionsAndDdlWhenAutoMigrateIsDisabled() {
        AtomicInteger getConnCount = new AtomicInteger(0);
        ConnectionProvider failIfCalledProvider = new ConnectionProvider() {
            @Override
            public Connection getConnection() {
                getConnCount.incrementAndGet();
                throw new AssertionError("auto-migrate=false 时严禁获取数据库连接或执行 DDL");
            }

            @Override
            public void releaseConnection(Connection connection) {
            }
        };

        Clock fixed = Clock.fixed(Instant.parse("2026-12-27T12:00:00Z"), ZoneOffset.UTC);
        new JdbcSchemaMigrator(failIfCalledProvider, fixed, SchemaMigrationConfig.disabled()).migrate();
        assertThat(getConnCount.get()).isZero();

        String prev = System.getProperty(SchemaMigrationConfig.PROPERTY_AUTO_MIGRATE);
        try {
            System.setProperty(SchemaMigrationConfig.PROPERTY_AUTO_MIGRATE, "false");
            SchemaMigrationConfig cfg = SchemaMigrationConfig.fromSystemProperties();
            assertThat(cfg.autoMigrate()).isFalse();
            // 覆盖默认无 config 构造函数，确保 -Dateng.job.schema.auto-migrate=false 开箱生效
            new JdbcSchemaMigrator(failIfCalledProvider, fixed).migrate();
            new JdbcSchemaMigrator(failIfCalledProvider, new H2Dialect(), fixed).migrate();
            new JdbcSchemaMigrator(failIfCalledProvider, fixed, cfg).migrate();
            assertThat(getConnCount.get()).isZero();
        } finally {
            if (prev == null) {
                System.clearProperty(SchemaMigrationConfig.PROPERTY_AUTO_MIGRATE);
            } else {
                System.setProperty(SchemaMigrationConfig.PROPERTY_AUTO_MIGRATE, prev);
            }
        }
    }
}
