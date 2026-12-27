package io.github.atengk.job.engine;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerSource;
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
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(handler)
                .build();
    }

    private void truncateAllAtengTables() {
        List<String> tables = List.of(
                "ateng_job_execution_log",
                "ateng_job_execution_active",
                "ateng_job_execution",
                "ateng_job_worker_node",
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
