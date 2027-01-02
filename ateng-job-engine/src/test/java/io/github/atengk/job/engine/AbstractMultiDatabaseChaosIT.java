package io.github.atengk.job.engine;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.RetentionCleanupResult;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.clock.JdbcDatabaseTimeSource;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcDefinitionRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcExclusionCalendarStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRunStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Testcontainers 真实多库并发抢占与混沌测试抽象基类（PostgreSQL / MySQL 8 / MariaDB 共用同一契约矩阵）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
abstract class AbstractMultiDatabaseChaosIT {

    protected final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    protected HikariDataSource dataSource;
    protected ThreadBoundConnectionProvider provider;
    protected SqlDialect dialect;

    protected abstract String jdbcUrl();

    protected abstract String username();

    protected abstract String password();

    protected abstract String expectedDialectName();

    protected abstract SqlDialect.ClaimStrategy expectedClaimStrategy();

    protected abstract SqlDialect.ActiveInsertConflictStrategy expectedConflictStrategy();

    @BeforeEach
    void setUpDatabase() {
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(jdbcUrl());
        hikari.setUsername(username());
        hikari.setPassword(password());
        hikari.setMaximumPoolSize(20);
        hikari.setMinimumIdle(2);
        this.dataSource = new HikariDataSource(hikari);
        this.provider = new ThreadBoundConnectionProvider(this.dataSource);
        this.dialect = DialectDetector.detect(this.provider);

        // 先执行两次导出 DDL 验证幂等，再跑迁移器核对 SHA-256 校验和与全表存在性
        String ddl = SchemaDdlExporter.exportDdl(this.dialect);
        executeSqlScript(this.provider, ddl);
        executeSqlScript(this.provider, ddl);
        new JdbcSchemaMigrator(this.provider, this.dialect, Clock.systemUTC()).migrate();
        truncateAllAtengTables();
    }

    @AfterEach
    void tearDownDatabase() {
        if (this.dataSource != null) {
            this.dataSource.close();
        }
    }

    @Test
    void verifiesDialectAutoMigrateDisabledIdempotentDdlAndDatabaseClock() {
        assertThat(dialect.name()).isEqualTo(expectedDialectName());
        assertThat(dialect.claimStrategy()).isEqualTo(expectedClaimStrategy());
        assertThat(dialect.activeInsertConflictStrategy()).isEqualTo(expectedConflictStrategy());

        // 验证 auto-migrate=false 零连接零 DDL
        ConnectionProvider forbidConnection = new ConnectionProvider() {
            @Override
            public Connection getConnection() {
                throw new AssertionError("auto-migrate=false 时严禁访问数据库");
            }

            @Override
            public void releaseConnection(Connection connection) {
            }
        };
        new JdbcSchemaMigrator(forbidConnection, dialect, Clock.systemUTC(), SchemaMigrationConfig.disabled())
                .migrate();

        long dbNowMs = new JdbcDatabaseTimeSource(provider, dialect).currentTimeMillis();
        assertThat(Math.abs(dbNowMs - System.currentTimeMillis())).isLessThan(60_000L);
    }

    @Test
    void upgradesFromV001PreservingLegacyDataAndMatchesFreshV002Schema() throws Exception {
        dropAllAtengTables();
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(provider, dialect, Clock.systemUTC());

        // 路径 1：先仅迁移至 V001 并写入存量 M1 数据，再平滑升级至 V002
        migrator.migrateUpTo("V001");
        Map<String, Set<String>> v1Schema = snapshotAtengSchema();
        assertThat(v1Schema).doesNotContainKeys("ateng_job_calendar", "ateng_job_definition_revision");
        assertThat(v1Schema.get("ateng_job_definition")).doesNotContain("execution_mode");
        assertThat(v1Schema.get("ateng_job_execution")).doesNotContain("execution_kind");
        assertThat(v1Schema.get("ateng_job_worker_node")).doesNotContain("transport_mode");

        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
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
                        'tc-legacy-def', 'default', 'tc-legacy-job', 'default', 'tc-legacy-handler', 'TC Legacy', 'm1',
                        'MANUAL', '{}', NULL, NULL,
                        'SKIP', 'IGNORE', 60000,
                        0, 0, 0,
                        0, 5000, 1, 0,
                        1, NULL, NULL,
                        0, 1, 300000, NULL, 0,
                        NULL, 'CODE', 'dba-m1', 3, 1000, 1000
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
                        'tc-legacy-exec', 'default', 'tc-legacy-def', 'tc-legacy-job', 'default', 'tc-legacy-handler',
                        'MANUAL', 'dba-m1', 'SUCCEEDED', 1000, 1002, 1015,
                        1, 0, 0, 'tc-legacy-node', 0,
                        NULL, NULL, 'legacy-ok', NULL, NULL, NULL,
                        NULL, NULL, NULL, NULL,
                        1000, 1015
                    )
                    """);
            st.executeUpdate("""
                    INSERT INTO ateng_job_worker_node (
                        node_id, worker_group, host_name, ip_address, roles_mask,
                        registered_handlers, max_concurrency, active_count, status, started_at, last_heartbeat_at
                    ) VALUES (
                        'tc-legacy-node', 'default', 'host-m1', '10.0.0.1', 7,
                        '["tc-legacy-handler"]', 8, 0, 'ONLINE', 1000, 1500
                    )
                    """);
        }

        // 先升级至 V002 并写入在途广播子任务热/冷表记录，验证 V003 自动回填热表 parent_execution_id / execution_kind
        migrator.migrateUpTo("V002");
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("""
                    INSERT INTO ateng_job_execution (
                        id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                        trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                        attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                        biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                        trace_parent, target_node_id, parent_execution_id, root_execution_id, execution_kind,
                        created_at, updated_at
                    ) VALUES (
                        'tc-v2-inflight-child', 'default', 'tc-legacy-def', 'tc-legacy-job', 'default', 'tc-legacy-handler',
                        'MANUAL', 'dba-m2', 'PENDING', 1500, NULL, NULL,
                        1, 0, 0, NULL, 0,
                        NULL, NULL, NULL, NULL, NULL, NULL,
                        NULL, 'tc-legacy-node', 'tc-v2-parent', 'tc-v2-parent', 'BROADCAST_CHILD',
                        1500, 1500
                    )
                    """);
            st.executeUpdate("""
                    INSERT INTO ateng_job_execution_active (
                        id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                        status, scheduled_at, attempt, cancel_requested, target_node_id, version, created_at
                    ) VALUES (
                        'tc-v2-inflight-child', 'default', 'tc-legacy-def', 'tc-legacy-job', 'default', 'tc-legacy-handler',
                        'PENDING', 1500, 1, 0, 'tc-legacy-node', 0, 1500
                    )
                    """);
        }

        // 平滑升级 V002 -> V003 -> V004 并重复调用确认幂等
        migrator.migrate();
        migrator.migrate();

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT parent_execution_id, execution_kind FROM ateng_job_execution_active WHERE id = ?")) {
            ps.setString(1, "tc-v2-inflight-child");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("parent_execution_id")).isEqualTo("tc-v2-parent");
                assertThat(rs.getString("execution_kind")).isEqualTo("BROADCAST_CHILD");
            }
        }

        // 核验版本账本 V001..V004 校验和完全一致
        Map<String, String> recordedVersions = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT version, checksum, success FROM ateng_job_schema_version ORDER BY version ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                assertThat(rs.getInt("success")).isEqualTo(1);
                recordedVersions.put(rs.getString("version"), rs.getString("checksum"));
            }
        }
        assertThat(recordedVersions).containsExactly(
                Map.entry("V001", JdbcSchemaMigrator.computeChecksum(dialect, "V001")),
                Map.entry("V002", JdbcSchemaMigrator.computeChecksum(dialect, "V002")),
                Map.entry("V003", JdbcSchemaMigrator.computeChecksum(dialect, "V003")),
                Map.entry("V004", JdbcSchemaMigrator.computeChecksum(dialect, "V004"))
        );

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(provider, jsonCodec);
        DirectJdbcTransport transport = new DirectJdbcTransport(
                provider, dialect, new JdbcJobLogStore(provider, dialect), jsonCodec);

        // 1. 存量数据无损可读且 M2 默认值自动生效
        JobDefinition legacyDef = defStore.findByKey("default", "tc-legacy-job").orElseThrow();
        assertThat(legacyDef.executionMode()).isEqualTo(ExecutionMode.CLUSTER);
        assertThat(legacyDef.version()).isEqualTo(3L);
        assertThat(execStore.findById("tc-legacy-exec").orElseThrow().executionKind())
                .isEqualTo(ExecutionKind.STANDARD);
        WorkerNodeInfo legacyNode = nodeStore.findByNodeId("tc-legacy-node").orElseThrow();
        assertThat(legacyNode.transportMode()).isEqualTo(WorkerTransportMode.DIRECT_JDBC);

        // 2. 新 M2 枚举值完整持久化与读回
        JobDefinition bcDef = new JobDefinition(
                "tc-bc-def", "default", "tc-bc-job", "default", "tc-bc-handler",
                "TC Broadcast", null, TriggerType.MANUAL, "{}", null, null,
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L, 0, 0, 0,
                0, 5_000L, 1, 0L, true, null, null,
                0, 1, 300_000L, null, 0, null, DefinitionSource.CONSOLE, "admin",
                0L, 2000L, 2000L, ExecutionMode.BROADCAST
        );
        assertThat(defStore.insertIfAbsent(bcDef)).isTrue();
        assertThat(defStore.findByKey("default", "tc-bc-job").orElseThrow().executionMode())
                .isEqualTo(ExecutionMode.BROADCAST);

        // 校验定义 UPDATE 路径透传 executionMode
        JobDefinition updatedBcDef = new JobDefinition(
                bcDef.id(), bcDef.tenantId(), bcDef.definitionKey(),
                bcDef.workerGroup(), bcDef.handlerName(), bcDef.displayName(),
                bcDef.description(), bcDef.triggerType(), bcDef.triggerConfig(),
                bcDef.defaultParams(), bcDef.paramsSchema(), bcDef.overlappingPolicy(),
                bcDef.misfirePolicy(), bcDef.misfireThresholdMs(), bcDef.maxConcurrency(),
                bcDef.maxQueueSize(), bcDef.runningCount(), bcDef.maxRetries(),
                bcDef.retryBackoffMs(), bcDef.failoverMaxRetries(), bcDef.timeoutMs(),
                bcDef.enabled(), bcDef.nextFireAt(), bcDef.lastFireAt(),
                bcDef.consecutiveFailures(), bcDef.alertFailureThreshold(),
                bcDef.alertCooldownMs(), bcDef.lastAlertAt(), bcDef.suppressedAlertCount(),
                bcDef.calendarKey(), bcDef.source(), "admin", 1L, 2000L, 2100L,
                ExecutionMode.CLUSTER
        );
        assertThat(defStore.update(updatedBcDef, 0L)).isTrue();
        assertThat(defStore.findByKey("default", "tc-bc-job").orElseThrow().executionMode())
                .isEqualTo(ExecutionMode.CLUSTER);

        JobExecution parentExec = new JobExecution(
                "tc-bc-parent", "default", "tc-bc-def", "tc-bc-job", "default", "tc-bc-handler",
                TriggerSource.MANUAL, "admin", JobExecutionStatus.RUNNING, 2000L, 2000L, null,
                1, 0, 0, null, false, null, null, null, null, null, null,
                null, null, null, "tc-bc-parent", 2000L, 2000L, ExecutionKind.BROADCAST_PARENT
        );
        JobExecution childExec = new JobExecution(
                "tc-bc-child", "default", "tc-bc-def", "tc-bc-job", "default", "tc-bc-handler",
                TriggerSource.MANUAL, "admin", JobExecutionStatus.PENDING, 2000L, null, null,
                1, 0, 0, null, false, null, null, null, null, null, null,
                null, "tc-http-node", "tc-bc-parent", "tc-bc-parent", 2001L, 2001L, ExecutionKind.BROADCAST_CHILD
        );
        execStore.enqueue(parentExec, null);
        execStore.enqueue(childExec, null);
        assertThat(execStore.findById("tc-bc-parent").orElseThrow().executionKind())
                .isEqualTo(ExecutionKind.BROADCAST_PARENT);
        assertThat(execStore.findById("tc-bc-child").orElseThrow().executionKind())
                .isEqualTo(ExecutionKind.BROADCAST_CHILD);

        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "tc-http-node", "default", "remote-host", "10.0.0.9", 2,
                List.of("tc-bc-handler"), 16, 0, 2000L, 2500L, WorkerTransportMode.HTTP_PULL
        ));
        assertThat(nodeStore.findByNodeId("tc-http-node").orElseThrow().transportMode())
                .isEqualTo(WorkerTransportMode.HTTP_PULL);
        // 校验已有节点心跳 UPDATE 路径透传 transportMode 变更
        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "tc-legacy-node", "default", "host-m1", "10.0.0.1", 7,
                List.of("tc-legacy-handler"), 8, 1, 1000L, 2600L, WorkerTransportMode.HTTP_PULL
        ));
        assertThat(nodeStore.findByNodeId("tc-legacy-node").orElseThrow().transportMode())
                .isEqualTo(WorkerTransportMode.HTTP_PULL);

        // 3. 验证两张新表（ateng_job_calendar 与 ateng_job_definition_revision）唯一约束生效
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("""
                    INSERT INTO ateng_job_calendar (
                        id, tenant_id, calendar_key, display_name, description,
                        zone_id, rules_json, updated_by, version, created_at, updated_at
                    ) VALUES (
                        'tc-cal-1', 'global', 'cn-holidays', '法定节假日', '2026',
                        'Asia/Shanghai', '{"excludedDates":["2026-01-01"]}', 'admin', 0, 2000, 2000
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_calendar (
                        id, tenant_id, calendar_key, display_name, description,
                        zone_id, rules_json, updated_by, version, created_at, updated_at
                    ) VALUES (
                        'tc-cal-2', 'global', 'cn-holidays', '重复日历', NULL,
                        'Asia/Shanghai', '{}', 'admin', 0, 2001, 2001
                    )
                    """)).isInstanceOf(SQLException.class);

            st.executeUpdate("""
                    INSERT INTO ateng_job_definition_revision (
                        id, tenant_id, definition_id, definition_key, revision_no,
                        action, rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
                    ) VALUES (
                        'tc-rev-1', 'default', 'tc-bc-def', 'tc-bc-job', 1,
                        'CREATE', NULL, '初始化', 'admin', '{}', '[]', 2000
                    )
                    """);
            assertThatThrownBy(() -> st.executeUpdate("""
                    INSERT INTO ateng_job_definition_revision (
                        id, tenant_id, definition_id, definition_key, revision_no,
                        action, rollback_from_revision, reason, operator, snapshot_json, diff_summary, created_at
                    ) VALUES (
                        'tc-rev-2', 'default', 'tc-bc-def', 'tc-bc-job', 1,
                        'UPDATE', NULL, '重复版本', 'admin', '{}', '[]', 2001
                    )
                    """)).isInstanceOf(SQLException.class);
        }

        Map<String, Set<String>> upgradedSchema = snapshotAtengSchema();
        Set<String> upgradedExecIndexes = snapshotIndexes("ateng_job_execution");
        Set<String> upgradedRevIndexes = snapshotIndexes("ateng_job_definition_revision");
        assertThat(upgradedExecIndexes).contains(
                "idx_ateng_job_exec_parent",
                "idx_ateng_job_exec_parent_shard",
                "uk_ateng_job_exec_shard_dedup",
                "idx_ateng_job_exec_root"
        );
        assertThat(upgradedRevIndexes).contains("idx_ateng_job_def_rev_key");
        assertThat(snapshotIndexes("ateng_job_execution_active")).contains("idx_ateng_job_active_parent");
        assertThat(snapshotIndexes("ateng_job_workflow")).contains("idx_ateng_job_wf_scan", "idx_ateng_job_wf_calendar");
        assertThat(snapshotIndexes("ateng_job_workflow_node_run"))
                .contains("idx_ateng_job_wf_node_delay", "idx_ateng_job_wf_node_exec");

        // 4. 校验独立导出的 V002 与 V003 增量脚本在真实库上连续重复执行两次 100% 幂等
        String v2IncrementalDdl = SchemaDdlExporter.exportVersionDdl(dialect, "V002");
        executeSqlScript(provider, v2IncrementalDdl);
        executeSqlScript(provider, v2IncrementalDdl);
        String v3IncrementalDdl = SchemaDdlExporter.exportVersionDdl(dialect, "V003");
        executeSqlScript(provider, v3IncrementalDdl);
        executeSqlScript(provider, v3IncrementalDdl);

        // 路径 2：全新空库连续从 V001 迁移至 V003，与升级路径表列结构及关键索引必须完全一致
        dropAllAtengTables();
        migrator.migrate();
        Map<String, Set<String>> freshSchema = snapshotAtengSchema();
        assertThat(upgradedSchema).isEqualTo(freshSchema);
        assertThat(snapshotIndexes("ateng_job_execution")).contains(
                "idx_ateng_job_exec_parent",
                "idx_ateng_job_exec_parent_shard",
                "uk_ateng_job_exec_shard_dedup",
                "idx_ateng_job_exec_root"
        );
        assertThat(snapshotIndexes("ateng_job_definition_revision")).contains("idx_ateng_job_def_rev_key");
        assertThat(freshSchema.keySet()).containsExactly(
                "ateng_job_calendar",
                "ateng_job_definition",
                "ateng_job_definition_revision",
                "ateng_job_execution",
                "ateng_job_execution_active",
                "ateng_job_execution_log",
                "ateng_job_schema_version",
                "ateng_job_worker_node",
                "ateng_job_workflow",
                "ateng_job_workflow_node_run",
                "ateng_job_workflow_revision",
                "ateng_job_workflow_run"
        );
    }

    @Test
    void fourConcurrentNodesClaimFortyJobsExactlyOnceWithoutDuplicates() throws Exception {
        Clock clock = Clock.systemUTC();
        int jobCount = 40;
        ConcurrentHashMap<String, AtomicInteger> invocationCounts = new ConcurrentHashMap<>();
        CountDownLatch allDone = new CountDownLatch(jobCount);

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "chaos-unique-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public int maxConcurrency() {
                return 0;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                invocationCounts.computeIfAbsent(ctx.executionId(), k -> new AtomicInteger()).incrementAndGet();
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    allDone.countDown();
                }
                return JobResult.ok("done");
            }
        };

        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        List<JobEngine> nodes = new ArrayList<>();
        try {
            for (int i = 1; i <= 4; i++) {
                JobEngine node = buildEngine("chaos-node-" + i, clock, wakeup, handler, false, true, 6);
                node.start();
                nodes.add(node);
            }
            JobClient client = nodes.get(0).client();
            List<String> ids = new ArrayList<>(jobCount);
            for (int i = 0; i < jobCount; i++) {
                ids.add(client.enqueue(EnqueueRequest.immediate("chaos-unique-job", null)));
            }
            assertThat(allDone.await(30, TimeUnit.SECONDS)).isTrue();
            for (String id : ids) {
                assertThat(awaitTerminal(client, id, Duration.ofSeconds(10)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(client.isExecutionActive(id)).isFalse();
                assertThat(invocationCounts.get(id).get()).isEqualTo(1);
            }
            assertThat(queryRunningCount("chaos-unique-job")).isZero();
        } finally {
            closeQuietly(nodes);
        }
    }

    @Test
    void enforcesDefinitionRunningCountCapAcrossFourNodes() throws Exception {
        Clock clock = Clock.systemUTC();
        int cap = 3;
        int totalJobs = 18;
        AtomicInteger currentActive = new AtomicInteger(0);
        AtomicInteger peakActive = new AtomicInteger(0);
        AtomicInteger peakDbRunning = new AtomicInteger(0);
        CountDownLatch allDone = new CountDownLatch(totalJobs);

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "chaos-cap-job";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public int maxConcurrency() {
                return cap;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                int now = currentActive.incrementAndGet();
                peakActive.accumulateAndGet(now, Math::max);
                peakDbRunning.accumulateAndGet(queryRunningCount("chaos-cap-job"), Math::max);
                try {
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    currentActive.decrementAndGet();
                    allDone.countDown();
                }
                return JobResult.ok("capped");
            }
        };

        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        List<JobEngine> nodes = new ArrayList<>();
        try {
            for (int i = 1; i <= 4; i++) {
                JobEngine node = buildEngine("cap-node-" + i, clock, wakeup, handler, false, true, 6);
                node.start();
                nodes.add(node);
            }
            JobClient client = nodes.get(0).client();
            List<String> ids = new ArrayList<>(totalJobs);
            for (int i = 0; i < totalJobs; i++) {
                ids.add(client.enqueue(EnqueueRequest.immediate("chaos-cap-job", null)));
            }
            assertThat(allDone.await(30, TimeUnit.SECONDS)).isTrue();
            for (String id : ids) {
                assertThat(awaitTerminal(client, id, Duration.ofSeconds(10)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);
            }
            assertThat(peakActive.get()).isLessThanOrEqualTo(cap);
            assertThat(peakDbRunning.get()).isLessThanOrEqualTo(cap);
            assertThat(queryRunningCount("chaos-cap-job")).isZero();
        } finally {
            closeQuietly(nodes);
        }
    }

    @Test
    void supportsMultipleNullBizKeysAndNonAbortingTransactionalEnqueueConflict() throws Exception {
        Clock clock = Clock.systemUTC();
        String bizTable = "demo_tx_biz_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE " + bizTable + " (id VARCHAR(64) PRIMARY KEY, state VARCHAR(32) NOT NULL)");
        }

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "chaos-bizkey-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("ok");
            }
        };

        try (JobEngine engine = buildEngine(
                "bizkey-node", clock, new InMemoryScheduleWakeupNotifier(), handler, false, false, 2)) {
            engine.start();
            JobClient client = engine.client();
            JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

            // 1. 多行 biz_key IS NULL 共存
            String n1 = client.enqueue(EnqueueRequest.builder("chaos-bizkey-job").delay(Duration.ofMinutes(10)).build());
            String n2 = client.enqueue(EnqueueRequest.builder("chaos-bizkey-job").delay(Duration.ofMinutes(10)).build());
            assertThat(client.isExecutionActive(n1)).isTrue();
            assertThat(client.isExecutionActive(n2)).isTrue();

            // 2. 首次写入活跃 bizKey
            String firstId = client.enqueue(EnqueueRequest.builder("chaos-bizkey-job")
                    .delay(Duration.ofMinutes(10))
                    .bizKey("order-9001")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());

            // 3. 在外层业务事务内触发 IGNORE_EXISTING 冲突：绝不中止宿主外层事务，且冷表零孤儿
            String returnedId = provider.executeInTransaction(() -> {
                execSqlInCurrentTx("INSERT INTO " + bizTable + " (id, state) VALUES ('order-9001', 'NEW')");
                String dupId = client.enqueue(EnqueueRequest.builder("chaos-bizkey-job")
                        .delay(Duration.ofMinutes(20))
                        .bizKey("order-9001")
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build());
                execSqlInCurrentTx("UPDATE " + bizTable + " SET state = 'COMMITTED' WHERE id = 'order-9001'");
                return dupId;
            });
            assertThat(returnedId).isEqualTo(firstId);
            assertThat(queryBizState(bizTable, "order-9001")).isEqualTo("COMMITTED");
            assertThat(countColdRowsByBizKey("chaos-bizkey-job", "order-9001")).isEqualTo(1L);

            // 4. RESCHEDULE_IF_PENDING 在 PENDING 态原地改期，在 RUNNING 态抛 ExecutionAlreadyRunningException
            long newScheduledAt = clock.millis() + Duration.ofMinutes(30).toMillis();
            String rescheduledId = client.enqueue(EnqueueRequest.builder("chaos-bizkey-job")
                    .scheduledAt(newScheduledAt)
                    .bizKey("order-9001")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build());
            assertThat(rescheduledId).isEqualTo(firstId);
            assertThat(client.findExecution(firstId).orElseThrow().scheduledAt()).isEqualTo(newScheduledAt);

            // 模拟立即到期并被认领进入 RUNNING
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE ateng_job_execution_active SET scheduled_at = ? WHERE id = ?")) {
                ps.setLong(1, clock.millis() - 1000L);
                ps.setString(2, firstId);
                ps.executeUpdate();
            }
            DirectJdbcTransport transport = new DirectJdbcTransport(
                    provider, dialect, new JdbcJobLogStore(provider, dialect), jsonCodec);
            List<ClaimedExecution> claimed = transport.claimBatch(
                    "bizkey-node", "default", Set.of("chaos-bizkey-job"), clock.millis(), clock.millis() + 60_000L, 1);
            assertThat(claimed).hasSize(1);
            assertThat(claimed.get(0).id()).isEqualTo(firstId);

            assertThatThrownBy(() -> client.enqueue(EnqueueRequest.builder("chaos-bizkey-job")
                    .delay(Duration.ofMinutes(40))
                    .bizKey("order-9001")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build()))
                    .isInstanceOf(ExecutionAlreadyRunningException.class);

            // 5. RUNNING 态取消返回 CANCEL_REQUESTED，PENDING 态取消返回 CANCELLED_IMMEDIATELY
            assertThat(client.cancelByBizKey("chaos-bizkey-job", "order-9001"))
                    .isEqualTo(CancelResult.CANCEL_REQUESTED);
            assertThat(execStore.findById(firstId).orElseThrow().cancelRequested()).isTrue();
        } finally {
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                st.execute("DROP TABLE " + bizTable);
            } catch (Exception ignored) {
                // 清理临时业务表失败不影响主断言
            }
        }
    }

    @Test
    void recoversExpiredLeaseAfterNodeCrashAndRejectsStaleFencedCompletion() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T14:00:00Z"));
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "chaos-failover-job";
            }

            @Override
            public int failoverMaxRetries() {
                return 1;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ctx.log().info("healthy-attempt={}", ctx.attempt());
                return JobResult.ok("recovered");
            }
        };

        try (JobEngine schedEngine = buildEngine("sched-node", clock, wakeup, handler, true, false, 1)) {
            schedEngine.start();
            JobClient client = schedEngine.client();
            String execId = client.enqueue(EnqueueRequest.immediate("chaos-failover-job", null));

            // 模拟节点 dead-node 认领 attempt=1 并写入日志后宕机
            long now = clock.millis();
            List<ClaimedExecution> claimed = transport.claimBatch(
                    "dead-node", "default", Set.of("chaos-failover-job"), now, now + 10_000L, 1);
            assertThat(claimed).hasSize(1);
            transport.appendLogs(List.of(
                    new ExecutionLogEntry(execId, 1, 1, "default", LogLevel.INFO, now + 100L, "dead-attempt-1")
            ));

            // 推进时钟触发过期租约回收 -> attempt 递增为 2，running_count 归零
            clock.advance(Duration.ofSeconds(15));
            assertThat(schedEngine.sweepExpiredLeasesOnce()).isEqualTo(1);
            assertThat(queryRunningCount("chaos-failover-job")).isZero();

            // 失权旧节点尝试携旧 (dead-node, attempt=1) 提交终态必须被 Fencing 严格拒绝
            boolean staleSettled = transport.complete(new ExecutionCompletion(
                    execId, "dead-node", 1, JobExecutionStatus.SUCCEEDED, clock.millis(), "stale", null, null, null));
            assertThat(staleSettled).isFalse();

            // 启动健康节点接管 attempt=2 并验证两段日志严格隔离
            try (JobEngine healthyEngine = buildEngine("healthy-node", clock, wakeup, handler, false, true, 2)) {
                healthyEngine.start();
                JobExecution finished = awaitTerminal(client, execId, Duration.ofSeconds(10));
                assertThat(finished.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(finished.attempt()).isEqualTo(2);
                assertThat(finished.failoverAttempts()).isEqualTo(1);
                assertThat(queryRunningCount("chaos-failover-job")).isZero();

                assertThat(client.queryLogs(execId, 1, 0L, 10))
                        .extracting(ExecutionLogEntry::message).containsExactly("dead-attempt-1");
                assertThat(client.queryLogs(execId, 2, 0L, 10))
                        .extracting(ExecutionLogEntry::message).containsExactly("healthy-attempt=2");
            }
        }
    }

    @Test
    void broadcastFanOutClaimExemptionAndParentSettlementAcrossDialects() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T00:00:00Z"));
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        Set<String> executedNodes = ConcurrentHashMap.newKeySet();
        CountDownLatch allRunning = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);

        SimpleJobHandler w1Handler = broadcastTestHandler("bc-node-1", executedNodes, allRunning, release);
        SimpleJobHandler w2Handler = broadcastTestHandler("bc-node-2", executedNodes, allRunning, release);
        SimpleJobHandler w3Handler = broadcastTestHandler("bc-node-3", executedNodes, allRunning, release);

        List<JobEngine> engines = new ArrayList<>();
        try {
            JobEngine n1 = buildEngine("bc-node-1", clock, wakeup, w1Handler, false, true, 2);
            JobEngine n2 = buildEngine("bc-node-2", clock, wakeup, w2Handler, false, true, 2);
            JobEngine n3 = buildEngine("bc-node-3", clock, wakeup, w3Handler, false, true, 2);
            engines.addAll(List.of(n1, n2, n3));
            for (JobEngine engine : engines) {
                engine.start();
                engine.sendNodeHeartbeatOnce();
            }

            JobClient client = n1.client();
            client.createDefinition(CreateJobDefinitionRequest.builder("chaos-broadcast", "chaos-broadcast-handler")
                    .workerGroup("default")
                    .executionMode(ExecutionMode.BROADCAST)
                    .overlappingPolicy(OverlappingPolicy.SKIP)
                    .build());

            // 1. 真实 PostgreSQL / MySQL 8 / MariaDB SKIP LOCKED 路径验证：1 父占 1 槽，3 子豁免配额并发定向认领
            JobExecution parent = client.triggerDefinition("chaos-broadcast");
            assertThat(parent.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);
            assertThat(parent.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(allRunning.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(executedNodes).containsExactlyInAnyOrder("bc-node-1", "bc-node-2", "bc-node-3");
            assertThat(queryRunningCount("chaos-broadcast")).isEqualTo(1);

            release.countDown();
            JobExecution settled = awaitTerminal(client, parent.id(), Duration.ofSeconds(10));
            assertThat(settled.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settled.resultSummary()).contains("total=3", "succeeded=3", "failed=0", "cancelled=0");
            assertThat(queryRunningCount("chaos-broadcast")).isZero();

            // 2. 真实库 REPEATABLE READ / READ COMMITTED 下混合态取消：1 子失败 + 1 子待执行 -> 取消剩余子立即原子收口父为 FAILED
            long now = clock.millis();
            transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                    "bc-manual-1", "manual-bc", "host-1", "127.0.0.1",
                    NodeRole.toMask(Set.of(NodeRole.WORKER)), List.of("manual-bc-h"), 2, 0, now, now));
            transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                    "bc-manual-2", "manual-bc", "host-2", "127.0.0.1",
                    NodeRole.toMask(Set.of(NodeRole.WORKER)), List.of("manual-bc-h"), 2, 0, now, now));
            client.createDefinition(CreateJobDefinitionRequest.builder("chaos-broadcast-cancel", "manual-bc-h")
                    .workerGroup("manual-bc")
                    .executionMode(ExecutionMode.BROADCAST)
                    .build());

            JobExecution cancelParent = client.triggerDefinition("chaos-broadcast-cancel");
            List<ClaimedExecution> claimed1 = transport.claimBatch(
                    "bc-manual-1", "manual-bc", List.of("manual-bc-h"), now, now + 10_000L, 4);
            assertThat(claimed1).hasSize(1);
            assertThat(transport.completeWithEvents(new ExecutionCompletion(
                    claimed1.get(0).id(), "bc-manual-1", 1, JobExecutionStatus.FAILED, now + 50L,
                    null, "ERR", "child-1-fail", null)).settled()).isTrue();

            CancelResult cancelResult = client.cancelById(cancelParent.id());
            assertThat(cancelResult).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            JobExecution settledCancel = client.findExecution(cancelParent.id()).orElseThrow();
            assertThat(settledCancel.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(settledCancel.resultSummary()).contains("total=2", "succeeded=0", "failed=1", "cancelled=1");
            assertThat(queryRunningCount("chaos-broadcast-cancel")).isZero();
        } finally {
            release.countDown();
            closeQuietly(engines);
        }
    }

    private static SimpleJobHandler broadcastTestHandler(String nodeId,
                                                         Set<String> executedNodes,
                                                         CountDownLatch allRunning,
                                                         CountDownLatch release) {
        return new SimpleJobHandler() {
            @Override
            public String name() {
                return "chaos-broadcast-handler";
            }

            @Override
            public boolean autoRegisterDefinition() {
                return false;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                executedNodes.add(nodeId);
                allRunning.countDown();
                release.await(10, TimeUnit.SECONDS);
                return JobResult.ok("ok-" + nodeId);
            }
        };
    }

    @Test
    void exclusionCalendarTenantOverrideDeleteProtectionAndGlobalRecomputeAcrossDialects() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-08-01T00:00:00Z"));
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        SimpleJobHandler noopHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "cal-chaos-handler";
            }

            @Override
            public boolean autoRegisterDefinition() {
                return false;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("done");
            }
        };

        try (JobEngine engine = buildEngine("cal-chaos-node", clock, wakeup, noopHandler, true, false, 1)) {
            JobClient client = engine.client();
            // 1. 创建 global 日历与 tenant-a 覆盖日历
            ExclusionCalendar globalCal = client.createCalendar(CreateExclusionCalendarRequest.builder("chaos-holiday")
                    .global()
                    .displayName("跨库公共日历")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(List.of("2026-08-01"), List.of(), List.of(), List.of()))
                    .build());
            client.createCalendar(CreateExclusionCalendarRequest.builder("chaos-holiday")
                    .tenantId("tenant-a")
                    .displayName("租户A覆盖日历")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(List.of("2026-08-01"), List.of(), List.of(), List.of()))
                    .build());

            // tenant-b 引用 global；tenant-a 使用自有覆盖
            JobDefinition defB = client.createDefinition(CreateJobDefinitionRequest.builder("cal-job-b", "cal-chaos-handler")
                    .tenantId("tenant-b")
                    .cron("0 0 9 * * *", ZoneId.of("UTC"))
                    .calendarKey("chaos-holiday")
                    .build());
            JobDefinition defA = client.createDefinition(CreateJobDefinitionRequest.builder("cal-job-a", "cal-chaos-handler")
                    .tenantId("tenant-a")
                    .cron("0 0 9 * * *", ZoneId.of("UTC"))
                    .calendarKey("chaos-holiday")
                    .build());
            assertThat(defB.nextFireAt()).isEqualTo(Instant.parse("2026-08-02T09:00:00Z").toEpochMilli());
            assertThat(defA.nextFireAt()).isEqualTo(Instant.parse("2026-08-02T09:00:00Z").toEpochMilli());

            // 2. 删除被跨租户引用的 global 日历（验证真实 PG / MySQL 8 / MariaDB 零 Error 1093 且精确拦 409）
            assertThatThrownBy(() -> client.deleteCalendar(TenantScope.GLOBAL_ID, "chaos-holiday"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_CALENDAR_IN_USE);

            // 3. 更新 global 日历扩展至 08-02 -> 仅 tenant-b 联动重算至 08-03，tenant-a 保持 08-02
            client.updateCalendar(UpdateExclusionCalendarRequest.builder("chaos-holiday", globalCal.version())
                    .global()
                    .rules(new ExclusionCalendarRules(
                            List.of("2026-08-01", "2026-08-02"), List.of(), List.of(), List.of()))
                    .build());
            assertThat(client.findDefinition("tenant-b", "cal-job-b").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-08-03T09:00:00Z").toEpochMilli());
            assertThat(client.findDefinition("tenant-a", "cal-job-a").orElseThrow().nextFireAt())
                    .isEqualTo(Instant.parse("2026-08-02T09:00:00Z").toEpochMilli());

            // 4. 解绑 tenant-b 后安全删除 global 日历（tenant-a 仍保持独立覆盖）
            JobDefinition latestDefB = client.findDefinition("tenant-b", "cal-job-b").orElseThrow();
            client.updateDefinition(UpdateJobDefinitionRequest.builder("cal-job-b", latestDefB.version())
                    .tenantId("tenant-b")
                    .calendarKey("")
                    .build());
            client.deleteCalendar(TenantScope.GLOBAL_ID, "chaos-holiday");
            assertThat(client.findCalendar(TenantScope.GLOBAL_ID, "chaos-holiday")).isEmpty();
            assertThat(client.findCalendar("tenant-a", "chaos-holiday")).isPresent();
        }
    }

    @Test
    void verifiesDefinitionRevisionAuditRollbackWithCalendarAndRetentionTrimming() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-30T10:00:00Z"));
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("rev-chaos-node")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .retentionEnabled(true)
                .definitionRevisionRetentionCount(3)
                .retentionBatchSize(2)
                .retentionBatchPause(Duration.ZERO)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .calendarStore(new JdbcExclusionCalendarStore(provider, dialect))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(provider, dialect))
                .workflowDefinitionStore(new JdbcWorkflowDefinitionStore(provider, dialect, jsonCodec))
                .workflowRevisionStore(new JdbcWorkflowRevisionStore(provider, dialect))
                .workflowRunStore(new JdbcWorkflowRunStore(provider, dialect, jsonCodec, clock))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .transactionHookRegistry(provider)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .build()) {
            engine.start();
            JobClient client = engine.client();

            client.createCalendar(CreateExclusionCalendarRequest.builder("chaos-rev-cal")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(List.of("2026-10-01"), List.of(), List.of(), List.of()))
                    .updatedBy("dba")
                    .build());

            // 1. 新建 -> 更新 -> 停用 -> 外部事务唯一键冲突(Savepoint)与回滚验证
            JobDefinition v1 = client.createDefinition(CreateJobDefinitionRequest.builder("rev-chaos-job", "h-chaos")
                    .cron("0 0 9 * * *", ZoneId.of("UTC"))
                    .calendarKey("chaos-rev-cal")
                    .executionMode(ExecutionMode.CLUSTER)
                    .maxRetries(1)
                    .updatedBy("alice")
                    .reason("初始上线")
                    .build());
            long oct2Nine = Instant.parse("2026-10-02T09:00:00Z").toEpochMilli();
            assertThat(v1.nextFireAt()).isEqualTo(oct2Nine);

            try {
                provider.runInTransaction(() -> {
                    // 外部事务内重复建档触发唯一约束冲突，Savepoint 局部回滚绝不污染 PostgreSQL 事务
                    assertThatThrownBy(() -> client.createDefinition(CreateJobDefinitionRequest
                            .builder("rev-chaos-job", "h-chaos").build()))
                            .isInstanceOf(JobConflictException.class);
                    client.updateDefinition(UpdateJobDefinitionRequest.builder("rev-chaos-job", v1.version())
                            .maxRetries(88)
                            .reason("将被外层事务回滚")
                            .build());
                    throw new IllegalStateException("force rollback");
                });
            } catch (IllegalStateException expected) {
                assertThat(expected.getMessage()).isEqualTo("force rollback");
            }
            assertThat(client.listDefinitionRevisions("rev-chaos-job")).hasSize(1);

            JobDefinition v2 = client.updateDefinition(UpdateJobDefinitionRequest.builder("rev-chaos-job", v1.version())
                    .calendarKey("")
                    .executionMode(ExecutionMode.BROADCAST)
                    .maxRetries(5)
                    .enabled(false)
                    .updatedBy("bob")
                    .reason("误配停用")
                    .build());
            assertThat(v2.enabled()).isFalse();
            assertThat(v2.nextFireAt()).isNull();

            // 2. 乐观锁冲突拒写，正确版本回滚至 rev 1 并叠加日历重算 next_fire_at
            assertThatThrownBy(() -> client.rollbackDefinition(RollbackJobDefinitionRequest.builder("rev-chaos-job", 1L)
                    .expectedVersion(0L)
                    .build()))
                    .isInstanceOf(JobConflictException.class);

            RollbackDefinitionResult rolled = client.rollbackDefinition(
                    RollbackJobDefinitionRequest.builder("rev-chaos-job", 1L)
                            .expectedVersion(v2.version())
                            .reason("多库回滚验证")
                            .updatedBy("sre")
                            .build());
            assertThat(rolled.definition().executionMode()).isEqualTo(ExecutionMode.CLUSTER);
            assertThat(rolled.definition().calendarKey()).isEqualTo("chaos-rev-cal");
            assertThat(rolled.definition().nextFireAt()).isEqualTo(oct2Nine);
            assertThat(rolled.revision().revisionNo()).isEqualTo(3L);
            assertThat(rolled.revision().action()).isEqualTo(DefinitionRevisionAction.ROLLBACK);
            assertThat(rolled.revision().rollbackFromRevision()).isEqualTo(1L);

            // 3. 再追加 3 次变更共 6 条修订 -> 真实 PG / MySQL 8 / MariaDB 低冲击分批裁剪，保留最新 3 条（4, 5, 6）
            JobDefinition latest = rolled.definition();
            for (int i = 0; i < 3; i++) {
                latest = client.updateDefinition(UpdateJobDefinitionRequest.builder("rev-chaos-job", latest.version())
                        .maxRetries(10 + i)
                        .build());
            }
            assertThat(client.listDefinitionRevisions("rev-chaos-job")).hasSize(6);

            RetentionCleanupResult cleanup = engine.runRetentionCleanupOnce();
            assertThat(cleanup.deletedDefinitionRevisions()).isEqualTo(3);
            assertThat(client.listDefinitionRevisions("rev-chaos-job"))
                    .extracting(DefinitionRevision::revisionNo)
                    .containsExactly(4L, 5L, 6L);
        }
    }

    @Test
    void dynamicShardingMultiNodePullWithConcurrencyCapAndZeroClusterStarvation() throws Exception {
        Clock clock = Clock.systemUTC();
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        AtomicInteger activeShards = new AtomicInteger();
        AtomicInteger peakShards = new AtomicInteger();
        CountDownLatch twoShardsRunning = new CountDownLatch(2);
        CountDownLatch clusterJobsDone = new CountDownLatch(4);
        CountDownLatch releaseSlowShards = new CountDownLatch(1);
        AtomicInteger reducePages = new AtomicInteger();

        SimpleShardingJobHandler<Integer> shardingHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "chaos-sharding-etl";
            }

            @Override
            public String workerGroup() {
                return "chaos-mixed";
            }

            @Override
            public int shardMaxConcurrency() {
                return 2;
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public List<Integer> map(JobContext context) {
                List<Integer> items = new ArrayList<>(12);
                for (int i = 1; i <= 12; i++) {
                    items.add(i);
                }
                return items;
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                int current = activeShards.incrementAndGet();
                peakShards.accumulateAndGet(current, Math::max);
                try {
                    twoShardsRunning.countDown();
                    if (!releaseSlowShards.await(40, TimeUnit.MILLISECONDS)) {
                        releaseSlowShards.await(10, TimeUnit.SECONDS);
                    }
                    Thread.sleep(25L);
                    return JobResult.ok("shard-" + context.shardIndex(), "{\"v\":" + context.shard() + "}");
                } finally {
                    activeShards.decrementAndGet();
                }
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                long[] total = new long[]{0L};
                int[] pages = new int[]{0};
                context.forEachPage(items -> {
                    pages[0]++;
                    for (ShardResultItem item : items) {
                        Number v = (Number) context.parseOutput(item, Map.class).get("v");
                        total[0] += v.longValue();
                    }
                });
                reducePages.set(pages[0]);
                return JobResult.ok("sum=" + total[0], "{\"sum\":" + total[0] + "}");
            }
        };

        SimpleJobHandler clusterHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "chaos-fast-cluster";
            }

            @Override
            public String workerGroup() {
                return "chaos-mixed";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public JobResult execute(JobContext context) {
                clusterJobsDone.countDown();
                return JobResult.ok("cluster-ok");
            }
        };

        List<JobEngine> workers = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
            DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
            JobEngineConfig cfg = JobEngineConfig.builder()
                    .nodeId("shard-chaos-w" + i)
                    .workerGroup("chaos-mixed")
                    .schedulerEnabled(false)
                    .workerEnabled(true)
                    .maxConcurrency(4)
                    .claimBatchSize(4)
                    .pollMinBackoff(Duration.ofMillis(20))
                    .pollMaxBackoff(Duration.ofMillis(80))
                    .leaseDuration(Duration.ofSeconds(15))
                    .retentionEnabled(false)
                    .shardingDispatchBatchSize(5)
                    .shardingReducePageSize(4)
                    .build();
            JobEngine worker = JobEngine.builder()
                    .clock(clock)
                    .config(cfg)
                    .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                    .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                    .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                    .retentionStore(new JdbcRetentionStore(provider, dialect))
                    .logStore(logStore)
                    .executionTransport(transport)
                    .wakeupNotifier(wakeup)
                    .transactionHookRegistry(provider)
                    .jsonCodec(jsonCodec)
                    .registerHandler(shardingHandler)
                    .registerHandler(clusterHandler)
                    .build();
            workers.add(worker);
        }

        try {
            for (JobEngine w : workers) {
                w.start();
            }
            JobClient client = workers.get(0).client();

            JobExecution parent = client.triggerDefinition("chaos-sharding-etl");
            assertThat(parent.executionKind()).isEqualTo(ExecutionKind.SHARD_PARENT);
            assertThat(twoShardsRunning.await(10, TimeUnit.SECONDS)).isTrue();

            // 同工作组普通 CLUSTER 任务必须在 SHARD_TASK 满并发排队期间立刻得到认领执行，绝不饥饿
            List<String> clusterIds = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                clusterIds.add(client.enqueue(EnqueueRequest.builder("chaos-fast-cluster").build()));
            }
            assertThat(clusterJobsDone.await(10, TimeUnit.SECONDS)).isTrue();
            for (String cid : clusterIds) {
                JobExecution done = awaitTerminal(client, cid, Duration.ofSeconds(10));
                assertThat(done.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            }

            releaseSlowShards.countDown();
            JobExecution settledParent = awaitTerminal(client, parent.id(), Duration.ofSeconds(20));
            assertThat(settledParent.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settledParent.shardTotal()).isEqualTo(12);
            // 1 + 2 + ... + 12 = 78，12 片按 4 条/页共 3 页游标分页
            assertThat(settledParent.outputJson()).isEqualTo("{\"sum\":78}");
            assertThat(reducePages.get()).isEqualTo(3);
            assertThat(peakShards.get()).isBetween(1, 2);
            assertThat(client.isExecutionActive(parent.id())).isFalse();
            assertThat(queryRunningCount("chaos-sharding-etl")).isZero();
            assertThat(workers.get(0).definitionStore().reconcileRunningCounts()).isZero();
        } finally {
            releaseSlowShards.countDown();
            closeQuietly(workers);
        }
    }

    @Test
    void dynamicShardingResumeFailedShardsAndPaginationAcrossDialects() throws Exception {
        Clock clock = Clock.systemUTC();
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        AtomicInteger mapCalls = new AtomicInteger();
        ConcurrentHashMap<Integer, AtomicInteger> shardRuns = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicBoolean failShards = new java.util.concurrent.atomic.AtomicBoolean(true);

        SimpleShardingJobHandler<Integer> resumableHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "chaos-sharding-resume";
            }

            @Override
            public String workerGroup() {
                return "chaos-resume";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public List<Integer> map(JobContext context) {
                mapCalls.incrementAndGet();
                return List.of(10, 20, 30, 40, 50);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                shardRuns.computeIfAbsent(context.shardIndex(), ignored -> new AtomicInteger()).incrementAndGet();
                if (failShards.get() && (context.shardIndex() == 1 || context.shardIndex() == 3)) {
                    return JobResult.failed("DB_SHARD_FAIL", "fail idx=" + context.shardIndex());
                }
                return JobResult.ok("v=" + context.shard(), "{\"v\":" + context.shard() + "}");
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                long sum = 0L;
                for (ShardResultItem item : context.collectAll()) {
                    sum += ((Number) context.parseOutput(item, Map.class).get("v")).longValue();
                }
                return JobResult.ok("sum=" + sum, "{\"sum\":" + sum + "}");
            }
        };

        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId("shard-resume-node")
                .workerGroup("chaos-resume")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .maxConcurrency(4)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(80))
                .leaseDuration(Duration.ofSeconds(15))
                .retentionEnabled(false)
                .build();
        try (JobEngine worker = JobEngine.builder()
                .clock(clock)
                .config(cfg)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .logStore(logStore)
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .transactionHookRegistry(provider)
                .jsonCodec(jsonCodec)
                .registerHandler(resumableHandler)
                .build()) {
            worker.start();
            JobClient client = worker.client();

            JobExecution p1 = client.triggerDefinition("chaos-sharding-resume");
            JobExecution failedParent = awaitTerminal(client, p1.id(), Duration.ofSeconds(15));
            assertThat(failedParent.status()).isEqualTo(JobExecutionStatus.FAILED);

            ShardExecutionPage failedPage = client.findShardExecutions(
                    ShardExecutionQuery.of(p1.id(), JobExecutionStatus.FAILED, 1, 10));
            assertThat(failedPage.summary().total()).isEqualTo(5);
            assertThat(failedPage.summary().succeeded()).isEqualTo(3);
            assertThat(failedPage.summary().failed()).isEqualTo(2);
            assertThat(failedPage.items()).extracting(JobExecution::shardIndex).containsExactly(1, 3);

            failShards.set(false);
            JobExecution p2 = client.resumeShardingExecution(ResumeShardingRequest.builder(p1.id()).build());
            assertThat(p2.resumedFromExecutionId()).isEqualTo(p1.id());
            JobExecution settledP2 = awaitTerminal(client, p2.id(), Duration.ofSeconds(15));
            assertThat(settledP2.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settledP2.outputJson()).isEqualTo("{\"sum\":150}");

            assertThat(mapCalls.get()).isEqualTo(1);
            assertThat(shardRuns.get(0).get()).isEqualTo(1);
            assertThat(shardRuns.get(2).get()).isEqualTo(1);
            assertThat(shardRuns.get(4).get()).isEqualTo(1);
            assertThat(shardRuns.get(1).get()).isEqualTo(2);
            assertThat(shardRuns.get(3).get()).isEqualTo(2);
            assertThat(client.findExecution(p1.id()).orElseThrow().status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(queryRunningCount("chaos-sharding-resume")).isZero();
        }
    }

    @Test
    void workflowDefinitionLifecycleRevisionRollbackAndReferenceProtectionAcrossDialects() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-31T00:00:00Z"));
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        SimpleJobHandler noopHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "wf-chaos-noop";
            }

            @Override
            public boolean autoRegisterDefinition() {
                return false;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("ok");
            }
        };

        try (JobEngine engine = buildEngine("wf-chaos-node", clock, wakeup, noopHandler, false, false, 1)) {
            JobClient jobClient = engine.client();
            WorkflowClient wfClient = engine.workflowClient();

            jobClient.createDefinition(CreateJobDefinitionRequest.builder("wf-extract", "wf-chaos-noop")
                    .tenantId("tenant-wf")
                    .workerGroup("etl")
                    .manual()
                    .build());
            jobClient.createDefinition(CreateJobDefinitionRequest.builder("wf-notify", "wf-chaos-noop")
                    .tenantId("tenant-wf")
                    .workerGroup("notify")
                    .manual()
                    .build());

            ExclusionCalendar globalCal = jobClient.createCalendar(
                    CreateExclusionCalendarRequest.builder("wf-global-holiday")
                            .global()
                            .displayName("工作流公共节假日")
                            .zoneId("UTC")
                            .rules(new ExclusionCalendarRules(List.of("2027-01-01"), List.of(), List.of(), List.of()))
                            .build());

            // 1. 创建含 TASK + CONDITION + DELAY 的工作流，绑定 global 日历与 Cron
            WorkflowDag v1Dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("extract", "wf-extract"))
                    .addNode(WorkflowDagNode.conditionBuilder("check")
                            .addBranch(WorkflowConditionBranch.ruleTree(
                                    "ok",
                                    "{\"path\":\"$.nodes.extract.status\",\"op\":\"==\",\"value\":\"SUCCEEDED\"}",
                                    "wait"))
                            .build())
                    .addNode(WorkflowDagNode.delay("wait", 5_000L))
                    .addEdge("extract", "check")
                    .addEdge("check", "wait")
                    .build();

            WorkflowDefinition v1 = wfClient.createWorkflow(
                    CreateWorkflowDefinitionRequest.builder("chaos-dag")
                            .tenantId("tenant-wf")
                            .displayName("跨库工作流 v1")
                            .dag(v1Dag)
                            .cron("0 0 2 * * *", ZoneId.of("UTC"))
                            .calendarKey("wf-global-holiday")
                            .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                            .updatedBy("alice")
                            .reason("创建初版")
                            .build());
            assertThat(v1.nextFireAt()).isEqualTo(Instant.parse("2026-12-31T02:00:00Z").toEpochMilli());

            // 2. 更新 global 日历排除 2026-12-31：联动重算工作流 next_fire_at 跳过 12-31 与 01-01 -> 01-02 02:00 UTC
            jobClient.updateCalendar(UpdateExclusionCalendarRequest.builder("wf-global-holiday", globalCal.version())
                    .global()
                    .rules(new ExclusionCalendarRules(
                            List.of("2026-12-31", "2027-01-01"), List.of(), List.of(), List.of()))
                    .build());
            WorkflowDefinition afterCal = wfClient.findWorkflow("tenant-wf", "chaos-dag").orElseThrow();
            assertThat(afterCal.nextFireAt()).isEqualTo(Instant.parse("2027-01-02T02:00:00Z").toEpochMilli());

            // 3. 跨聚合引用保护：删除被工作流引用的 JobDefinition 返 DEFINITION_IN_USE_BY_WORKFLOW；删除 global 日历返 CALENDAR_IN_USE
            assertThatThrownBy(() -> jobClient.deleteDefinition("tenant-wf", "wf-extract"))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                            .isEqualTo(JobConflictException.CODE_DEFINITION_IN_USE_BY_WORKFLOW));
            assertThatThrownBy(() -> jobClient.deleteCalendar(TenantScope.GLOBAL_ID, "wf-global-holiday"))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                            .isEqualTo(JobConflictException.CODE_CALENDAR_IN_USE));

            // 4. 外部事务内唯一键冲突（Savepoint 局部回滚绝不污染 PG 25P02 事务）
            try {
                provider.runInTransaction(() -> {
                    assertThatThrownBy(() -> wfClient.createWorkflow(
                            CreateWorkflowDefinitionRequest.builder("chaos-dag")
                                    .tenantId("tenant-wf")
                                    .dag(v1Dag)
                                    .build()))
                            .isInstanceOf(JobConflictException.class)
                            .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                                    .isEqualTo(JobConflictException.CODE_WORKFLOW_ALREADY_EXISTS));
                    wfClient.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("chaos-dag", afterCal.version())
                            .tenantId("tenant-wf")
                            .displayName("外层事务回滚项")
                            .build());
                    throw new IllegalStateException("force rollback");
                });
            } catch (IllegalStateException expected) {
                assertThat(expected.getMessage()).isEqualTo("force rollback");
            }
            assertThat(wfClient.listWorkflowRevisions("tenant-wf", "chaos-dag")).hasSize(1);

            // 5. 升级拓扑（新增 notify 节点）-> 停用 -> 启用 -> 回滚至 rev 1
            WorkflowDag v2Dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("extract", "wf-extract"))
                    .addNode(WorkflowDagNode.conditionBuilder("check")
                            .addBranch(WorkflowConditionBranch.ruleTree(
                                    "ok",
                                    "{\"path\":\"$.nodes.extract.status\",\"op\":\"==\",\"value\":\"SUCCEEDED\"}",
                                    "wait"))
                            .build())
                    .addNode(WorkflowDagNode.delay("wait", 5_000L))
                    .addNode(WorkflowDagNode.taskBuilder("notify", "wf-notify")
                            .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                            .build())
                    .addEdge("extract", "check")
                    .addEdge("check", "wait")
                    .addEdge("wait", "notify")
                    .build();
            WorkflowDefinition v2 = wfClient.updateWorkflow(
                    UpdateWorkflowDefinitionRequest.builder("chaos-dag", afterCal.version())
                            .tenantId("tenant-wf")
                            .displayName("跨库工作流 v2")
                            .dag(v2Dag)
                            .failurePolicy(WorkflowFailurePolicy.WAIT_ACTIVE)
                            .updatedBy("bob")
                            .reason("增加通知节点")
                            .build());
            wfClient.disableWorkflow("tenant-wf", "chaos-dag", "bob", "停用");
            WorkflowDefinition enabledAgain = wfClient.enableWorkflow("tenant-wf", "chaos-dag", "alice", "恢复");

            RollbackWorkflowResult rolled = wfClient.rollbackWorkflow(
                    RollbackWorkflowDefinitionRequest.builder("chaos-dag", 1L)
                            .tenantId("tenant-wf")
                            .expectedVersion(enabledAgain.version())
                            .updatedBy("sre")
                            .reason("多库回滚")
                            .build());
            assertThat(rolled.workflow().displayName()).isEqualTo("跨库工作流 v1");
            assertThat(rolled.workflow().failurePolicy()).isEqualTo(WorkflowFailurePolicy.FAIL_FAST);
            assertThat(rolled.workflow().dagJson()).isEqualTo(v1.dagJson());
            assertThat(rolled.workflow().nextFireAt()).isEqualTo(Instant.parse("2027-01-02T02:00:00Z").toEpochMilli());
            assertThat(rolled.revision().revisionNo()).isEqualTo(5L);
            assertThat(rolled.revision().action()).isEqualTo(WorkflowRevisionAction.ROLLBACK);
            assertThat(rolled.revision().rollbackFromRevision()).isEqualTo(1L);
            assertThat(wfClient.listWorkflowRevisions("tenant-wf", "chaos-dag"))
                    .extracting(WorkflowRevision::revisionNo)
                    .containsExactly(1L, 2L, 3L, 4L, 5L);

            // 6. 环路 DAG 拒绝
            WorkflowDag cyclic = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("a", "wf-extract"))
                    .addNode(WorkflowDagNode.task("b", "wf-notify"))
                    .addEdge("a", "b")
                    .addEdge("b", "a")
                    .build();
            assertThatThrownBy(() -> wfClient.validateDag("tenant-wf", jsonCodec.toJson(cyclic)))
                    .isInstanceOf(JobValidationException.class)
                    .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                            .isEqualTo(JobValidationException.CODE_WORKFLOW_DAG_CYCLE));

            // 7. 删除工作流后解除全部引用保护，原定义与 global 日历均可正常删除
            wfClient.deleteWorkflow("tenant-wf", "chaos-dag");
            assertThat(wfClient.findWorkflow("tenant-wf", "chaos-dag")).isEmpty();
            jobClient.deleteDefinition("tenant-wf", "wf-extract");
            jobClient.deleteDefinition("tenant-wf", "wf-notify");
            jobClient.deleteCalendar(TenantScope.GLOBAL_ID, "wf-global-holiday");
        }
    }

    @Test
    void workflowRunEndToEndDiamondConditionDelayAndSnapshotFreezeAcrossDialects() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T11:00:00Z"));
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        AtomicReference<Map<String, Object>> mergeParamsRef = new AtomicReference<>();
        AtomicInteger skippedHits = new AtomicInteger(0);
        AtomicInteger v1FinishHits = new AtomicInteger(0);

        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(JobEngineConfig.builder()
                        .nodeId("wf-run-chaos-node")
                        .schedulerEnabled(true)
                        .workerEnabled(true)
                        .maxConcurrency(4)
                        .pollMinBackoff(Duration.ofMillis(20))
                        .pollMaxBackoff(Duration.ofMillis(80))
                        .schedulerScanInterval(Duration.ofMillis(50))
                        .leaseDuration(Duration.ofSeconds(10))
                        .build())
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .calendarStore(new JdbcExclusionCalendarStore(provider, dialect))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(provider, dialect))
                .workflowDefinitionStore(new JdbcWorkflowDefinitionStore(provider, dialect, jsonCodec))
                .workflowRevisionStore(new JdbcWorkflowRevisionStore(provider, dialect))
                .workflowRunStore(new JdbcWorkflowRunStore(provider, dialect, jsonCodec, clock))
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(mapHandler("m3-wf-start", (ctx, p) -> JobResult.ok("s", "{\"score\":90,\"ids\":[1,2]}")))
                .registerHandler(mapHandler("m3-wf-high", (ctx, p) -> JobResult.ok("h", "{\"tag\":\"fast\"}")))
                .registerHandler(mapHandler("m3-wf-low", (ctx, p) -> {
                    skippedHits.incrementAndGet();
                    return JobResult.ok();
                }))
                .registerHandler(mapHandler("m3-wf-merge", (ctx, p) -> {
                    mergeParamsRef.set(p);
                    return JobResult.ok("m", "{\"ok\":true}");
                }))
                .registerHandler(mapHandler("m3-wf-finish", (ctx, p) -> {
                    v1FinishHits.incrementAndGet();
                    return JobResult.ok("done");
                }))
                .build();

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();
            WorkflowDag v1Dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("start", "m3-wf-start"))
                    .addNode(WorkflowDagNode.conditionBuilder("cond")
                            .matchMode(ConditionMatchMode.FIRST_MATCH)
                            .addBranch(WorkflowConditionBranch.ruleTree(
                                    "high", "{\"path\":\"$.nodes.start.output.score\",\"op\":\">=\",\"value\":80}", "high"))
                            .defaultTargetNodeId("low")
                            .build())
                    .addNode(WorkflowDagNode.task("high", "m3-wf-high"))
                    .addNode(WorkflowDagNode.task("low", "m3-wf-low"))
                    .addNode(WorkflowDagNode.taskBuilder("merge", "m3-wf-merge")
                            .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                            .paramsTemplate("{\"ids\":\"${$.nodes.start.output.ids}\",\"msg\":\"${workflow.input.k}-${nodes.high.output.tag}\"}")
                            .build())
                    .addNode(WorkflowDagNode.delay("pause", 5_000L))
                    .addNode(WorkflowDagNode.task("finish", "m3-wf-finish"))
                    .addEdge("start", "cond")
                    .addEdge("cond", "high")
                    .addEdge("cond", "low")
                    .addEdge("high", "merge")
                    .addEdge("low", "merge")
                    .addEdge("merge", "pause")
                    .addEdge("pause", "finish")
                    .build();

            WorkflowDefinition wf = wfClient.createWorkflow(
                    CreateWorkflowDefinitionRequest.builder("chaos-run-wf").dag(v1Dag).build());
            String runId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("chaos-run-wf")
                    .input(Map.of("k", "db"))
                    .bizKey("chaos-biz-1")
                    .build());

            // 等待流转至 DELAY 挂起态
            long deadline = System.currentTimeMillis() + 15_000L;
            while (System.currentTimeMillis() < deadline) {
                var pause = wfClient.findWorkflowRunDetail(runId).flatMap(d -> d.findNode("pause"));
                if (pause.isPresent() && pause.get().status() == WorkflowNodeRunStatus.WAITING_DELAY) {
                    break;
                }
                Thread.sleep(30);
            }
            WorkflowRunDetail waiting = wfClient.findWorkflowRunDetail(runId).orElseThrow();
            assertThat(waiting.findNode("pause").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);
            assertThat(waiting.findNode("low").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
            assertThat(skippedHits.get()).isZero();
            assertThat(mergeParamsRef.get().get("ids")).isInstanceOf(List.class);
            assertThat(mergeParamsRef.get().get("msg")).isEqualTo("db-fast");

            // 在途修改 WorkflowDefinition 删除 finish 分支，验证在途 Run 严格按固化快照完成 finish
            wfClient.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("chaos-run-wf", wf.version())
                    .dag(WorkflowDag.builder().addNode(WorkflowDagNode.task("onlyStart", "m3-wf-start")).build())
                    .build());

            clock.advance(Duration.ofSeconds(6));
            engine.advanceWorkflowsOnce();
            long endDeadline = System.currentTimeMillis() + 15_000L;
            while (System.currentTimeMillis() < endDeadline) {
                if (wfClient.findWorkflowRun(runId).map(r -> r.status() == WorkflowRunStatus.SUCCEEDED).orElse(false)) {
                    break;
                }
                Thread.sleep(30);
            }
            assertThat(wfClient.findWorkflowRun(runId).orElseThrow().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            assertThat(v1FinishHits.get()).isEqualTo(1);

            // 终态后 active_biz_key_hash 已清空，同 bizKey 可重新触发新 Run（按更新后的单节点快照执行）
            String run2Id = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("chaos-run-wf")
                    .bizKey("chaos-biz-1")
                    .build());
            assertThat(run2Id).isNotEqualTo(runId);
        }
    }

    private static JobHandler<Map<String, Object>> mapHandler(
            String name,
            java.util.function.BiFunction<JobContext, Map<String, Object>, JobResult> fn) {
        return new JobHandler<>() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Class<Map<String, Object>> parameterType() {
                @SuppressWarnings("unchecked")
                Class<Map<String, Object>> type = (Class<Map<String, Object>>) (Class<?>) Map.class;
                return type;
            }

            @Override
            public JobResult execute(JobContext context, Map<String, Object> params) {
                return fn.apply(context, params);
            }
        };
    }

    @Test
    void workflowResilienceResumeAggregatedAlertAndRetentionAcrossDialects() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicInteger aCalls = new AtomicInteger(0);
        AtomicInteger bCalls = new AtomicInteger(0);
        AtomicInteger cCalls = new AtomicInteger(0);
        java.util.concurrent.atomic.AtomicBoolean failB = new java.util.concurrent.atomic.AtomicBoolean(true);
        AtomicReference<Map<String, Object>> lastCParams = new AtomicReference<>();

        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(JobEngineConfig.builder()
                        .nodeId("wf-m3-06-chaos-node")
                        .schedulerEnabled(true)
                        .workerEnabled(true)
                        .retentionEnabled(false)
                        .workflowRunRetention(Duration.ofDays(7))
                        .workflowRevisionRetentionCount(2)
                        .retentionBatchSize(2)
                        .retentionBatchPause(Duration.ZERO)
                        .maxConcurrency(4)
                        .pollMinBackoff(Duration.ofMillis(20))
                        .pollMaxBackoff(Duration.ofMillis(80))
                        .schedulerScanInterval(Duration.ofMillis(50))
                        .heartbeatInterval(Duration.ofMillis(80))
                        .leaseDuration(Duration.ofSeconds(10))
                        .build())
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .calendarStore(new JdbcExclusionCalendarStore(provider, dialect))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(provider, dialect))
                .workflowDefinitionStore(new JdbcWorkflowDefinitionStore(provider, dialect, jsonCodec))
                .workflowRevisionStore(new JdbcWorkflowRevisionStore(provider, dialect))
                .workflowRunStore(new JdbcWorkflowRunStore(provider, dialect, jsonCodec, clock))
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .eventSink(events::add)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(mapHandler("chaos-m306-a", (ctx, p) -> {
                    aCalls.incrementAndGet();
                    return JobResult.ok("a ok", "{\"seed\":42}");
                }))
                .registerHandler(mapHandler("chaos-m306-b", (ctx, p) -> {
                    bCalls.incrementAndGet();
                    if (failB.get()) {
                        return JobResult.failed("CHAOS_B_ERR", "b failed");
                    }
                    return JobResult.ok("b ok", "{\"bOk\":true}");
                }))
                .registerHandler(mapHandler("chaos-m306-c", (ctx, p) -> {
                    cCalls.incrementAndGet();
                    lastCParams.set(p);
                    return JobResult.ok("c ok", "{\"done\":true}");
                }))
                .build();

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();
            JobClient jobClient = engine.client();

            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("a", "chaos-m306-a"))
                    .addNode(WorkflowDagNode.task("b", "chaos-m306-b"))
                    .addNode(WorkflowDagNode.delay("pause", 60_000L))
                    .addNode(WorkflowDagNode.taskBuilder("c", "chaos-m306-c")
                            .paramsTemplate("{\"seed\":\"${$.nodes.a.output.seed}\",\"env\":\"${$.workflow.input.env}\"}")
                            .build())
                    .addEdge("a", "b")
                    .addEdge("a", "pause")
                    .addEdge("b", "c")
                    .build();

            WorkflowDefinition wf = wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("chaos-m306-wf")
                    .displayName("多库 M3-06 工作流 v1")
                    .dag(dag)
                    .manual()
                    .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                    .alertFailureThreshold(1)
                    .alertCooldownMs(30_000L)
                    .build());
            // 追加 3 次更新，共 4 条修订（rev 1..4），验证 Retention 裁剪保留最新 2 条
            WorkflowDefinition cur = wf;
            for (int i = 2; i <= 4; i++) {
                cur = wfClient.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("chaos-m306-wf", cur.version())
                        .displayName("多库 M3-06 工作流 v" + i)
                        .build());
            }

            // 1. R1：b 失败触发 FAIL_FAST，自动取消并行挂起的 pause，且底层 JobDefinition 不累加告警计数，工作流触发 WORKFLOW_ALERT_TRIGGERED
            String r1Id = wfClient.triggerWorkflow("chaos-m306-wf", Map.of("env", "prod"));
            awaitWorkflowRunTerminal(wfClient, r1Id, Duration.ofSeconds(10));
            WorkflowRunDetail r1Detail = wfClient.findWorkflowRunDetail(r1Id).orElseThrow();
            assertThat(r1Detail.run().status()).isEqualTo(WorkflowRunStatus.FAILED);
            assertThat(r1Detail.run().errorCode()).isEqualTo("CHAOS_B_ERR");
            assertThat(r1Detail.nodes()).filteredOn(n -> "pause".equals(n.nodeId()))
                    .singleElement()
                    .extracting(n -> n.status())
                    .isEqualTo(WorkflowNodeRunStatus.CANCELLED);
            assertThat(jobClient.findDefinition("chaos-m306-b").orElseThrow().consecutiveFailures()).isZero();
            assertThat(events).noneMatch(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED);
            assertThat(events).anyMatch(e -> e.type() == ExecutionEventType.WORKFLOW_ALERT_TRIGGERED);

            // 2. 不可变断点续跑 R2（覆写全局 input）：a 零重复执行、b/c 推进成功并触发 WORKFLOW_ALERT_RECOVERED，原 R1 保持不可变
            failB.set(false);
            WorkflowRun r2 = wfClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(r1Id)
                    .input(Map.of("env", "canary"))
                    .build());
            // R2 中 pause 被重置待跑，等待进入 WAITING_DELAY 后推进时钟 60s 使其到期
            long pauseDeadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < pauseDeadline) {
                boolean waiting = wfClient.listWorkflowNodeRuns(r2.id()).stream()
                        .anyMatch(n -> "pause".equals(n.nodeId()) && n.status() == WorkflowNodeRunStatus.WAITING_DELAY);
                if (waiting) {
                    break;
                }
                Thread.sleep(25);
            }
            clock.advance(Duration.ofSeconds(65));
            engine.advanceWorkflowRun(r2.id());
            awaitWorkflowRunTerminal(wfClient, r2.id(), Duration.ofSeconds(10));

            WorkflowRunDetail r2Detail = wfClient.findWorkflowRunDetail(r2.id()).orElseThrow();
            assertThat(r2Detail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            assertThat(r2Detail.run().resumedFromRunId()).isEqualTo(r1Id);
            assertThat(aCalls.get()).isEqualTo(1);
            assertThat(bCalls.get()).isEqualTo(2);
            assertThat(cCalls.get()).isEqualTo(1);
            assertThat(((Number) lastCParams.get().get("seed")).intValue()).isEqualTo(42);
            assertThat(lastCParams.get().get("env")).isEqualTo("canary");
            assertThat(wfClient.findWorkflowRunDetail(r1Id).orElseThrow()).isEqualTo(r1Detail);
            assertThat(events).anyMatch(e -> e.type() == ExecutionEventType.WORKFLOW_ALERT_RECOVERED);
            assertThat(engine.workflowRunStore().reconcileRunningCounts()).isZero();

            // 3. 人工取消 1 条延迟排队 Run，随后推进时钟 10 天验证 3 数据库 Retention 分批清理终态 Run/NodeRun 与超限 Revision
            String cancelId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("chaos-m306-wf")
                    .delay(Duration.ofMinutes(30))
                    .build());
            assertThat(wfClient.cancelWorkflowRun(cancelId)).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);

            clock.advance(Duration.ofDays(10));
            RetentionCleanupResult cleanup = engine.runRetentionCleanupOnce();
            assertThat(cleanup.deletedWorkflowRuns()).isEqualTo(3);
            assertThat(cleanup.deletedWorkflowNodeRuns()).isEqualTo(12);
            assertThat(cleanup.deletedWorkflowRevisions()).isEqualTo(2);
            assertThat(wfClient.findWorkflowRun(r1Id)).isEmpty();
            assertThat(wfClient.findWorkflowRun(r2.id())).isEmpty();
            assertThat(wfClient.listWorkflowRevisions("chaos-m306-wf"))
                    .extracting(WorkflowRevision::revisionNo)
                    .containsExactly(3L, 4L);
        }
    }

    private static void awaitWorkflowRunTerminal(WorkflowClient client, String runId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            WorkflowRun run = client.findWorkflowRun(runId).orElseThrow();
            if (run.status().isTerminal()) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("等待 WorkflowRun 进入终态超时: " + runId);
    }

    protected JobEngine buildEngine(String nodeId,
                                    Clock clock,
                                    InMemoryScheduleWakeupNotifier wakeup,
                                    SimpleJobHandler handler,
                                    boolean schedulerEnabled,
                                    boolean workerEnabled,
                                    int maxConcurrency) {
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);
        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId(nodeId)
                .schedulerEnabled(schedulerEnabled)
                .workerEnabled(workerEnabled)
                .maxConcurrency(maxConcurrency)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(80))
                .leaseDuration(Duration.ofSeconds(10))
                .build();
        return JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .calendarStore(new JdbcExclusionCalendarStore(provider, dialect))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(provider, dialect))
                .workflowDefinitionStore(new JdbcWorkflowDefinitionStore(provider, dialect, jsonCodec))
                .workflowRevisionStore(new JdbcWorkflowRevisionStore(provider, dialect))
                .workflowRunStore(new JdbcWorkflowRunStore(provider, dialect, jsonCodec, clock))
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(handler)
                .build();
    }

    private void truncateAllAtengTables() {
        List<String> tables = List.of(
                "ateng_job_workflow_node_run",
                "ateng_job_workflow_run",
                "ateng_job_workflow_revision",
                "ateng_job_workflow",
                "ateng_job_execution_log",
                "ateng_job_execution_active",
                "ateng_job_execution",
                "ateng_job_worker_node",
                "ateng_job_definition_revision",
                "ateng_job_calendar",
                "ateng_job_definition"
        );
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            for (String table : tables) {
                st.executeUpdate("DELETE FROM " + table);
            }
        } catch (Exception e) {
            throw new IllegalStateException("清理测试表数据失败", e);
        }
    }

    private void dropAllAtengTables() {
        List<String> tables = List.of(
                "ateng_job_workflow_node_run",
                "ateng_job_workflow_run",
                "ateng_job_workflow_revision",
                "ateng_job_workflow",
                "ateng_job_definition_revision",
                "ateng_job_calendar",
                "ateng_job_execution_log",
                "ateng_job_execution_active",
                "ateng_job_execution",
                "ateng_job_worker_node",
                "ateng_job_definition",
                "ateng_job_schema_version"
        );
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            for (String table : tables) {
                st.execute("DROP TABLE IF EXISTS " + table);
            }
        } catch (Exception e) {
            throw new IllegalStateException("清理测试表结构失败", e);
        }
    }

    private Map<String, Set<String>> snapshotAtengSchema() throws SQLException {
        Map<String, Set<String>> schema = new TreeMap<>();
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), "%", null)) {
                while (rs.next()) {
                    String table = rs.getString("TABLE_NAME");
                    if (table == null) {
                        continue;
                    }
                    String normalizedTable = table.toLowerCase(Locale.ROOT);
                    if (!normalizedTable.startsWith("ateng_job_")) {
                        continue;
                    }
                    String column = rs.getString("COLUMN_NAME");
                    if (column != null) {
                        schema.computeIfAbsent(normalizedTable, k -> new TreeSet<>())
                                .add(column.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return schema;
    }

    private Set<String> snapshotIndexes(String tableName) throws SQLException {
        Set<String> indexes = new TreeSet<>();
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getIndexInfo(conn.getCatalog(), conn.getSchema(), tableName, false, false)) {
                while (rs.next()) {
                    String indexName = rs.getString("INDEX_NAME");
                    if (indexName != null) {
                        indexes.add(indexName.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return indexes;
    }

    private int queryRunningCount(String definitionKey) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT running_count FROM ateng_job_definition WHERE definition_key = ?")) {
            ps.setString(1, definitionKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (Exception e) {
            throw new IllegalStateException("查询定义 running_count 失败: " + definitionKey, e);
        }
    }

    private long countColdRowsByBizKey(String definitionKey, String bizKey) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM ateng_job_execution WHERE definition_key = ? AND biz_key = ?")) {
            ps.setString(1, definitionKey);
            ps.setString(2, bizKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private String queryBizState(String bizTable, String id) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT state FROM " + bizTable + " WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void execSqlInCurrentTx(String sql) {
        Connection conn = null;
        try {
            conn = provider.getConnection();
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(sql);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            provider.releaseConnection(conn);
        }
    }

    private JobExecution awaitTerminal(JobClient client, String executionId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = client.findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待执行进入终态超时: " + executionId);
    }

    private static void closeQuietly(List<JobEngine> engines) {
        for (JobEngine engine : engines) {
            try {
                engine.close();
            } catch (Exception ignored) {
                // 清理测试引擎忽略次要关闭异常
            }
        }
    }

    private static void executeSqlScript(ConnectionProvider provider, String sql) {
        Connection conn = null;
        try {
            conn = provider.getConnection();
            StringBuilder buf = new StringBuilder();
            for (String line : sql.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                buf.append(line).append('\n');
                if (trimmed.endsWith(";")) {
                    String stmtSql = buf.toString().trim();
                    stmtSql = stmtSql.substring(0, stmtSql.length() - 1).trim();
                    try (Statement st = conn.createStatement()) {
                        st.execute(stmtSql);
                    }
                    buf.setLength(0);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("执行测试导出 DDL 失败", e);
        } finally {
            provider.releaseConnection(conn);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
