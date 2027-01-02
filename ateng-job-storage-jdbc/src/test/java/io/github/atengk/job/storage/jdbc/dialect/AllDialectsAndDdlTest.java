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
            "ateng_job_worker_node",
            "ateng_job_calendar",
            "ateng_job_definition_revision",
            "ateng_job_workflow",
            "ateng_job_workflow_revision",
            "ateng_job_workflow_run",
            "ateng_job_workflow_node_run"
    );

    private static final List<String> REQUIRED_M3_TOKENS = List.of(
            "shard_max_concurrency",
            "shard_fail_fast",
            "shard_reduce_on_partial_failure",
            "output_json",
            "shard_index",
            "shard_total",
            "shard_dedup_key",
            "resumed_from_execution_id",
            "workflow_node_id",
            "idx_ateng_job_exec_parent_shard",
            "uk_ateng_job_exec_shard_dedup",
            "idx_ateng_job_exec_root",
            "idx_ateng_job_active_parent",
            "ateng_job_workflow",
            "uk_ateng_job_wf_tenant_key",
            "idx_ateng_job_wf_scan",
            "idx_ateng_job_wf_calendar",
            "ateng_job_workflow_revision",
            "uk_ateng_job_wf_rev_no",
            "idx_ateng_job_wf_rev_key",
            "ateng_job_workflow_run",
            "uk_ateng_job_wf_run_active_biz",
            "idx_ateng_job_wf_run_tenant_ct",
            "idx_ateng_job_wf_run_wf_status",
            "idx_ateng_job_wf_run_retention",
            "ateng_job_workflow_node_run",
            "uk_ateng_job_wf_node_run",
            "idx_ateng_job_wf_node_delay",
            "idx_ateng_job_wf_node_exec"
    );

    private static final List<String> REQUIRED_M2_TOKENS = List.of(
            "execution_mode",
            "execution_kind",
            "idx_ateng_job_exec_parent",
            "transport_mode",
            "ateng_job_calendar",
            "uk_ateng_job_cal_tenant_key",
            "rules_json",
            "ateng_job_definition_revision",
            "uk_ateng_job_def_rev_no",
            "idx_ateng_job_def_rev_key",
            "rollback_from_revision",
            "snapshot_json",
            "diff_summary"
    );

    private static final List<String> REQUIRED_V004_TOKENS = List.of(
            "offline_reason",
            "runtime_metadata",
            "idx_ateng_job_active_lease_owner",
            "idx_ateng_job_exec_lease_owner"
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
        assertThat(pg.isColumnAlreadyExists(new SQLException("dup col", "42701"))).isTrue();
        assertThat(pg.isTransientConcurrencyFailure(new SQLException("deadlock", "40P01"))).isTrue();

        SqlDialect mysql = new MySqlDialect();
        assertThat(mysql.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED);
        assertThat(mysql.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.INSERT_IGNORE);
        assertThat(mysql.isUniqueConstraintViolation(new SQLException("dup", "23000", 1062))).isTrue();
        assertThat(mysql.isIndexAlreadyExists(new SQLException("dup idx", "42000", 1061))).isTrue();
        assertThat(mysql.isColumnAlreadyExists(new SQLException("dup col", "42S21", 1060))).isTrue();
        assertThat(mysql.isTransientConcurrencyFailure(new SQLException("deadlock", "40001", 1213))).isTrue();

        SqlDialect maria = new MariaDbDialect();
        assertThat(maria.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED);
        assertThat(maria.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.INSERT_IGNORE);
        assertThat(maria.isColumnAlreadyExists(new SQLException("dup col", "42S21", 1060))).isTrue();

        SqlDialect dm8 = new Dm8Dialect();
        assertThat(dm8.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(dm8.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);
        assertThat(dm8.clobSqlType()).isEqualTo(Types.CLOB);
        assertThat(dm8.isUniqueConstraintViolation(new SQLException("dup", "HY000", -6602))).isTrue();
        assertThat(dm8.isIndexAlreadyExists(new SQLException("dup idx", "HY000", -3215))).isTrue();
        assertThat(dm8.isColumnAlreadyExists(new SQLException("dup col", "HY000", -2116))).isTrue();
        assertThat(dm8.isColumnAlreadyExists(new SQLException("dup col name", "HY000", -2114))).isTrue();
        assertThat(dm8.isColumnAlreadyExists(new SQLException("invalid cursor", "HY000", -2123))).isFalse();

        SqlDialect kingbase = new KingbaseDialect();
        assertThat(kingbase.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(kingbase.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);
        assertThat(kingbase.isColumnAlreadyExists(new SQLException("dup col", "42701"))).isTrue();

        SqlDialect oracle = new OracleDialect();
        assertThat(oracle.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(oracle.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.SAVEPOINT);
        assertThat(oracle.clobSqlType()).isEqualTo(Types.CLOB);
        assertThat(oracle.wrapExportedDdlWithPlSqlIdempotency()).isTrue();
        assertThat(oracle.isUniqueConstraintViolation(new SQLException("ORA-00001", "23000", 1))).isTrue();
        assertThat(oracle.isTableAlreadyExists(new SQLException("ORA-00955", "42000", 955))).isTrue();
        assertThat(oracle.isIndexAlreadyExists(new SQLException("ORA-01408", "42000", 1408))).isTrue();
        assertThat(oracle.isColumnAlreadyExists(new SQLException("ORA-01430", "42000", 1430))).isTrue();

        SqlDialect sqlite = new SqliteDialect();
        assertThat(sqlite.claimStrategy()).isEqualTo(SqlDialect.ClaimStrategy.OPTIMISTIC_CAS);
        assertThat(sqlite.activeInsertConflictStrategy()).isEqualTo(SqlDialect.ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING);
        assertThat(sqlite.supportsSelectForUpdate()).isFalse();
        assertThat(sqlite.isUniqueConstraintViolation(
                new SQLException("[SQLITE_CONSTRAINT_UNIQUE] UNIQUE constraint failed", "23000", 19))).isTrue();
        assertThat(sqlite.isColumnAlreadyExists(
                new SQLException("[SQLITE_ERROR] duplicate column name: execution_mode", "HY000", 1))).isTrue();
        assertThat(sqlite.isTransientConcurrencyFailure(new SQLException("busy", "HY000", 5))).isTrue();
    }

    @Test
    void exportsAllNineFullAndIncrementalIdempotentDdlsWithMatchingChecksumsAndContracts(@TempDir Path tempDir)
            throws IOException {
        List<Path> exportedBuiltIn = SchemaDdlExporter.exportAll(tempDir.resolve("builtin"));
        assertThat(exportedBuiltIn).hasSize(8);

        Path fullDir = tempDir.resolve("full");
        Path incV2Dir = tempDir.resolve("incremental-v2");
        Path incV3Dir = tempDir.resolve("incremental-v3");
        Path incV4Dir = tempDir.resolve("incremental-v4");
        Path baseDir = tempDir.resolve("baseline");
        List<Path> fullFiles = SchemaDdlExporter.exportAllAvailable(fullDir);
        List<Path> incV2Files = SchemaDdlExporter.exportAllAvailableVersion("V002", incV2Dir);
        List<Path> incV3Files = SchemaDdlExporter.exportAllAvailableVersion("V003", incV3Dir);
        List<Path> incV4Files = SchemaDdlExporter.exportAllAvailableVersion("V004", incV4Dir);
        assertThat(fullFiles).hasSizeGreaterThanOrEqualTo(9);
        assertThat(incV2Files).hasSizeGreaterThanOrEqualTo(9);
        assertThat(incV3Files).hasSizeGreaterThanOrEqualTo(9);
        assertThat(incV4Files).hasSizeGreaterThanOrEqualTo(9);

        for (SqlDialect dialect : DialectDetector.availableDialects()) {
            Path fullFile = fullDir.resolve("ateng-job-" + dialect.name() + "-V004.sql");
            Path incFile = incV2Dir.resolve("ateng-job-" + dialect.name() + "-V002-incremental.sql");
            Path incV3File = incV3Dir.resolve("ateng-job-" + dialect.name() + "-V003-incremental.sql");
            Path incV4File = incV4Dir.resolve("ateng-job-" + dialect.name() + "-V004-incremental.sql");
            Path v1File = SchemaDdlExporter.exportVersionToFile(dialect, "V001", baseDir);
            assertThat(fullFile).exists();
            assertThat(incFile).exists();
            assertThat(incV3File).exists();
            assertThat(incV4File).exists();
            assertThat(v1File).exists().hasFileName("ateng-job-" + dialect.name() + "-V001.sql");

            String fullSql = Files.readString(fullFile, StandardCharsets.UTF_8);
            String incSql = Files.readString(incFile, StandardCharsets.UTF_8);
            String incV3Sql = Files.readString(incV3File, StandardCharsets.UTF_8);
            String incV4Sql = Files.readString(incV4File, StandardCharsets.UTF_8);
            String v1Sql = Files.readString(v1File, StandardCharsets.UTF_8);
            assertThat(fullSql).doesNotContain("\r\n");
            assertThat(incSql).doesNotContain("\r\n");
            assertThat(incV3Sql).doesNotContain("\r\n");
            assertThat(incV4Sql).doesNotContain("\r\n");
            assertThat(v1Sql).doesNotContain("\r\n");

            for (String table : REQUIRED_TABLES) {
                assertThat(fullSql).as("%s 全量 DDL 必须包含表 %s", dialect.name(), table).contains(table);
            }
            for (String col : REQUIRED_RESERVED_COLUMNS) {
                assertThat(fullSql).as("%s 全量 DDL 必须包含预留列 %s", dialect.name(), col).contains(col);
            }
            for (String token : REQUIRED_M2_TOKENS) {
                assertThat(fullSql).as("%s 全量 DDL 必须包含 M2 契约 %s", dialect.name(), token).contains(token);
                assertThat(incSql).as("%s 增量 V002 DDL 必须包含 M2 契约 %s", dialect.name(), token).contains(token);
            }
            for (String token : REQUIRED_M3_TOKENS) {
                assertThat(fullSql).as("%s 全量 DDL 必须包含 M3 契约 %s", dialect.name(), token).contains(token);
                assertThat(incV3Sql).as("%s 增量 V003 DDL 必须包含 M3 契约 %s", dialect.name(), token).contains(token);
            }
            for (String token : REQUIRED_V004_TOKENS) {
                assertThat(fullSql).as("%s 全量 DDL 必须包含 V004 契约 %s", dialect.name(), token).contains(token);
                assertThat(incV4Sql).as("%s 增量 V004 DDL 必须包含 V004 契约 %s", dialect.name(), token).contains(token);
            }

            String v1Checksum = JdbcSchemaMigrator.computeChecksum(dialect, "V001");
            String v2Checksum = JdbcSchemaMigrator.computeChecksum(dialect, "V002");
            String v3Checksum = JdbcSchemaMigrator.computeChecksum(dialect, "V003");
            String v4Checksum = JdbcSchemaMigrator.computeChecksum(dialect, "V004");
            assertThat(v1Checksum).isNotEqualTo(v2Checksum);
            assertThat(v2Checksum).isNotEqualTo(v3Checksum);
            assertThat(v3Checksum).isNotEqualTo(v4Checksum);
            assertThat(fullSql).contains(v1Checksum).contains(v2Checksum).contains(v3Checksum).contains(v4Checksum);
            assertThat(incSql).contains(v2Checksum).doesNotContain(v1Checksum).doesNotContain(v3Checksum)
                    .doesNotContain("CREATE TABLE IF NOT EXISTS ateng_job_definition (")
                    .doesNotContain("CREATE TABLE ateng_job_definition (");
            assertThat(incV3Sql).contains(v3Checksum).doesNotContain(v1Checksum).doesNotContain(v2Checksum)
                    .doesNotContain("CREATE TABLE IF NOT EXISTS ateng_job_definition (")
                    .doesNotContain("CREATE TABLE ateng_job_definition (");
            assertThat(incV4Sql).contains(v4Checksum).doesNotContain(v1Checksum).doesNotContain(v2Checksum)
                    .doesNotContain(v3Checksum);
            assertThat(v1Sql).contains(v1Checksum).doesNotContain(v2Checksum).doesNotContain(v3Checksum);
            assertThat(fullSql).contains("uk_ateng_job_exec_active_biz");

            if ("oracle".equals(dialect.name())) {
                assertThat(fullSql).contains("VARCHAR2(36)").contains("NUMBER(19)").contains("NUMBER(5)")
                        .contains("BEGIN\n    EXECUTE IMMEDIATE")
                        .contains("IF SQLCODE NOT IN (-955, -1408, -1430) THEN")
                        .contains("MERGE INTO ateng_job_schema_version");
                assertThat(incSql).contains("VARCHAR2(32) DEFAULT ''CLUSTER'' NOT NULL")
                        .contains("IF SQLCODE NOT IN (-955, -1408, -1430) THEN");
                assertThat(incV3Sql).contains("NUMBER(10) DEFAULT 0 NOT NULL")
                        .contains("IF SQLCODE NOT IN (-955, -1408, -1430) THEN");
            } else {
                assertThat(fullSql).contains("VARCHAR(36)").contains("BIGINT").contains("SMALLINT");
            }
            if ("mysql".equals(dialect.name()) || "mariadb".equals(dialect.name())) {
                assertThat(fullSql).doesNotContain("CREATE INDEX IF NOT EXISTS")
                        .contains("INDEX idx_ateng_job_active_claim")
                        .contains("INSERT IGNORE INTO ateng_job_schema_version");
                assertThat(incSql).doesNotContain("CREATE INDEX IF NOT EXISTS")
                        .contains("INSERT IGNORE INTO ateng_job_schema_version");
                assertThat(incV3Sql).doesNotContain("CREATE INDEX IF NOT EXISTS")
                        .contains("INSERT IGNORE INTO ateng_job_schema_version");
            }
            if ("postgresql".equals(dialect.name()) || "sqlite".equals(dialect.name())) {
                assertThat(fullSql).contains("ON CONFLICT (version) DO NOTHING");
                assertThat(incSql).contains("ON CONFLICT (version) DO NOTHING");
                assertThat(incV3Sql).contains("ON CONFLICT (version) DO NOTHING");
            }
            if ("dm8".equals(dialect.name())) {
                String nonCommentIncSql = incSql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (a, b) -> a + "\n" + b);
                String nonCommentIncV3Sql = incV3Sql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (a, b) -> a + "\n" + b);
                assertThat(fullSql).contains("MERGE INTO ateng_job_schema_version");
                assertThat(nonCommentIncSql).doesNotContain("ADD COLUMN IF NOT EXISTS")
                        .contains("MERGE INTO ateng_job_schema_version");
                assertThat(nonCommentIncV3Sql).doesNotContain("ADD COLUMN IF NOT EXISTS")
                        .contains("MERGE INTO ateng_job_schema_version");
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
