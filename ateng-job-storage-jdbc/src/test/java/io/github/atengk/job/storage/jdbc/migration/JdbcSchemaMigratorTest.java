package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.core.exception.SchemaMigrationException;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
    void migratesAllEightTablesWithV001AndV002ColumnsAndChecksums() throws SQLException {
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
                    "ateng_job_worker_node",
                    "ateng_job_calendar",
                    "ateng_job_definition_revision",
                    "ateng_job_workflow",
                    "ateng_job_workflow_revision",
                    "ateng_job_workflow_run",
                    "ateng_job_workflow_node_run"
            );

            assertThat(listColumns(conn, "ateng_job_definition")).contains(
                    "id", "tenant_id", "definition_key", "worker_group", "handler_name",
                    "trigger_type", "trigger_config", "running_count", "max_concurrency", "max_queue_size",
                    "max_retries", "failover_max_retries", "timeout_ms", "consecutive_failures",
                    "last_alert_at", "suppressed_alert_count", "calendar_key", "source", "version",
                    "created_at", "updated_at", "execution_mode",
                    "shard_max_concurrency", "shard_fail_fast", "shard_reduce_on_partial_failure"
            );
            assertThat(listColumns(conn, "ateng_job_execution_active")).contains(
                    "id", "tenant_id", "definition_id", "definition_key", "worker_group",
                    "handler_name", "status", "scheduled_at", "attempt", "lease_owner",
                    "lease_until", "cancel_requested", "biz_key", "active_biz_key_hash",
                    "target_node_id", "parent_execution_id", "execution_kind", "version", "created_at"
            );
            assertThat(listColumns(conn, "ateng_job_execution")).contains(
                    "id", "tenant_id", "definition_id", "definition_key", "worker_group",
                    "handler_name", "trigger_source", "status", "scheduled_at", "started_at",
                    "finished_at", "attempt", "failover_attempts", "biz_key", "params_snapshot",
                    "result_summary", "output_json", "error_code", "error_message", "error_stack", "trace_parent",
                    "target_node_id", "parent_execution_id", "root_execution_id", "created_at", "updated_at",
                    "execution_kind", "shard_index", "shard_total", "shard_dedup_key",
                    "resumed_from_execution_id", "workflow_node_id"
            );
            assertThat(listColumns(conn, "ateng_job_worker_node")).contains(
                    "node_id", "worker_group", "roles_mask", "registered_handlers",
                    "status", "started_at", "last_heartbeat_at", "transport_mode"
            );
            assertThat(listColumns(conn, "ateng_job_calendar")).containsExactlyInAnyOrder(
                    "id", "tenant_id", "calendar_key", "display_name", "description",
                    "zone_id", "rules_json", "updated_by", "version", "created_at", "updated_at"
            );
            assertThat(listColumns(conn, "ateng_job_definition_revision")).containsExactlyInAnyOrder(
                    "id", "tenant_id", "definition_id", "definition_key", "revision_no",
                    "action", "rollback_from_revision", "reason", "operator",
                    "snapshot_json", "diff_summary", "created_at"
            );
            assertThat(listColumns(conn, "ateng_job_workflow")).containsExactlyInAnyOrder(
                    "id", "tenant_id", "workflow_key", "display_name", "description",
                    "dag_json", "trigger_type", "trigger_config", "default_input",
                    "overlapping_policy", "misfire_policy", "misfire_threshold_ms", "failure_policy",
                    "max_concurrency", "max_queue_size", "running_count",
                    "enabled", "next_fire_at", "last_fire_at",
                    "consecutive_failures", "alert_failure_threshold", "alert_cooldown_ms",
                    "last_alert_at", "suppressed_alert_count",
                    "calendar_key", "source", "updated_by", "version", "created_at", "updated_at"
            );
            assertThat(listColumns(conn, "ateng_job_workflow_revision")).containsExactlyInAnyOrder(
                    "id", "tenant_id", "workflow_id", "workflow_key", "revision_no",
                    "action", "rollback_from_revision", "reason", "operator",
                    "snapshot_json", "diff_summary", "created_at"
            );
            assertThat(listColumns(conn, "ateng_job_workflow_run")).containsExactlyInAnyOrder(
                    "id", "tenant_id", "workflow_id", "workflow_key", "trigger_source", "triggered_by",
                    "status", "failure_policy", "scheduled_at", "started_at", "finished_at",
                    "cancel_requested", "biz_key", "active_biz_key_hash",
                    "input_json", "dag_snapshot_json", "resumed_from_run_id",
                    "result_summary", "error_code", "error_message",
                    "version", "created_at", "updated_at"
            );
            assertThat(listColumns(conn, "ateng_job_workflow_node_run")).containsExactlyInAnyOrder(
                    "id", "run_id", "tenant_id", "node_id", "node_type", "status",
                    "definition_key", "execution_id", "reused_from_execution_id", "resume_at",
                    "output_json", "error_code", "error_message",
                    "started_at", "finished_at", "version", "created_at", "updated_at"
            );

            Map<String, String> versions = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT version, checksum, success FROM ateng_job_schema_version ORDER BY version ASC");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assertThat(rs.getString("checksum")).hasSize(64).matches("[0-9a-f]{64}");
                    assertThat(rs.getInt("success")).isEqualTo(1);
                    versions.put(rs.getString("version"), rs.getString("checksum"));
                }
            }
            H2Dialect h2 = new H2Dialect();
            assertThat(versions).containsExactly(
                    Map.entry("V001", JdbcSchemaMigrator.computeChecksum(h2, "V001")),
                    Map.entry("V002", JdbcSchemaMigrator.computeChecksum(h2, "V002")),
                    Map.entry("V003", JdbcSchemaMigrator.computeChecksum(h2, "V003")),
                    Map.entry("V004", JdbcSchemaMigrator.computeChecksum(h2, "V004"))
            );
        }
    }

    @Test
    void upgradesFromV001PreservingLegacyRowsAndMatchesFreshV002Schema() throws SQLException {
        // 路径 1：先仅应用 V001 并写入 M1 存量记录，再平滑升级至 V002
        JdbcDataSource upgradedDs = newH2DataSource();
        ConnectionProvider upgradedProvider = new DataSourceConnectionProvider(upgradedDs);
        H2Dialect h2 = new H2Dialect();
        JdbcSchemaMigrator upgradedMigrator = new JdbcSchemaMigrator(upgradedProvider, h2, FIXED_CLOCK);

        upgradedMigrator.migrateUpTo("V001");
        try (Connection conn = upgradedDs.getConnection()) {
            assertThat(listTables(conn)).doesNotContain("ateng_job_calendar", "ateng_job_definition_revision");
            assertThat(listColumns(conn, "ateng_job_definition")).doesNotContain("execution_mode");
            assertThat(listColumns(conn, "ateng_job_execution")).doesNotContain("execution_kind");
            assertThat(listColumns(conn, "ateng_job_worker_node")).doesNotContain("transport_mode");

            try (Statement st = conn.createStatement()) {
                st.executeUpdate("""
                        INSERT INTO ateng_job_definition (
                            id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                            trigger_type, trigger_config, default_params, params_schema,
                            overlapping_policy, misfire_policy, misfire_threshold_ms,
                            max_concurrency, max_queue_size, running_count,
                            max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                            enabled, next_fire_at, last_fire_at,
                            consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                            calendar_key, source, updated_by, version, created_at, updated_at
                        ) VALUES (
                            'legacy-def-1', 'default', 'legacy-job', 'default', 'legacy-handler', 'Legacy Job', 'v1 desc',
                            'MANUAL', '{}', NULL, NULL,
                            'SKIP', 'IGNORE', 60000,
                            0, 0, 0,
                            0, 5000, 1, 0,
                            1, NULL, NULL,
                            0, 1, 300000, NULL, 0,
                            NULL, 'CODE', 'm1-user', 2, 1000, 1000
                        )
                        """);
                st.executeUpdate("""
                        INSERT INTO ateng_job_execution (
                            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                            trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                            attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                            biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                            trace_parent, target_node_id, parent_execution_id, root_execution_id,
                            created_at, updated_at
                        ) VALUES (
                            'legacy-exec-1', 'default', 'legacy-def-1', 'legacy-job', 'default', 'legacy-handler',
                            'MANUAL', 'm1-user', 'SUCCEEDED', 1000, 1001, 1010,
                            1, 0, 0, 'legacy-node-1', 0,
                            NULL, NULL, 'ok', NULL, NULL, NULL,
                            NULL, NULL, NULL, NULL,
                            1000, 1010
                        )
                        """);
                st.executeUpdate("""
                        INSERT INTO ateng_job_worker_node (
                            node_id, worker_group, host_name, ip_address, roles_mask,
                            registered_handlers, max_concurrency, active_count, status, started_at, last_heartbeat_at
                        ) VALUES (
                            'legacy-node-1', 'default', 'host-1', '127.0.0.1', 7,
                            '["legacy-handler"]', 8, 0, 'ONLINE', 1000, 1500
                        )
                        """);
            }
        }

        // 平滑升级至 V002，并重复调用验证幂等
        upgradedMigrator.migrate();
        upgradedMigrator.migrate();

        DefaultJobJsonCodec codec = new DefaultJobJsonCodec();
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(upgradedProvider, h2, codec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(upgradedProvider, h2, codec);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(upgradedProvider, codec);
        DirectJdbcTransport transport = new DirectJdbcTransport(
                upgradedProvider, h2, new JdbcJobLogStore(upgradedProvider, h2), codec);

        // 1. 存量行默认值自动生效且全部业务字段无损可读
        JobDefinition legacyDef = defStore.findByKey("default", "legacy-job").orElseThrow();
        assertThat(legacyDef.id()).isEqualTo("legacy-def-1");
        assertThat(legacyDef.executionMode()).isEqualTo(ExecutionMode.CLUSTER);
        assertThat(legacyDef.version()).isEqualTo(2L);

        JobExecution legacyExec = execStore.findById("legacy-exec-1").orElseThrow();
        assertThat(legacyExec.executionKind()).isEqualTo(ExecutionKind.STANDARD);
        assertThat(legacyExec.resultSummary()).isEqualTo("ok");

        WorkerNodeInfo legacyNode = nodeStore.findByNodeId("legacy-node-1").orElseThrow();
        assertThat(legacyNode.transportMode()).isEqualTo(WorkerTransportMode.DIRECT_JDBC);
        assertThat(legacyNode.registeredHandlers()).containsExactly("legacy-handler");

        // 2. 新 M2 枚举值（BROADCAST / BROADCAST_PARENT / BROADCAST_CHILD / HTTP_PULL）端到端读写透传
        JobDefinition broadcastDef = new JobDefinition(
                "bc-def-1", "default", "cache-refresh", "default", "cache-refresh",
                "Cache Refresh", null, TriggerType.MANUAL, "{}", null, null,
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L, 0, 0, 0,
                0, 5_000L, 1, 0L, true, null, null,
                0, 1, 300_000L, null, 0, null, DefinitionSource.CONSOLE, "admin",
                0L, 2000L, 2000L, ExecutionMode.BROADCAST
        );
        assertThat(defStore.insertIfAbsent(broadcastDef)).isTrue();
        assertThat(defStore.findByKey("default", "cache-refresh").orElseThrow().executionMode())
                .isEqualTo(ExecutionMode.BROADCAST);

        // 校验 UPDATE 路径完整透传 executionMode 切换（BROADCAST -> CLUSTER -> BROADCAST）
        JobDefinition switchedToCluster = new JobDefinition(
                broadcastDef.id(), broadcastDef.tenantId(), broadcastDef.definitionKey(),
                broadcastDef.workerGroup(), broadcastDef.handlerName(), broadcastDef.displayName(),
                broadcastDef.description(), broadcastDef.triggerType(), broadcastDef.triggerConfig(),
                broadcastDef.defaultParams(), broadcastDef.paramsSchema(), broadcastDef.overlappingPolicy(),
                broadcastDef.misfirePolicy(), broadcastDef.misfireThresholdMs(), broadcastDef.maxConcurrency(),
                broadcastDef.maxQueueSize(), broadcastDef.runningCount(), broadcastDef.maxRetries(),
                broadcastDef.retryBackoffMs(), broadcastDef.failoverMaxRetries(), broadcastDef.timeoutMs(),
                broadcastDef.enabled(), broadcastDef.nextFireAt(), broadcastDef.lastFireAt(),
                broadcastDef.consecutiveFailures(), broadcastDef.alertFailureThreshold(),
                broadcastDef.alertCooldownMs(), broadcastDef.lastAlertAt(), broadcastDef.suppressedAlertCount(),
                broadcastDef.calendarKey(), broadcastDef.source(), "admin", 1L, 2000L, 2100L,
                ExecutionMode.CLUSTER
        );
        assertThat(defStore.update(switchedToCluster, 0L)).isTrue();
        assertThat(defStore.findByKey("default", "cache-refresh").orElseThrow().executionMode())
                .isEqualTo(ExecutionMode.CLUSTER);

        JobExecution parentExec = new JobExecution(
                "bc-parent-1", "default", "bc-def-1", "cache-refresh", "default", "cache-refresh",
                TriggerSource.MANUAL, "admin", JobExecutionStatus.RUNNING, 2000L, 2000L, null,
                1, 0, 0, null, false, null, null, null, null, null, null,
                null, null, null, "bc-parent-1", 2000L, 2000L, ExecutionKind.BROADCAST_PARENT
        );
        JobExecution childExec = new JobExecution(
                "bc-child-1", "default", "bc-def-1", "cache-refresh", "default", "cache-refresh",
                TriggerSource.MANUAL, "admin", JobExecutionStatus.PENDING, 2000L, null, null,
                1, 0, 0, null, false, null, null, null, null, null, null,
                null, "remote-node-1", "bc-parent-1", "bc-parent-1", 2001L, 2001L, ExecutionKind.BROADCAST_CHILD
        );
        execStore.enqueue(parentExec, null);
        execStore.enqueue(childExec, null);
        assertThat(execStore.findById("bc-parent-1").orElseThrow().executionKind())
                .isEqualTo(ExecutionKind.BROADCAST_PARENT);
        assertThat(execStore.findById("bc-child-1").orElseThrow().executionKind())
                .isEqualTo(ExecutionKind.BROADCAST_CHILD);

        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "remote-node-1", "default", "remote-host", "10.0.0.2", 2,
                List.of("cache-refresh"), 16, 1, 2000L, 2500L, WorkerTransportMode.HTTP_PULL
        ));
        assertThat(nodeStore.findByNodeId("remote-node-1").orElseThrow().transportMode())
                .isEqualTo(WorkerTransportMode.HTTP_PULL);
        // 校验节点心跳 UPDATE 路径透传 transportMode 变更
        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "legacy-node-1", "default", "host-1", "127.0.0.1", 7,
                List.of("legacy-handler"), 8, 1, 1000L, 2600L, WorkerTransportMode.HTTP_PULL
        ));
        assertThat(nodeStore.findByNodeId("legacy-node-1").orElseThrow().transportMode())
                .isEqualTo(WorkerTransportMode.HTTP_PULL);

        // 3. 验证两张新表的唯一约束（ateng_job_calendar 与 ateng_job_definition_revision）
        try (Connection conn = upgradedDs.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("""
                    INSERT INTO ateng_job_calendar (
                        id, tenant_id, calendar_key, display_name, description,
                        zone_id, rules_json, updated_by, version, created_at, updated_at
                    ) VALUES (
                        'cal-1', 'global', 'cn-holidays', '法定节假日', '2026',
                        'Asia/Shanghai', '{"excludedDates":["2026-01-01"]}', 'admin', 0, 2000, 2000
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_calendar (
                        id, tenant_id, calendar_key, display_name, description,
                        zone_id, rules_json, updated_by, version, created_at, updated_at
                    ) VALUES (
                        'cal-2', 'global', 'cn-holidays', '重复日历', NULL,
                        'Asia/Shanghai', '{}', 'admin', 0, 2001, 2001
                    )
                    """)).isInstanceOf(SQLException.class);

            st.executeUpdate("""
                    INSERT INTO ateng_job_definition_revision (
                        id, tenant_id, definition_id, definition_key, revision_no,
                        action, rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
                    ) VALUES (
                        'rev-1', 'default', 'bc-def-1', 'cache-refresh', 1,
                        'CREATE', NULL, '初始化', 'admin', '{}', '[]', 2000
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_definition_revision (
                        id, tenant_id, definition_id, definition_key, revision_no,
                        action, rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
                    ) VALUES (
                        'rev-2', 'default', 'bc-def-1', 'cache-refresh', 1,
                        'UPDATE', NULL, '重复版本号', 'admin', '{}', '[]', 2001
                    )
                    """)).isInstanceOf(SQLException.class);
        }

        // 路径 2：全新空库直接从 V001 连续迁移至 V002，表与列结构必须与升级路径完全一致
        JdbcDataSource freshDs = newH2DataSource();
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(freshDs), h2, FIXED_CLOCK).migrate();

        try (Connection upgradedConn = upgradedDs.getConnection();
             Connection freshConn = freshDs.getConnection()) {
            assertThat(snapshotSchema(upgradedConn)).isEqualTo(snapshotSchema(freshConn));
            assertThat(listIndexes(upgradedConn, "ateng_job_execution")).contains("idx_ateng_job_exec_parent");
            assertThat(listIndexes(freshConn, "ateng_job_execution")).contains("idx_ateng_job_exec_parent");
            assertThat(listIndexes(upgradedConn, "ateng_job_definition_revision")).contains("idx_ateng_job_def_rev_key");
            assertThat(listIndexes(freshConn, "ateng_job_definition_revision")).contains("idx_ateng_job_def_rev_key");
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
            assertThat(rs.getInt(1)).isEqualTo(4);
        }
    }

    @Test
    void upgradesFromV002ToV003PreservingLegacyRowsAndEnforcingWorkflowAndShardConstraints() throws SQLException {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        H2Dialect h2 = new H2Dialect();
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, h2, FIXED_CLOCK);

        // 先停留至 V002，写入在途广播子任务与普通任务热/冷表记录后平滑升级至 V003
        migrator.migrateUpTo("V002");
        try (Connection conn = ds.getConnection()) {
            assertThat(listTables(conn)).doesNotContain(
                    "ateng_job_workflow",
                    "ateng_job_workflow_revision",
                    "ateng_job_workflow_run",
                    "ateng_job_workflow_node_run"
            );
            assertThat(listColumns(conn, "ateng_job_execution")).doesNotContain("output_json", "shard_dedup_key");
            assertThat(listColumns(conn, "ateng_job_execution_active")).doesNotContain("parent_execution_id", "execution_kind");

            try (Statement st = conn.createStatement()) {
                st.executeUpdate("""
                        INSERT INTO ateng_job_execution (
                            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                            trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                            attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                            biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                            trace_parent, target_node_id, parent_execution_id, root_execution_id, execution_kind,
                            created_at, updated_at
                        ) VALUES (
                            'v2-inflight-bc-child', 'default', 'def-bc', 'bc-job', 'default', 'bc-job',
                            'MANUAL', 'ops', 'PENDING', 2000, NULL, NULL,
                            1, 0, 0, NULL, 0,
                            NULL, NULL, NULL, NULL, NULL, NULL,
                            NULL, 'node-1', 'v2-bc-parent', 'v2-bc-parent', 'BROADCAST_CHILD',
                            2000, 2000
                        )
                        """);
                st.executeUpdate("""
                        INSERT INTO ateng_job_execution_active (
                            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                            status, scheduled_at, attempt, cancel_requested, target_node_id, version, created_at
                        ) VALUES (
                            'v2-inflight-bc-child', 'default', 'def-bc', 'bc-job', 'default', 'bc-job',
                            'PENDING', 2000, 1, 0, 'node-1', 0, 2000
                        )
                        """);
                st.executeUpdate("""
                        INSERT INTO ateng_job_execution (
                            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                            trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                            attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                            biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                            trace_parent, target_node_id, parent_execution_id, root_execution_id, execution_kind,
                            created_at, updated_at
                        ) VALUES (
                            'v2-inflight-std', 'default', 'def-std', 'std-job', 'default', 'std-job',
                            'MANUAL', 'ops', 'PENDING', 2001, NULL, NULL,
                            1, 0, 0, NULL, 0,
                            NULL, NULL, NULL, NULL, NULL, NULL,
                            NULL, NULL, NULL, NULL, 'STANDARD',
                            2001, 2001
                        )
                        """);
                st.executeUpdate("""
                        INSERT INTO ateng_job_execution_active (
                            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                            status, scheduled_at, attempt, cancel_requested, target_node_id, version, created_at
                        ) VALUES (
                            'v2-inflight-std', 'default', 'def-std', 'std-job', 'default', 'std-job',
                            'PENDING', 2001, 1, 0, NULL, 0, 2001
                        )
                        """);
            }
        }

        migrator.migrate();
        migrator.migrate();

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 验证 V003 自动从冷表回填在途活跃行的 parent_execution_id 与 execution_kind
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT parent_execution_id, execution_kind FROM ateng_job_execution_active WHERE id = ?")) {
                ps.setString(1, "v2-inflight-bc-child");
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("parent_execution_id")).isEqualTo("v2-bc-parent");
                    assertThat(rs.getString("execution_kind")).isEqualTo("BROADCAST_CHILD");
                }
                ps.setString(1, "v2-inflight-std");
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("parent_execution_id")).isNull();
                    assertThat(rs.getString("execution_kind")).isEqualTo("STANDARD");
                }
            }
            // 验证单列可空 active_biz_key_hash 在工作流运行表中允许多行 NULL 并拒绝重复非空值
            st.executeUpdate("""
                    INSERT INTO ateng_job_workflow (
                        id, tenant_id, workflow_key, display_name, description,
                        dag_json, trigger_type, trigger_config, default_input,
                        overlapping_policy, misfire_policy, misfire_threshold_ms, failure_policy,
                        max_concurrency, max_queue_size, running_count,
                        enabled, next_fire_at, last_fire_at,
                        consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                        calendar_key, source, updated_by, version, created_at, updated_at
                    ) VALUES (
                        'wf-1', 'default', 'order-flow', 'Order Flow', NULL,
                        '{"nodes":[],"edges":[]}', 'MANUAL', '{}', NULL,
                        'SKIP', 'IGNORE', 60000, 'FAIL_FAST',
                        0, 0, 0,
                        1, NULL, NULL,
                        0, 1, 300000, NULL, 0,
                        NULL, 'API', 'admin', 0, 1000, 1000
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_workflow (
                        id, tenant_id, workflow_key, display_name, description,
                        dag_json, trigger_type, trigger_config, default_input,
                        overlapping_policy, misfire_policy, misfire_threshold_ms, failure_policy,
                        max_concurrency, max_queue_size, running_count,
                        enabled, next_fire_at, last_fire_at,
                        consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                        calendar_key, source, updated_by, version, created_at, updated_at
                    ) VALUES (
                        'wf-2', 'default', 'order-flow', 'Dup Flow', NULL,
                        '{"nodes":[],"edges":[]}', 'MANUAL', '{}', NULL,
                        'SKIP', 'IGNORE', 60000, 'FAIL_FAST',
                        0, 0, 0,
                        1, NULL, NULL,
                        0, 1, 300000, NULL, 0,
                        NULL, 'API', 'admin', 0, 1001, 1001
                    )
                    """)).isInstanceOf(SQLException.class);

            st.executeUpdate("""
                    INSERT INTO ateng_job_workflow_run (
                        id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
                        status, failure_policy, scheduled_at, started_at, finished_at,
                        cancel_requested, biz_key, active_biz_key_hash,
                        input_json, dag_snapshot_json, resumed_from_run_id,
                        result_summary, error_code, error_message,
                        version, created_at, updated_at
                    ) VALUES (
                        'wfr-null-1', 'default', 'wf-1', 'order-flow', 'MANUAL', 'admin',
                        'RUNNING', 'FAIL_FAST', 1000, 1000, NULL,
                        0, NULL, NULL,
                        NULL, '{"nodes":[],"edges":[]}', NULL,
                        NULL, NULL, NULL,
                        0, 1000, 1000
                    )
                    """);
            st.executeUpdate("""
                    INSERT INTO ateng_job_workflow_run (
                        id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
                        status, failure_policy, scheduled_at, started_at, finished_at,
                        cancel_requested, biz_key, active_biz_key_hash,
                        input_json, dag_snapshot_json, resumed_from_run_id,
                        result_summary, error_code, error_message,
                        version, created_at, updated_at
                    ) VALUES (
                        'wfr-null-2', 'default', 'wf-1', 'order-flow', 'MANUAL', 'admin',
                        'RUNNING', 'FAIL_FAST', 1001, 1001, NULL,
                        0, NULL, NULL,
                        NULL, '{"nodes":[],"edges":[]}', NULL,
                        NULL, NULL, NULL,
                        0, 1001, 1001
                    )
                    """);
            st.executeUpdate("""
                    INSERT INTO ateng_job_workflow_run (
                        id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
                        status, failure_policy, scheduled_at, started_at, finished_at,
                        cancel_requested, biz_key, active_biz_key_hash,
                        input_json, dag_snapshot_json, resumed_from_run_id,
                        result_summary, error_code, error_message,
                        version, created_at, updated_at
                    ) VALUES (
                        'wfr-biz-1', 'default', 'wf-1', 'order-flow', 'API', 'admin',
                        'RUNNING', 'FAIL_FAST', 1002, 1002, NULL,
                        0, 'biz-1', 'b' || REPEAT('0', 63),
                        NULL, '{"nodes":[],"edges":[]}', NULL,
                        NULL, NULL, NULL,
                        0, 1002, 1002
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_workflow_run (
                        id, tenant_id, workflow_id, workflow_key, trigger_source, triggered_by,
                        status, failure_policy, scheduled_at, started_at, finished_at,
                        cancel_requested, biz_key, active_biz_key_hash,
                        input_json, dag_snapshot_json, resumed_from_run_id,
                        result_summary, error_code, error_message,
                        version, created_at, updated_at
                    ) VALUES (
                        'wfr-biz-2', 'default', 'wf-1', 'order-flow', 'API', 'admin',
                        'RUNNING', 'FAIL_FAST', 1003, 1003, NULL,
                        0, 'biz-1', 'b' || REPEAT('0', 63),
                        NULL, '{"nodes":[],"edges":[]}', NULL,
                        NULL, NULL, NULL,
                        0, 1003, 1003
                    )
                    """)).isInstanceOf(SQLException.class);

            // 验证 ateng_job_workflow_node_run 联合唯一约束 (run_id, node_id)
            st.executeUpdate("""
                    INSERT INTO ateng_job_workflow_node_run (
                        id, run_id, tenant_id, node_id, node_type, status,
                        definition_key, execution_id, reused_from_execution_id, resume_at,
                        output_json, error_code, error_message,
                        started_at, finished_at, version, created_at, updated_at
                    ) VALUES (
                        'nr-1', 'wfr-null-1', 'default', 'node-a', 'TASK', 'PENDING',
                        'job-a', NULL, NULL, NULL,
                        NULL, NULL, NULL,
                        NULL, NULL, 0, 1000, 1000
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_workflow_node_run (
                        id, run_id, tenant_id, node_id, node_type, status,
                        definition_key, execution_id, reused_from_execution_id, resume_at,
                        output_json, error_code, error_message,
                        started_at, finished_at, version, created_at, updated_at
                    ) VALUES (
                        'nr-2', 'wfr-null-1', 'default', 'node-a', 'TASK', 'PENDING',
                        'job-a', NULL, NULL, NULL,
                        NULL, NULL, NULL,
                        NULL, NULL, 0, 1001, 1001
                    )
                    """)).isInstanceOf(SQLException.class);

            // 验证关键索引存在
            assertThat(listIndexes(conn, "ateng_job_execution"))
                    .contains("idx_ateng_job_exec_parent_shard", "uk_ateng_job_exec_shard_dedup", "idx_ateng_job_exec_root");
            assertThat(listIndexes(conn, "ateng_job_execution_active"))
                    .contains("idx_ateng_job_active_parent");
            assertThat(listIndexes(conn, "ateng_job_workflow"))
                    .contains("idx_ateng_job_wf_scan", "idx_ateng_job_wf_calendar");
            assertThat(listIndexes(conn, "ateng_job_workflow_node_run"))
                    .contains("idx_ateng_job_wf_node_delay", "idx_ateng_job_wf_node_exec");
        }
    }

    @Test
    void failsFastWhenV003StoredChecksumDoesNotMatchScript() throws SQLException {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, FIXED_CLOCK);
        migrator.migrate();

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE ateng_job_schema_version SET checksum = ? WHERE version = 'V003'")) {
            ps.setString(1, "c".repeat(64));
            ps.executeUpdate();
        }

        assertThatThrownBy(migrator::migrate)
                .isInstanceOf(SchemaMigrationException.class)
                .hasMessageContaining("V003")
                .hasMessageContaining("校验和不匹配");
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

    @Test
    void failsFastWhenV002StoredChecksumDoesNotMatchScript() throws SQLException {
        JdbcDataSource ds = newH2DataSource();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, FIXED_CLOCK);
        migrator.migrate();

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE ateng_job_schema_version SET checksum = ? WHERE version = 'V002'")) {
            ps.setString(1, "f".repeat(64));
            ps.executeUpdate();
        }

        assertThatThrownBy(migrator::migrate)
                .isInstanceOf(SchemaMigrationException.class)
                .hasMessageContaining("V002")
                .hasMessageContaining("校验和不匹配");
    }

    private Map<String, Set<String>> snapshotSchema(Connection conn) throws SQLException {
        Map<String, Set<String>> schema = new TreeMap<>();
        for (String table : listTables(conn)) {
            if (table.startsWith("ateng_job_")) {
                schema.put(table, listColumns(conn, table));
            }
        }
        return schema;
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

    private Set<String> listIndexes(Connection conn, String tableName) throws SQLException {
        Set<String> result = new HashSet<>();
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getIndexInfo(null, null, tableName.toUpperCase(), false, false)) {
            while (rs.next()) {
                String indexName = rs.getString("INDEX_NAME");
                if (indexName != null) {
                    result.add(indexName.toLowerCase());
                }
            }
        }
        return result;
    }
}
