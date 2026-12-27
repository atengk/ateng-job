package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.core.exception.SchemaMigrationException;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JdbcSchemaMigrator} 在真实 H2 数据库上的幂等建表、预留列、唯一约束与并发启动测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JdbcSchemaMigratorTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-27T02:30:00Z"), ZoneOffset.UTC);

    private JdbcDataSource newH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void migratesAllSixTablesWithReservedColumnsAndChecksum() throws SQLException {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, FIXED_CLOCK);

        migrator.migrate();

        try (Connection conn = ds.getConnection()) {
            Set<String> tables = listTables(conn);
            assertThat(tables).contains(
                    "ateng_job_schema_version",
                    "ateng_job_definition",
                    "ateng_job_execution_active",
                    "ateng_job_execution",
                    "ateng_job_execution_log",
                    "ateng_job_worker_node"
            );

            assertThat(listColumns(conn, "ateng_job_definition")).contains(
                    "id", "tenant_id", "definition_key", "worker_group", "handler_name",
                    "trigger_type", "trigger_config", "running_count", "max_concurrency", "max_queue_size",
                    "max_retries", "failover_max_retries", "timeout_ms", "consecutive_failures",
                    "last_alert_at", "suppressed_alert_count", "calendar_key", "source", "version",
                    "created_at", "updated_at"
            );
            assertThat(listColumns(conn, "ateng_job_execution_active")).contains(
                    "id", "tenant_id", "definition_id", "definition_key", "worker_group",
                    "handler_name", "status", "scheduled_at", "attempt", "lease_owner",
                    "lease_until", "cancel_requested", "biz_key", "active_biz_key_hash",
                    "target_node_id", "version", "created_at"
            );
            assertThat(listColumns(conn, "ateng_job_execution")).contains(
                    "id", "tenant_id", "definition_id", "definition_key", "worker_group",
                    "handler_name", "trigger_source", "status", "scheduled_at", "started_at",
                    "finished_at", "attempt", "failover_attempts", "biz_key", "params_snapshot",
                    "result_summary", "error_code", "error_message", "error_stack", "trace_parent",
                    "target_node_id", "parent_execution_id", "root_execution_id", "created_at", "updated_at"
            );

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT version, checksum, success FROM ateng_job_schema_version");
                 ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("version")).isEqualTo("V001");
                assertThat(rs.getString("checksum")).hasSize(64).matches("[0-9a-f]{64}");
                assertThat(rs.getInt("success")).isEqualTo(1);
                assertThat(rs.next()).isFalse();
            }
        }
    }

    @Test
    void activeBizKeyHashAllowsMultipleNullsAndRejectsDuplicateNonNull() throws SQLException {
        JdbcDataSource ds = newH2DataSource();
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), FIXED_CLOCK);
        migrator.migrate();

        try (Connection conn = ds.getConnection()) {
            insertActiveRow(conn, "id-1", null);
            insertActiveRow(conn, "id-2", null);
            insertActiveRow(conn, "id-3", "a".repeat(64));

            assertThatThrownBy(() -> insertActiveRow(conn, "id-4", "a".repeat(64)))
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test
    void repeatedAndConcurrentMigrationsAreIdempotent() throws Exception {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, FIXED_CLOCK);
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    migrator.migrate();
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // 再次顺序重复执行同样幂等
        new JdbcSchemaMigrator(provider, FIXED_CLOCK).migrate();

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM ateng_job_schema_version");
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    @Test
    void failsFastWhenStoredChecksumDoesNotMatchScript() throws SQLException {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, FIXED_CLOCK);
        migrator.migrate();

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE ateng_job_schema_version SET checksum = ? WHERE version = 'V001'")) {
            ps.setString(1, "0".repeat(64));
            ps.executeUpdate();
        }

        assertThatThrownBy(migrator::migrate)
                .isInstanceOf(SchemaMigrationException.class)
                .hasMessageContaining("校验和不匹配");
    }

    private void insertActiveRow(Connection conn, String id, String activeBizKeyHash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ateng_job_execution_active ("
                        + "id, tenant_id, definition_id, definition_key, worker_group, handler_name, "
                        + "status, scheduled_at, attempt, cancel_requested, active_biz_key_hash, version, created_at"
                        + ") VALUES (?, 'default', 'def-1', 'demo', 'default', 'demo', 'PENDING', 1000, 1, 0, ?, 0, 1000)")) {
            ps.setString(1, id);
            ps.setString(2, activeBizKeyHash);
            ps.executeUpdate();
        }
    }

    private Set<String> listTables(Connection conn) throws SQLException {
        Set<String> result = new HashSet<>();
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(null, null, null, new String[]{"TABLE"})) {
            while (rs.next()) {
                result.add(rs.getString("TABLE_NAME").toLowerCase());
            }
        }
        return result;
    }

    private Set<String> listColumns(Connection conn, String tableName) throws SQLException {
        Set<String> result = new HashSet<>();
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getColumns(null, null, tableName.toUpperCase(), null)) {
            while (rs.next()) {
                result.add(rs.getString("COLUMN_NAME").toLowerCase());
            }
        }
        return result;
    }
}
