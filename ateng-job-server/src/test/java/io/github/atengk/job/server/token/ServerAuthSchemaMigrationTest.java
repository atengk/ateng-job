package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.dialect.SqliteDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.OptionalSchemaMigrationProvider;
import io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ServerAuthSchemaMigrationProvider} 9 方言专属迁移、ServiceLoader 发现与
 * {@link SchemaDdlExporter} {@code --include-server-auth} 导出测试。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class ServerAuthSchemaMigrationTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void serviceLoaderDiscoversServerAuthProviderAndCoversAllNineBuiltInDialects(@TempDir Path tempDir)
            throws Exception {
        List<OptionalSchemaMigrationProvider> providers =
                SchemaDdlExporter.discoverOptionalProviders(SchemaDdlExporter.GROUP_SERVER_AUTH);
        assertThat(providers)
                .hasSize(1)
                .first()
                .extracting(OptionalSchemaMigrationProvider::version)
                .isEqualTo(ServerAuthSchemaMigrationProvider.VERSION);

        List<SqlDialect> dialects = DialectDetector.availableDialects();
        assertThat(dialects.size()).isGreaterThanOrEqualTo(9);

        for (SqlDialect dialect : dialects) {
            String sql = providers.get(0).loadScript(dialect);
            assertThat(sql)
                    .as("方言 %s 的 SERVER_AUTH_V001 DDL", dialect.name())
                    .contains("ateng_job_access_token")
                    .contains("uk_ateng_job_access_token_hash")
                    .contains("idx_ateng_job_token_principal")
                    .contains("idx_ateng_job_token_status")
                    .doesNotContain("\r");
        }

        // CLI 校验 --include-server-auth（全量叠加）与 --version SERVER_AUTH_V001（单版本增量）
        SchemaDdlExporter.main(new String[]{
                "--dialect", "oracle", "--include-server-auth", "--out", tempDir.toString()
        });
        Path oracleCombined = tempDir.resolve("ateng-job-oracle-V004-with-server-auth.sql");
        assertThat(oracleCombined).exists();
        assertThat(Files.readString(oracleCombined))
                .contains("迁移版本: V003")
                .contains("迁移版本: V004")
                .contains("迁移版本: SERVER_AUTH_V001")
                .contains("EXECUTE IMMEDIATE 'CREATE TABLE ateng_job_access_token");

        SchemaDdlExporter.main(new String[]{
                "--dialect", "postgresql", "--version", "SERVER_AUTH_V001", "--out", tempDir.toString()
        });
        Path pgOnly = tempDir.resolve("ateng-job-postgresql-SERVER_AUTH_V001.sql");
        assertThat(pgOnly).exists();
        assertThat(Files.readString(pgOnly))
                .doesNotContain("迁移版本: V001")
                .contains("迁移版本: SERVER_AUTH_V001")
                .contains("CREATE TABLE IF NOT EXISTS ateng_job_access_token");
    }

    @Test
    void migratesServerAccessTokenTableIdempotentlyOnH2() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:server_auth_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(
                new DataSourceConnectionProvider(ds),
                new H2Dialect(),
                FIXED_CLOCK,
                new SchemaMigrationConfig(true));
        migrator.migrate();

        ServerAuthSchemaMigrationProvider provider = new ServerAuthSchemaMigrationProvider();
        migrator.applyAdditionalMigration(provider);
        migrator.applyAdditionalMigration(provider);

        try (Connection conn = ds.getConnection()) {
            Set<String> cols = new HashSet<>();
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(null, null, "ATENG_JOB_ACCESS_TOKEN", null)) {
                while (rs.next()) {
                    cols.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            assertThat(cols).containsExactlyInAnyOrder(
                    "id", "principal_id", "display_name", "token_prefix", "token_hash",
                    "permissions_json", "allowed_worker_groups_json", "can_manage_tokens",
                    "description", "expires_at", "revoked_at", "revoked_by", "last_used_at",
                    "created_by", "created_at", "updated_by", "updated_at"
            );
        }
    }

    @Test
    void migratesAndExercisesAccessTokenStoreIdempotentlyOnRealSqlite(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("server_auth_sqlite.db").toAbsolutePath());

        DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqliteDialect dialect = new SqliteDialect();
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(
                provider, dialect, FIXED_CLOCK, new SchemaMigrationConfig(true));
        migrator.migrate();

        ServerAuthSchemaMigrationProvider authMigration = new ServerAuthSchemaMigrationProvider();
        migrator.applyAdditionalMigration(authMigration);
        migrator.applyAdditionalMigration(authMigration);

        JdbcAccessTokenStore store = new JdbcAccessTokenStore(provider, dialect, new DefaultJobJsonCodec());

        long nowMs = FIXED_CLOCK.millis();
        String id = UUID.randomUUID().toString();
        String hash = ServerAccessTokenCrypto.sha256Hex("ajk_sqlite_verify_token_payload_123456");
        AccessTokenRecord record = new AccessTokenRecord(
                id, "sqlite-viewer", "SQLite 50%_Viewer", "ajk_sqlite12", hash,
                Set.of(JobPermission.READ, JobPermission.LOG_READ),
                Set.of("demo"), false, "包含 50%_特例字符",
                nowMs + 3_600_000L, null, null, null,
                "server-admin", nowMs, "server-admin", nowMs
        );
        store.insert(record);

        // UNIQUE(token_hash) 唯一索引拦截重复哈希
        assertThatThrownBy(() -> store.insert(new AccessTokenRecord(
                UUID.randomUUID().toString(), "dup", "Dup", "ajk_dup12345", hash,
                Set.of(JobPermission.READ), Set.of(), false, null,
                null, null, null, null, "server-admin", nowMs, "server-admin", nowMs)))
                .isInstanceOf(RuntimeException.class);

        // ESCAPE '!' 转义精确匹配字面量 50%_
        PageResult<AccessTokenRecord> searchHit = store.findPage(
                new AccessTokenQuery(AccessTokenStatus.ACTIVE, "50%_", 1, 20, nowMs));
        assertThat(searchHit.items()).hasSize(1);
        assertThat(searchHit.items().get(0).id()).isEqualTo(id);

        // 节流刷新与永久吊销
        assertThat(store.touchLastUsedAt(id, nowMs + 1_000L, nowMs + 1_000L - 300_000L)).isTrue();
        assertThat(store.touchLastUsedAt(id, nowMs + 60_000L, nowMs + 60_000L - 300_000L)).isFalse();
        assertThat(store.revoke(id, "server-admin", nowMs + 120_000L)).isTrue();
        assertThat(store.findByTokenHash(hash)).get()
                .extracting(r -> r.statusAt(nowMs + 120_000L))
                .isEqualTo(AccessTokenStatus.REVOKED);
    }
}
