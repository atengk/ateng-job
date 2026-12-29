package io.github.atengk.job.spring.tx;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SpringDataSourceConnectionProvider} 多数据源事务边界与代理包装集成测试。
 *
 * <p>覆盖物理分离双库异库 {@code @Transactional} 独立短事务落盘与防连接滞留、
 * 同库单事务 {@code TransactionalEnqueue} 原子性、{@code SUPPORTS}/{@code NOT_SUPPORTED} 非事务同步，
 * 以及 {@link TransactionAwareDataSourceProxy} / {@link LazyConnectionDataSourceProxy} 双向代理包装。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class SpringDataSourceConnectionProviderTest {

    private static JdbcDataSource newH2(String prefix) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static JobEngine startMigratedEngine(ConnectionProvider provider,
                                                 ScheduleWakeupNotifier wakeupNotifier,
                                                 boolean workerEnabled) {
        SqlDialect dialect = DialectDetector.detect(provider);
        new JdbcSchemaMigrator(provider, dialect, Clock.systemUTC()).migrate();
        DefaultJobJsonCodec codec = new DefaultJobJsonCodec();
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("tx-test-" + UUID.randomUUID().toString().substring(0, 8))
                .schedulerEnabled(false)
                .workerEnabled(workerEnabled)
                .consoleEnabled(false)
                .retentionEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();
        JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, codec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, codec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, codec))
                .executionTransport(new DirectJdbcTransport(provider, dialect, logStore, codec))
                .wakeupNotifier(wakeupNotifier)
                .transactionHookRegistry(provider)
                .logStore(logStore)
                .jsonCodec(codec)
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "order-notify";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok("notified:" + context.executionId());
                    }
                })
                .build();
        engine.start();
        return engine;
    }

    private static JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution exec = client.findExecution(executionId).orElseThrow();
            if (exec.status().isTerminal()) {
                return exec;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待任务终态超时: executionId=" + executionId);
    }

    @Test
    void separatesForeignTransactionOnPhysicalMultiDataSourceAndWakesImmediately() throws Exception {
        JdbcDataSource bizDs = newH2("biz_sep");
        JdbcDataSource jobDs = newH2("job_sep");

        JdbcTemplate bizJdbc = new JdbcTemplate(bizDs);
        bizJdbc.execute("CREATE TABLE biz_order (id VARCHAR(64) PRIMARY KEY)");

        CopyOnWriteArrayList<String> wakeups = new CopyOnWriteArrayList<>();
        InMemoryScheduleWakeupNotifier delegateWakeup = new InMemoryScheduleWakeupNotifier();
        ScheduleWakeupNotifier recordingWakeup = new ScheduleWakeupNotifier() {
            @Override
            public void notifyDue(String workerGroup) {
                wakeups.add(workerGroup);
                delegateWakeup.notifyDue(workerGroup);
            }

            @Override
            public AutoCloseable subscribe(String workerGroup, Runnable listener) {
                return delegateWakeup.subscribe(workerGroup, listener);
            }
        };

        SpringDataSourceConnectionProvider provider = new SpringDataSourceConnectionProvider(jobDs);
        TransactionTemplate bizTx = new TransactionTemplate(new DataSourceTransactionManager(bizDs));

        try (JobEngine engine = startMigratedEngine(provider, recordingWakeup, true)) {
            JobClient client = engine.client();

            // 1. 业务库 @Transactional 提交场景：enqueue/createDefinition 不抛 500，不将 jobDs 滞留绑定到业务线程，且立即触发唤醒
            AtomicReference<String> committedExecId = new AtomicReference<>();
            bizTx.executeWithoutResult(status -> {
                bizJdbc.update("INSERT INTO biz_order (id) VALUES (?)", "ORD-COMMIT");
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                assertThat(provider.isTransactionActive()).isFalse();

                int beforeWakeups = wakeups.size();
                String execId = client.enqueue(EnqueueRequest.builder("order-notify")
                        .bizKey("ORD-COMMIT")
                        .build());
                committedExecId.set(execId);

                // 异库独立短事务落盘后应立即触发唤醒，且不得将 jobDs 误绑定进业务事务同步资源表
                assertThat(wakeups.size()).isGreaterThan(beforeWakeups);
                assertThat(TransactionSynchronizationManager.hasResource(jobDs)).isFalse();

                // 同理，动态定义写入在异库事务中也不得触发 autoCommit=true 防御异常
                client.createDefinition(CreateJobDefinitionRequest.builder("dynamic-sep-job", "order-notify")
                        .triggerType(TriggerType.MANUAL)
                        .build());
            });

            assertThat(bizJdbc.queryForObject("SELECT COUNT(*) FROM biz_order WHERE id = 'ORD-COMMIT'", Integer.class))
                    .isEqualTo(1);
            assertThat(awaitTerminal(client, committedExecId.get()).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            // 2. 业务库 @Transactional 回滚场景：业务表回滚，但已独立落盘到调度库的任务仍立即获得唤醒并成功执行
            AtomicReference<String> rollbackExecId = new AtomicReference<>();
            assertThatThrownBy(() -> bizTx.executeWithoutResult(status -> {
                bizJdbc.update("INSERT INTO biz_order (id) VALUES (?)", "ORD-ROLLBACK");
                // 模拟业务代码此前还经 JdbcTemplate(jobDs) 读库导致 DataSourceUtils 往线程绑定了非事务 ConnectionHolder
                Integer probe = new JdbcTemplate(jobDs).queryForObject("SELECT 1", Integer.class);
                assertThat(probe).isEqualTo(1);
                assertThat(TransactionSynchronizationManager.hasResource(jobDs)).isTrue();
                assertThat(provider.isTransactionActive())
                        .as("即使 DataSourceUtils 已为 jobDs 绑定非事务同步连接，也不得误判为本源活跃事务")
                        .isFalse();

                int beforeWakeups = wakeups.size();
                String execId = client.enqueue(EnqueueRequest.builder("order-notify")
                        .bizKey("ORD-ROLLBACK")
                        .build());
                rollbackExecId.set(execId);
                assertThat(wakeups.size()).isGreaterThan(beforeWakeups);

                throw new IllegalStateException("模拟业务异常触发主库回滚");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(bizJdbc.queryForObject("SELECT COUNT(*) FROM biz_order WHERE id = 'ORD-ROLLBACK'", Integer.class))
                    .isZero();
            assertThat(awaitTerminal(client, rollbackExecId.get()).status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
        }
    }

    @Test
    void preservesTransactionalEnqueueAtomicityAndAfterCommitSemanticsOnSameDataSource() {
        JdbcDataSource sharedDs = newH2("shared_tx");
        JdbcTemplate jdbc = new JdbcTemplate(sharedDs);
        jdbc.execute("CREATE TABLE biz_order (id VARCHAR(64) PRIMARY KEY)");

        CopyOnWriteArrayList<String> wakeups = new CopyOnWriteArrayList<>();
        ScheduleWakeupNotifier recordingWakeup = new ScheduleWakeupNotifier() {
            @Override
            public void notifyDue(String workerGroup) {
                wakeups.add(workerGroup);
            }

            @Override
            public AutoCloseable subscribe(String workerGroup, Runnable listener) {
                return () -> {
                };
            }
        };

        SpringDataSourceConnectionProvider provider = new SpringDataSourceConnectionProvider(sharedDs);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(sharedDs);
        TransactionTemplate requiredTx = new TransactionTemplate(txManager);

        try (JobEngine engine = startMigratedEngine(provider, recordingWakeup, false)) {
            JobClient client = engine.client();

            // 1. 同库事务回滚：业务表与任务表原子同回滚，零唤醒
            int beforeRollback = wakeups.size();
            assertThatThrownBy(() -> requiredTx.executeWithoutResult(status -> {
                assertThat(provider.isTransactionActive()).isTrue();
                jdbc.update("INSERT INTO biz_order (id) VALUES (?)", "SAME-RB");
                client.enqueue(EnqueueRequest.builder("order-notify").bizKey("SAME-RB").build());
                assertThat(wakeups).hasSize(beforeRollback);
                throw new IllegalStateException("同库回滚");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_order WHERE id = 'SAME-RB'", Integer.class))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'SAME-RB'",
                    Integer.class)).isZero();
            assertThat(wakeups).hasSize(beforeRollback);

            // 2. 同库事务提交：提交前零唤醒，提交后精确触发唤醒
            int beforeCommit = wakeups.size();
            String execId = requiredTx.execute(status -> {
                jdbc.update("INSERT INTO biz_order (id) VALUES (?)", "SAME-OK");
                String id = client.enqueue(EnqueueRequest.builder("order-notify").bizKey("SAME-OK").build());
                assertThat(wakeups).as("事务未提交前不得提前唤醒").hasSize(beforeCommit);
                return id;
            });
            assertThat(execId).isNotBlank();
            assertThat(wakeups).hasSize(beforeCommit + 1);
            assertThat(client.findExecution(execId)).isPresent();

            // 3. Propagation.SUPPORTS 与 NOT_SUPPORTED（同步激活但无真实事务）：独立提交且立即唤醒，外层抛异常也不丢唤醒
            TransactionTemplate supportsTx = new TransactionTemplate(txManager);
            supportsTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
            int beforeSupports = wakeups.size();
            assertThatThrownBy(() -> supportsTx.executeWithoutResult(status -> {
                assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isTrue();
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(provider.isTransactionActive()).isFalse();

                client.enqueue(EnqueueRequest.builder("order-notify").bizKey("SUPPORTS-OK").build());
                assertThat(wakeups).hasSize(beforeSupports + 1);
                throw new IllegalStateException("非事务方法后续异常");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'SUPPORTS-OK'",
                    Integer.class)).isEqualTo(1);

            TransactionTemplate notSupportedTx = new TransactionTemplate(txManager);
            notSupportedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            int beforeNotSupported = wakeups.size();
            requiredTx.executeWithoutResult(outer -> notSupportedTx.executeWithoutResult(inner -> {
                assertThat(provider.isTransactionActive()).isFalse();
                client.enqueue(EnqueueRequest.builder("order-notify").bizKey("NOT-SUP-OK").build());
                assertThat(wakeups).hasSize(beforeNotSupported + 1);
            }));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ateng_job_execution WHERE biz_key = 'NOT-SUP-OK'",
                    Integer.class)).isEqualTo(1);
        }
    }

    @Test
    void handlesBidirectionalDelegatingDataSourceProxies() throws Exception {
        // 方向 A：事务管理器绑定底层 rawDs，ateng-job 持有 TransactionAwareDataSourceProxy(rawDs)
        JdbcDataSource rawDsA = newH2("proxy_a");
        JdbcDataSource foreignDs = newH2("proxy_foreign");
        DataSource proxyA = new TransactionAwareDataSourceProxy(rawDsA);
        SpringDataSourceConnectionProvider providerA = new SpringDataSourceConnectionProvider(proxyA);

        TransactionTemplate txOnRawA = new TransactionTemplate(new DataSourceTransactionManager(rawDsA));
        AtomicInteger deferredCountA = new AtomicInteger();
        txOnRawA.executeWithoutResult(status -> {
            assertThat(providerA.isTransactionActive()).isTrue();
            try {
                Connection conn = providerA.getConnection();
                assertThat(conn.getAutoCommit()).isFalse();
                providerA.releaseConnection(conn);
                assertThat(conn.isClosed()).isFalse();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            providerA.afterCommit(deferredCountA::incrementAndGet);
            assertThat(deferredCountA.get()).isZero();
        });
        assertThat(deferredCountA.get()).isEqualTo(1);

        // 异库事务下持有 TransactionAwareDataSourceProxy(rawDsA) 也不得把 rawDsA 误绑到异库事务同步中
        TransactionTemplate foreignTx = new TransactionTemplate(new DataSourceTransactionManager(foreignDs));
        AtomicInteger immediateCount = new AtomicInteger();
        foreignTx.executeWithoutResult(status -> {
            assertThat(providerA.isTransactionActive()).isFalse();
            try {
                Connection conn = providerA.getConnection();
                assertThat(conn.getAutoCommit()).isTrue();
                providerA.releaseConnection(conn);
                assertThat(conn.isClosed()).isTrue();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertThat(TransactionSynchronizationManager.hasResource(rawDsA)).isFalse();
            assertThat(TransactionSynchronizationManager.hasResource(proxyA)).isFalse();
            providerA.afterCommit(immediateCount::incrementAndGet);
            assertThat(immediateCount.get()).isEqualTo(1);
        });

        // 方向 B：事务管理器绑定 LazyConnectionDataSourceProxy(rawDsB)，ateng-job 直接持有底层 rawDsB
        JdbcDataSource rawDsB = newH2("proxy_b");
        DataSource lazyProxyB = new LazyConnectionDataSourceProxy(rawDsB);
        SpringDataSourceConnectionProvider providerB = new SpringDataSourceConnectionProvider(rawDsB);

        TransactionTemplate txOnLazyB = new TransactionTemplate(new DataSourceTransactionManager(lazyProxyB));
        AtomicInteger deferredCountB = new AtomicInteger();
        txOnLazyB.executeWithoutResult(status -> {
            assertThat(providerB.isTransactionActive()).isTrue();
            try {
                Connection conn = providerB.getConnection();
                assertThat(conn.getAutoCommit()).isFalse();
                providerB.releaseConnection(conn);
                assertThat(conn.isClosed()).isFalse();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            providerB.afterCommit(deferredCountB::incrementAndGet);
            assertThat(deferredCountB.get()).isZero();
        });
        assertThat(deferredCountB.get()).isEqualTo(1);
    }
}
