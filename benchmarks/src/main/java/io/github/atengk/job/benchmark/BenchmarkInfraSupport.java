package io.github.atengk.job.benchmark;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * 压测基础工具集：HikariCP 连接池创建、幂等建表与表数据复位、{@link ExecutionTransport} 空轮询计数代理与超时等待辅助。
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class BenchmarkInfraSupport {

    private BenchmarkInfraSupport() {
    }

    static HikariDataSource createDataSource(String poolName, String jdbcUrl, String user, String password, int maxPoolSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(Math.min(4, maxPoolSize));
        config.setConnectionTimeout(15_000L);
        return new HikariDataSource(config);
    }

    static ConnectionProvider connectionProvider(DataSource dataSource) {
        return new ConnectionProvider() {
            @Override
            public Connection getConnection() throws java.sql.SQLException {
                return dataSource.getConnection();
            }

            @Override
            public void releaseConnection(Connection connection) {
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (Exception ignored) {
                        // 关闭连接异常交由连接池回收
                    }
                }
            }
        };
    }

    static SqlDialect migrateAndResetTables(DataSource dataSource) throws Exception {
        ConnectionProvider provider = connectionProvider(dataSource);
        SqlDialect dialect = DialectDetector.detect(provider);
        new JdbcSchemaMigrator(provider, dialect, Clock.systemUTC()).migrate();
        clearAllRuntimeTables(dataSource);
        return dialect;
    }

    static void clearAllRuntimeTables(DataSource dataSource) throws Exception {
        String[] tables = {
                "ateng_job_execution_log",
                "ateng_job_execution_active",
                "ateng_job_execution",
                "ateng_job_definition_revision",
                "ateng_job_definition",
                "ateng_job_calendar",
                "ateng_job_worker_node"
        };
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            for (String table : tables) {
                stmt.executeUpdate("DELETE FROM " + table);
            }
        }
    }

    static long countActiveExecutions(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM ateng_job_execution_active")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (Exception ex) {
            throw new IllegalStateException("查询热表活跃执行数失败", ex);
        }
    }

    static void waitUntil(BooleanSupplier condition, Duration timeout, String description) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        if (!condition.getAsBoolean()) {
            throw new IllegalStateException("等待条件超时（" + timeout.toSeconds() + "s）: " + description);
        }
    }

    /**
     * 轻量代理 {@link ExecutionTransport}：精确记录 {@code claimBatch} 落库次数与空轮询次数。
     */
    static final class CountingExecutionTransport implements ExecutionTransport {

        private final ExecutionTransport delegate;
        private final AtomicLong totalClaimCalls = new AtomicLong();
        private final AtomicLong emptyClaimCalls = new AtomicLong();

        CountingExecutionTransport(ExecutionTransport delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate 不能为空");
        }

        long totalClaimCalls() {
            return totalClaimCalls.get();
        }

        long emptyClaimCalls() {
            return emptyClaimCalls.get();
        }

        void resetCounters() {
            totalClaimCalls.set(0L);
            emptyClaimCalls.set(0L);
        }

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId,
                                                 String workerGroup,
                                                 Collection<String> handlerNames,
                                                 long nowMs,
                                                 long leaseUntilMs,
                                                 int maxBatch) {
            totalClaimCalls.incrementAndGet();
            List<ClaimedExecution> claimed = delegate.claimBatch(nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
            if (claimed.isEmpty()) {
                emptyClaimCalls.incrementAndGet();
            }
            return claimed;
        }

        @Override
        public HeartbeatResponse heartbeat(HeartbeatRequest request) {
            return delegate.heartbeat(request);
        }

        @Override
        public void appendLogs(List<ExecutionLogEntry> entries) {
            delegate.appendLogs(entries);
        }

        @Override
        public boolean complete(ExecutionCompletion completion) {
            return delegate.complete(completion);
        }

        @Override
        public CompleteResult completeWithEvents(ExecutionCompletion completion) {
            return delegate.completeWithEvents(completion);
        }

        @Override
        public boolean retry(ExecutionRetryRequest request) {
            return delegate.retry(request);
        }

        @Override
        public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> registrations) {
            delegate.registerHandlers(nodeId, workerGroup, registrations);
        }

        @Override
        public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
            delegate.registerNodeHeartbeat(heartbeat);
        }

        @Override
        public void deregisterNode(String nodeId, long nowMs) {
            delegate.deregisterNode(nodeId, nowMs);
        }
    }
}
