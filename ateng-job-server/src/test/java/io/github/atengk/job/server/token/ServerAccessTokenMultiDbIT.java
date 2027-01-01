package io.github.atengk.job.server.token;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 16、MySQL 8.0 与 MariaDB 10.11 容器上的 {@code SERVER_AUTH_V001} 幂等迁移与
 * {@link JdbcAccessTokenStore} 全链路集成测试（由 {@code -Ptestcontainers} 触发，对应 ADR-0014）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
@Testcontainers
class ServerAccessTokenMultiDbIT {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0");

    @Container
    static final MariaDBContainer<?> MARIADB = new MariaDBContainer<>("mariadb:10.11");

    @Test
    void verifiesServerAuthMigrationAndStoreOnPostgreSql() throws Exception {
        verifyFullLifecycle(POSTGRES, "postgresql");
    }

    @Test
    void verifiesServerAuthMigrationAndStoreOnMySql8() throws Exception {
        verifyFullLifecycle(MYSQL, "mysql");
    }

    @Test
    void verifiesServerAuthMigrationAndStoreOnMariaDb() throws Exception {
        verifyFullLifecycle(MARIADB, "mariadb");
    }

    private void verifyFullLifecycle(JdbcDatabaseContainer<?> container, String expectedDialect) throws Exception {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(container.getJdbcUrl());
        cfg.setUsername(container.getUsername());
        cfg.setPassword(container.getPassword());
        cfg.setMaximumPoolSize(4);

        try (HikariDataSource ds = new HikariDataSource(cfg)) {
            DataSourceConnectionProvider provider = new DataSourceConnectionProvider(ds);
            SqlDialect dialect = DialectDetector.detect(provider);
            assertThat(dialect.name()).isEqualTo(expectedDialect);

            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(
                    provider, dialect, FIXED_CLOCK, new SchemaMigrationConfig(true));
            migrator.migrate();

            // 1. 幂等连续应用 SERVER_AUTH_V001 两次
            ServerAuthSchemaMigrationProvider authMigration = new ServerAuthSchemaMigrationProvider();
            migrator.applyAdditionalMigration(authMigration);
            migrator.applyAdditionalMigration(authMigration);

            // 2. 核验全部 17 列物理落表
            Set<String> cols = new HashSet<>();
            try (Connection conn = ds.getConnection()) {
                DatabaseMetaData meta = conn.getMetaData();
                try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), "ateng_job_access_token", null)) {
                    while (rs.next()) {
                        cols.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                    }
                }
            }
            assertThat(cols).containsExactlyInAnyOrder(
                    "id", "principal_id", "display_name", "token_prefix", "token_hash",
                    "permissions_json", "allowed_worker_groups_json", "can_manage_tokens",
                    "description", "expires_at", "revoked_at", "revoked_by", "last_used_at",
                    "created_by", "created_at", "updated_by", "updated_at"
            );

            // 3. 验证 JdbcAccessTokenStore 插入、UNIQUE(token_hash) 查重、ESCAPE '!' 检索、更新、节流刷新与吊销
            JdbcAccessTokenStore store = new JdbcAccessTokenStore(provider, dialect, new DefaultJobJsonCodec());

            long nowMs = FIXED_CLOCK.millis();
            String id = UUID.randomUUID().toString();
            String hash = ServerAccessTokenCrypto.sha256Hex("ajk_" + expectedDialect + "_multi_db_secret_payload");
            AccessTokenRecord inserted = new AccessTokenRecord(
                    id, "multi-db-viewer", "Ops 100%_Viewer", "ajk_multidb1", hash,
                    Set.of(JobPermission.READ, JobPermission.LOG_READ),
                    Set.of("orders", "demo"), false, "多库验证 100%_转义",
                    nowMs + 86_400_000L, null, null, null,
                    "server-admin", nowMs, "server-admin", nowMs
            );
            store.insert(inserted);

            assertThat(store.findByTokenHash(hash)).isPresent();
            assertThatThrownBy(() -> store.insert(new AccessTokenRecord(
                    UUID.randomUUID().toString(), "dup-user", "Dup", "ajk_dup99999", hash,
                    Set.of(JobPermission.READ), Set.of(), false, null,
                    null, null, null, null, "server-admin", nowMs, "server-admin", nowMs)))
                    .isInstanceOf(RuntimeException.class);

            // 验证 LIKE ESCAPE '!' 在 MySQL/MariaDB 默认关闭 NO_BACKSLASH_ESCAPES 与 PG 下均正确转义
            PageResult<AccessTokenRecord> escapedHit = store.findPage(
                    new AccessTokenQuery(AccessTokenStatus.ACTIVE, "100%_", 1, 20, nowMs));
            assertThat(escapedHit.total()).isEqualTo(1);
            assertThat(escapedHit.items().get(0).allowedWorkerGroups()).containsExactlyInAnyOrder("orders", "demo");

            // 更新元数据（不动 principal_id 与 token_hash）
            boolean updated = store.updateMetadata(new AccessTokenMetadataUpdate(
                    id, "Updated Viewer", Set.of(JobPermission.READ), Set.of("demo"),
                    false, "updated desc", null, "server-admin", nowMs + 10_000L));
            assertThat(updated).isTrue();
            assertThat(store.findById(id)).get().satisfies(rec -> {
                assertThat(rec.displayName()).isEqualTo("Updated Viewer");
                assertThat(rec.expiresAt()).isNull();
                assertThat(rec.allowedWorkerGroups()).containsExactly("demo");
            });

            // 5 分钟节流窗口写入
            long throttleMs = 5L * 60L * 1000L;
            assertThat(store.touchLastUsedAt(id, nowMs + 20_000L, nowMs + 20_000L - throttleMs)).isTrue();
            assertThat(store.touchLastUsedAt(id, nowMs + 60_000L, nowMs + 60_000L - throttleMs)).isFalse();
            assertThat(store.touchLastUsedAt(id, nowMs + 20_000L + throttleMs, nowMs + 20_000L)).isTrue();

            // 永久吊销后不可重复吊销且不可再编辑
            assertThat(store.revoke(id, "server-admin", nowMs + 400_000L)).isTrue();
            assertThat(store.revoke(id, "server-admin", nowMs + 401_000L)).isFalse();
            assertThat(store.updateMetadata(new AccessTokenMetadataUpdate(
                    id, "Blocked", Set.of(JobPermission.READ), Set.of(), false, null, null,
                    "server-admin", nowMs + 402_000L))).isFalse();

            PageResult<AccessTokenRecord> revokedPage = store.findPage(
                    new AccessTokenQuery(AccessTokenStatus.REVOKED, null, 1, 20, nowMs + 405_000L));
            assertThat(revokedPage.items()).extracting(AccessTokenRecord::id).contains(id);
        }
    }
}
