package io.github.atengk.job.storage.jdbc.dialect;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.clock.JdbcDatabaseTimeSource;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 SQLite 数据库集成验证：覆盖自动探测、导出 DDL 两次幂等执行、时钟读取、双空 {@code bizKey} 共存、
 * {@code ON CONFLICT DO NOTHING} 不中止外层事务与 CAS 认领/日志/清理完整闭环。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class SqliteDialectIntegrationTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-27T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void runsFullLifecycleAndOnConflictDoNothingOnRealSqlite(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("ateng-job-test.db"));
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        JobJsonCodec codec = new DefaultJobJsonCodec();

        SqlDialect dialect = DialectDetector.detect(provider);
        assertThat(dialect.name()).isEqualTo("sqlite");
        assertThat(dialect.activeInsertConflictStrategy())
                .isEqualTo(SqlDialect.ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING);
        assertThat(dialect.supportsSelectForUpdate()).isFalse();

        // 1. 导出 SQLite DDL 连续执行两次（幂等）并验证迁移器校验和一致
        String exportedDdl = SchemaDdlExporter.exportDdl(dialect);
        executeSqlScript(provider, exportedDdl);
        executeSqlScript(provider, exportedDdl);
        new JdbcSchemaMigrator(provider, dialect, FIXED_CLOCK).migrate();

        // 2. 验证数据库 UTC 毫秒时钟合理性
        long dbNow = new JdbcDatabaseTimeSource(provider, dialect).currentTimeMillis();
        assertThat(Math.abs(dbNow - System.currentTimeMillis())).isLessThan(60_000L);

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, codec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, codec);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, codec);
        JdbcRetentionStore retentionStore = new JdbcRetentionStore(provider, dialect);

        JobDefinition def = new JobDefinition(
                "def-sqlite-1", "default", "sqlite-job", "default", "sqlite-job",
                "SQLite Test", null, TriggerType.MANUAL, "{}", null, null,
                OverlappingPolicy.CONCURRENT, MisfirePolicy.IGNORE, 60_000L, 4, 0, 0,
                0, 1000L, 1, 0L, true, null, null, 0, 1, 300_000L, null, 0,
                null, DefinitionSource.CODE, null, 0L, 1000L, 1000L
        );
        assertThat(defStore.insertIfAbsent(def)).isTrue();

        // 3. 多行 biz_key IS NULL 共存
        execStore.enqueue(buildExec("exec-null-1", null, 1000L), BizKeyConflictPolicy.IGNORE_EXISTING);
        execStore.enqueue(buildExec("exec-null-2", null, 1001L), BizKeyConflictPolicy.IGNORE_EXISTING);
        assertThat(execStore.isActive("exec-null-1")).isTrue();
        assertThat(execStore.isActive("exec-null-2")).isTrue();

        // 4. 外层业务事务内 IGNORE_EXISTING 冲突通过 ON CONFLICT DO NOTHING 静默吸收，不中止业务事务且冷表零孤儿
        try (Connection initConn = ds.getConnection(); Statement st = initConn.createStatement()) {
            st.execute("CREATE TABLE demo_biz (id TEXT PRIMARY KEY, state TEXT NOT NULL)");
        }
        EnqueueOutcome firstOutcome = execStore.enqueue(
                buildExec("exec-biz-1", "order-100", 1000L), BizKeyConflictPolicy.IGNORE_EXISTING);
        assertThat(firstOutcome.executionId()).isEqualTo("exec-biz-1");
        assertThat(firstOutcome.wakeupNeeded()).isTrue();

        EnqueueOutcome dupOutcome = provider.executeInTransaction(() -> {
            Connection conn = provider.getConnection();
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("INSERT INTO demo_biz (id, state) VALUES ('order-100', 'NEW')");
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                provider.releaseConnection(conn);
            }
            EnqueueOutcome outcome = execStore.enqueue(
                    buildExec("exec-biz-dup", "order-100", 2000L), BizKeyConflictPolicy.IGNORE_EXISTING);
            Connection conn2 = provider.getConnection();
            try (Statement st = conn2.createStatement()) {
                st.executeUpdate("UPDATE demo_biz SET state = 'COMMITTED' WHERE id = 'order-100'");
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                provider.releaseConnection(conn2);
            }
            return outcome;
        });
        assertThat(dupOutcome.executionId()).isEqualTo("exec-biz-1");
        assertThat(dupOutcome.wakeupNeeded()).isFalse();
        assertThat(execStore.findById("exec-biz-dup")).isEmpty();
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT state FROM demo_biz WHERE id = 'order-100'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("COMMITTED");
        }

        // 5. 乐观锁 CAS 认领、日志分页、终态归档、按 bizKey 取消与 Retention 清理
        List<ClaimedExecution> claimed = transport.claimBatch(
                "sqlite-node", "default", List.of("sqlite-job"), 5000L, 65_000L, 1);
        assertThat(claimed).hasSize(1);
        transport.appendLogs(List.of(
                new ExecutionLogEntry(claimed.get(0).id(), 1, 1, "default", LogLevel.INFO, 5100L, "sqlite-ok")
        ));
        assertThat(logStore.query(claimed.get(0).id(), 1, 0L, 10)).hasSize(1);
        assertThat(transport.complete(new ExecutionCompletion(
                claimed.get(0).id(), "sqlite-node", 1, JobExecutionStatus.SUCCEEDED, 5200L, "ok", null, null, null)))
                .isTrue();

        execStore.enqueue(buildExec("exec-cancel-1", "order-cancel-1", 9000L), BizKeyConflictPolicy.IGNORE_EXISTING);
        assertThat(execStore.cancelByBizKey("default", "sqlite-job", "order-cancel-1", 5300L))
                .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
        assertThat(retentionStore.deleteExpiredTerminalExecutions(6000L, 10)).isGreaterThanOrEqualTo(1);
    }

    private static JobExecution buildExec(String id, String bizKey, long scheduledAt) {
        return new JobExecution(
                id, "default", "def-sqlite-1", "sqlite-job", "default", "sqlite-job",
                TriggerSource.ONE_SHOT, null, JobExecutionStatus.PENDING, scheduledAt,
                null, null, 1, 0, 0, null, false, bizKey, null, null, null, null, null,
                null, null, null, null, 1000L, 1000L
        );
    }

    private static void executeSqlScript(ConnectionProvider provider, String sql) throws Exception {
        Connection conn = provider.getConnection();
        try {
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
        } finally {
            provider.releaseConnection(conn);
        }
    }
}
