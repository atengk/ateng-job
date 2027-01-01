package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.dialect.OracleDialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 可选附加表结构迁移（{@link JdbcSchemaMigrator#applyAdditionalMigration} 与 {@link SchemaDdlExporter}
 * 扩展导出）行为契约测试。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class OptionalSchemaMigrationTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC);

    private static final OptionalSchemaMigrationProvider SAMPLE_PROVIDER = new OptionalSchemaMigrationProvider() {
        @Override
        public String group() {
            return "server-auth";
        }

        @Override
        public String version() {
            return "SERVER_AUTH_V001";
        }

        @Override
        public String description() {
            return "初始化独立服务端托管 AccessToken 单表结构";
        }

        @Override
        public String loadScript(SqlDialect dialect) {
            if ("oracle".equals(dialect.name())) {
                return """
                        CREATE TABLE ateng_job_sample_ext (
                            id VARCHAR2(36) NOT NULL,
                            PRIMARY KEY (id)
                        );
                        """;
            }
            return """
                    CREATE TABLE IF NOT EXISTS ateng_job_sample_ext (
                        id VARCHAR(36) NOT NULL,
                        PRIMARY KEY (id)
                    );
                    """;
        }
    };

    private JdbcDataSource newH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_opt_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void defaultMigrateDoesNotCreateAdditionalTablesAndAdditionalMigrationIsIdempotent() throws Exception {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, new H2Dialect(), FIXED_CLOCK,
                new SchemaMigrationConfig(true));

        // 1. 默认核心迁移仅建 12 张核心表，绝不碰附加迁移
        migrator.migrate();
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM ateng_job_schema_version WHERE version = 'SERVER_AUTH_V001'");
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        // 2. 显式执行附加迁移并重复调用保持幂等
        migrator.applyAdditionalMigration(SAMPLE_PROVIDER);
        migrator.applyAdditionalMigration(SAMPLE_PROVIDER);

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT success FROM ateng_job_schema_version WHERE version = 'SERVER_AUTH_V001'");
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("success")).isEqualTo(1);
        }
    }

    @Test
    void additionalMigrationRespectsAutoMigrateFalse() throws Exception {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, new H2Dialect(), FIXED_CLOCK,
                new SchemaMigrationConfig(false));

        migrator.applyAdditionalMigration(SAMPLE_PROVIDER);

        try (Connection conn = ds.getConnection();
             ResultSet rs = conn.getMetaData().getTables(null, null, "ATENG_JOB_SCHEMA_VERSION", null)) {
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void ddlExporterExportsAdditionalMigrationWithOraclePlSqlWrapping(@TempDir Path tempDir) throws Exception {
        String combined = SchemaDdlExporter.exportDdl(new OracleDialect(), List.of(SAMPLE_PROVIDER));
        assertThat(combined)
                .contains("迁移版本: V003")
                .contains("迁移版本: SERVER_AUTH_V001")
                .contains("EXECUTE IMMEDIATE 'CREATE TABLE ateng_job_sample_ext")
                .contains("'SERVER_AUTH_V001' AS version");

        String onlyOptional = SchemaDdlExporter.exportAdditionalDdl(new H2Dialect(), List.of(SAMPLE_PROVIDER));
        assertThat(onlyOptional)
                .doesNotContain("迁移版本: V001")
                .contains("迁移版本: SERVER_AUTH_V001")
                .contains("CREATE TABLE IF NOT EXISTS ateng_job_sample_ext");

        Path out = SchemaDdlExporter.exportToFile(new H2Dialect(), tempDir, List.of(SAMPLE_PROVIDER));
        assertThat(out.getFileName().toString()).isEqualTo("ateng-job-h2-V003-with-server-auth.sql");
        assertThat(Files.readString(out)).contains("SERVER_AUTH_V001");

        // 单核心版本 + 附加扩展组合导出绝不静默丢弃附加 DDL
        Path v003Plus = SchemaDdlExporter.exportVersionToFile(
                new H2Dialect(), "V003", tempDir, List.of(SAMPLE_PROVIDER));
        assertThat(v003Plus.getFileName().toString()).isEqualTo("ateng-job-h2-V003-incremental-with-server-auth.sql");
        assertThat(Files.readString(v003Plus))
                .doesNotContain("迁移版本: V001")
                .contains("迁移版本: V003")
                .contains("迁移版本: SERVER_AUTH_V001");

        // storage-jdbc 单独运行时无 server-auth provider，请求 --include-server-auth 应清晰报错
        assertThatThrownBy(() -> SchemaDdlExporter.main(new String[]{"--dialect", "h2", "--include-server-auth", "--stdout"}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("server-auth");
    }
}
