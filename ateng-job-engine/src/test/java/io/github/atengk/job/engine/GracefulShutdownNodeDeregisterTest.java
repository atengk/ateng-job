package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.WorkerNodeStore;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link JobEngine#close()} 两阶段优雅排空与 {@code WorkerNode} 主动注销下线集成测试。
 *
 * <p>覆盖排空成功即时置 {@code OFFLINE} 与 {@code active_count=0}、长排空期租约续期保活防双跑、
 * 排空超时强停不吞 {@code failoverMaxRetries}、纯调度/纯控制台节点下线、同 {@code nodeId} 极速重启
 * 时间戳 Fencing，以及下线异常兜底不阻塞退出。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class GracefulShutdownNodeDeregisterTest {

    private static JdbcDataSource createMigratedH2(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:shutdown_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        new JdbcSchemaMigrator(provider, dialect, clock).migrate();
        return ds;
    }

    private static JobEngine buildEngine(JdbcDataSource ds,
                                         Clock clock,
                                         JobEngineConfig config,
                                         ExecutionTransport transportOverride,
                                         SimpleJobHandler... handlers) {
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JobJsonCodec codec = new DefaultJobJsonCodec();
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        ExecutionTransport transport = transportOverride != null
                ? transportOverride
                : new DirectJdbcTransport(provider, dialect, logStore, codec);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, codec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, codec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, codec))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(codec);
        for (SimpleJobHandler handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    @Test
    void drainsInFlightJobWithLiveLeaseRenewalThenMarksNodeOfflineAndZeroesActiveCount() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T00:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JobJsonCodec codec = new DefaultJobJsonCodec();
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport delegate = new DirectJdbcTransport(provider, dialect, logStore, codec);

        AtomicInteger leaseHeartbeatsDuringDrain = new AtomicInteger(0);
        AtomicInteger nodeHeartbeatsAfterOffline = new AtomicInteger(0);
        CountDownLatch enteredJob = new CountDownLatch(1);
        CountDownLatch drainLeaseRenewed = new CountDownLatch(1);
        CountDownLatch releaseJob = new CountDownLatch(1);
        VolatileFlagHolder closingState = new VolatileFlagHolder();

        ExecutionTransport spyTransport = new SpyTransport(delegate) {
            @Override
            public HeartbeatResponse heartbeat(HeartbeatRequest request) {
                if (closingState.closing) {
                    leaseHeartbeatsDuringDrain.incrementAndGet();
                    drainLeaseRenewed.countDown();
                }
                return super.heartbeat(request);
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                if (closingState.deregistered) {
                    nodeHeartbeatsAfterOffline.incrementAndGet();
                }
                super.registerNodeHeartbeat(heartbeat);
            }

            @Override
            public void deregisterNode(String nodeId, long offlineAtMs) {
                super.deregisterNode(nodeId, offlineAtMs);
                closingState.deregistered = true;
            }
        };

        SimpleJobHandler drainJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "graceful-drain-job";
            }

            @Override
            public JobResult execute(JobContext context) throws Exception {
                enteredJob.countDown();
                assertThat(releaseJob.await(10, TimeUnit.SECONDS)).isTrue();
                return JobResult.ok("graceful-done");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("rel-sigterm-node")
                .schedulerEnabled(true)
                .workerEnabled(true)
                .consoleEnabled(true)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofMillis(60))
                .leaseDuration(Duration.ofSeconds(10))
                .shutdownTimeout(Duration.ofSeconds(5))
                .retentionEnabled(false)
                .build();

        JobEngine engine = buildEngine(ds, clock, config, spyTransport, drainJob);
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try {
            engine.start();
            JobClient client = engine.client();
            String execId = client.enqueue(EnqueueRequest.immediate("graceful-drain-job", null));
            assertThat(enteredJob.await(5, TimeUnit.SECONDS)).isTrue();

            // 触发节点心跳确认排空前处于 ONLINE 且 activeCount == 1
            engine.sendNodeHeartbeatOnce();
            WorkerNodeInfo runningSnap = client.findWorkerNode("rel-sigterm-node").orElseThrow();
            assertThat(runningSnap.status()).isEqualTo(WorkerNodeStatus.ONLINE);
            assertThat(runningSnap.activeCount()).isEqualTo(1);

            // 推进时钟后并发触发优雅停机：isRunning() 必须立即变 false，但排空期内仍继续租约续期
            clock.advance(Duration.ofSeconds(3));
            closingState.closing = true;
            Future<?> closeFuture = closer.submit(engine::close);

            // 等待排空期间至少完成一次租约续期，验证心跳线程未提前被杀掉
            assertThat(drainLeaseRenewed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.isRunning())
                    .as("进入 close() 后 isRunning() 必须立即翻转 false，便于就绪探针摘流")
                    .isFalse();
            assertThat(leaseHeartbeatsDuringDrain.get()).isGreaterThan(0);

            // 放行在途任务自然结束，等待 close() 完整收尾
            clock.advance(Duration.ofSeconds(1));
            long expectedOfflineAt = clock.millis();
            releaseJob.countDown();
            closeFuture.get(5, TimeUnit.SECONDS);

            // 1. 在途任务成功落终态 SUCCEEDED
            JobExecution finished = client.findExecution(execId).orElseThrow();
            assertThat(finished.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(finished.resultSummary()).isEqualTo("graceful-done");

            // 2. WorkerNode 立即标记 OFFLINE、activeCount 清零、lastHeartbeatAt 刷新为下线时刻，且无迟到心跳反写 ONLINE
            WorkerNodeStore nodeStore = new JdbcWorkerNodeStore(provider, codec);
            WorkerNodeInfo offlineSnap = nodeStore.findByNodeId("rel-sigterm-node").orElseThrow();
            assertThat(offlineSnap.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
            assertThat(offlineSnap.activeCount()).isZero();
            assertThat(offlineSnap.lastHeartbeatAt()).isEqualTo(expectedOfflineAt);
            assertThat(nodeHeartbeatsAfterOffline.get()).isZero();
        } finally {
            releaseJob.countDown();
            closer.shutdownNow();
        }
    }

    @Test
    void shutdownTimeoutEvictionPreservesFailoverRecoveryAndMarksNodeOffline() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T01:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interruptedInHandler = new CountDownLatch(1);

        SimpleJobHandler slowJob = new SimpleJobHandler() {
            @Override
            public String name() {
                return "slow-evicted-job";
            }

            @Override
            public int failoverMaxRetries() {
                return 1;
            }

            @Override
            public JobResult execute(JobContext context) throws Exception {
                entered.countDown();
                try {
                    Thread.sleep(60_000L);
                    return JobResult.ok("unexpected");
                } catch (InterruptedException ex) {
                    interruptedInHandler.countDown();
                    throw ex;
                }
            }
        };

        JobEngineConfig shuttingDownCfg = JobEngineConfig.builder()
                .nodeId("evicted-node")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(50))
                .heartbeatInterval(Duration.ofHours(1))
                .leaseDuration(Duration.ofSeconds(10))
                .shutdownTimeout(Duration.ofMillis(180))
                .retentionEnabled(false)
                .build();

        JobEngineConfig sweeperCfg = JobEngineConfig.builder()
                .nodeId("survivor-scheduler")
                .schedulerEnabled(true)
                .workerEnabled(false)
                .consoleEnabled(false)
                .heartbeatInterval(Duration.ofHours(1))
                .leaseSweepInterval(Duration.ofHours(1))
                .retentionEnabled(false)
                .build();

        String execId;
        JobEngine evictedEngine = buildEngine(ds, clock, shuttingDownCfg, null, slowJob);
        evictedEngine.start();
        execId = evictedEngine.client().enqueue(EnqueueRequest.immediate("slow-evicted-job", null));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        // 触发停机超时强停：即使超时，节点依然必须置 OFFLINE + activeCount=0
        clock.advance(Duration.ofSeconds(1));
        evictedEngine.close();
        assertThat(interruptedInHandler.await(3, TimeUnit.SECONDS)).isTrue();

        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        JobJsonCodec codec = new DefaultJobJsonCodec();
        WorkerNodeInfo evictedNode = new JdbcWorkerNodeStore(provider, codec).findByNodeId("evicted-node").orElseThrow();
        assertThat(evictedNode.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
        assertThat(evictedNode.activeCount()).isZero();

        // 关键契约：停机超时强停绝不写入不可恢复的 FAILED(INTERRUPTED)，保留 RUNNING 待存活节点按 failoverMaxRetries 回收
        JobExecution afterEvict = evictedEngine.client().findExecution(execId).orElseThrow();
        assertThat(afterEvict.status()).isEqualTo(JobExecutionStatus.RUNNING);
        assertThat(evictedEngine.client().isExecutionActive(execId)).isTrue();

        // 租约过期后，存活调度节点应将其回收为 PENDING（attempt=2, failoverAttempts=1）
        try (JobEngine survivor = buildEngine(ds, clock, sweeperCfg, null)) {
            survivor.start();
            clock.advance(Duration.ofSeconds(15));
            assertThat(survivor.sweepExpiredLeasesOnce()).isEqualTo(1);

            JobExecution recovered = survivor.client().findExecution(execId).orElseThrow();
            assertThat(recovered.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(recovered.attempt()).isEqualTo(2);
            assertThat(recovered.failoverAttempts()).isEqualTo(1);
        }

        // 存活纯调度节点（workerEnabled=false）关闭后也应主动置为 OFFLINE
        WorkerNodeInfo survivorNode = new JdbcWorkerNodeStore(provider, codec)
                .findByNodeId("survivor-scheduler").orElseThrow();
        assertThat(survivorNode.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
        assertThat(survivorNode.activeCount()).isZero();
    }

    @Test
    void protectsFastRestartedSameNodeIdWithTimestampFencingAndSwallowsDeregisterFailure() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T02:00:00Z"));
        JdbcDataSource ds = createMigratedH2(clock);
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JobJsonCodec codec = new DefaultJobJsonCodec();
        DirectJdbcTransport transport = new DirectJdbcTransport(
                provider, dialect, new JdbcJobLogStore(provider, dialect), codec);
        WorkerNodeStore nodeStore = new JdbcWorkerNodeStore(provider, codec);

        // 1. 模拟同名 nodeId 在 T+10s 极速重启上线后，收到来自旧进程 T+5s 的迟到下线请求：不得误杀新实例
        long oldOfflineAt = clock.millis() + 5_000L;
        long restartedAt = clock.millis() + 10_000L;
        transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                "pod-stateful-0", "orders", "host-a", "10.0.0.1",
                0b111, List.of("job-a"), 8, 2, restartedAt, restartedAt));

        transport.deregisterNode("pod-stateful-0", oldOfflineAt);
        WorkerNodeInfo stillOnline = nodeStore.findByNodeId("pod-stateful-0").orElseThrow();
        assertThat(stillOnline.status()).isEqualTo(WorkerNodeStatus.ONLINE);
        assertThat(stillOnline.activeCount()).isEqualTo(2);
        assertThat(stillOnline.lastHeartbeatAt()).isEqualTo(restartedAt);

        // 收到 >= lastHeartbeatAt 的合法下线请求时立即置 OFFLINE + activeCount=0
        long validOfflineAt = restartedAt + 1_000L;
        transport.deregisterNode("pod-stateful-0", validOfflineAt);
        WorkerNodeInfo offline = nodeStore.findByNodeId("pod-stateful-0").orElseThrow();
        assertThat(offline.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
        assertThat(offline.activeCount()).isZero();
        assertThat(offline.lastHeartbeatAt()).isEqualTo(validOfflineAt);

        // 2. 注销下线发生数据库/传输异常时，JobEngine.close() 仅记 WARN 且绝不向外抛异常阻塞退出
        ExecutionTransport failingDeregister = new SpyTransport(transport) {
            @Override
            public void deregisterNode(String nodeId, long offlineAtMs) {
                throw new IllegalStateException("simulated db down during shutdown");
            }
        };
        JobEngineConfig consoleOnlyCfg = JobEngineConfig.builder()
                .nodeId("console-only-node")
                .schedulerEnabled(false)
                .workerEnabled(false)
                .consoleEnabled(true)
                .heartbeatInterval(Duration.ofHours(1))
                .retentionEnabled(false)
                .build();

        JobEngine consoleEngine = buildEngine(ds, clock, consoleOnlyCfg, failingDeregister);
        consoleEngine.start();
        assertThatCode(consoleEngine::close).doesNotThrowAnyException();
        assertThat(consoleEngine.isRunning()).isFalse();
    }

    private static final class VolatileFlagHolder {
        private volatile boolean closing = false;
        private volatile boolean deregistered = false;
    }

    private static class SpyTransport implements ExecutionTransport {
        private final ExecutionTransport delegate;

        private SpyTransport(ExecutionTransport delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                 long nowMs, long leaseUntilMs, int maxBatch) {
            return delegate.claimBatch(nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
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
        public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
            delegate.registerNodeHeartbeat(heartbeat);
        }

        @Override
        public void deregisterNode(String nodeId, long offlineAtMs) {
            delegate.deregisterNode(nodeId, offlineAtMs);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong epochMillis;
        private final ZoneId zone;

        private MutableClock(Instant initial) {
            this(initial.toEpochMilli(), ZoneOffset.UTC);
        }

        private MutableClock(long epochMillis, ZoneId zone) {
            this.epochMillis = new AtomicLong(epochMillis);
            this.zone = zone;
        }

        private void advance(Duration duration) {
            epochMillis.addAndGet(duration.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(epochMillis.get(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMillis.get());
        }
    }
}
