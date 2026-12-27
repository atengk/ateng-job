package io.github.atengk.job.engine;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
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
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JobEngine} 观测回调、W3C {@code trace_parent} 透传与未注册定义告警测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JobEngineObservationTest {

    @Test
    void propagatesTraceParentRecordsObservationCallbacksAndDetectsUnregisteredDefinitions() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:obs_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-27T12:00:00Z"), ZoneOffset.UTC);
        H2Dialect dialect = new H2Dialect();
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        DefaultJobJsonCodec codec = new DefaultJobJsonCodec();
        new JdbcSchemaMigrator(provider, dialect, fixedClock).migrate();

        String expectedTraceParent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        AtomicReference<String> capturedTrace = new AtomicReference<>();
        AtomicInteger enqueued = new AtomicInteger();
        AtomicInteger claimed = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger scopeOpened = new AtomicInteger();
        AtomicInteger scopeClosed = new AtomicInteger();

        JobObservationListener listener = new JobObservationListener() {
            @Override
            public void onEnqueue(String tenantId, String definitionKey, String workerGroup, boolean wakeupNeeded) {
                enqueued.incrementAndGet();
            }

            @Override
            public void onClaimed(String workerGroup, int count) {
                claimed.addAndGet(count);
            }

            @Override
            public ExecutionScope beforeExecute(JobContext context) {
                scopeOpened.incrementAndGet();
                return scopeClosed::incrementAndGet;
            }

            @Override
            public void onCompleted(String tenantId,
                                    String definitionKey,
                                    String workerGroup,
                                    JobExecutionStatus status,
                                    long durationMs) {
                assertThat(status).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(durationMs).isGreaterThanOrEqualTo(0L);
                completed.incrementAndGet();
            }
        };

        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, codec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, codec);

        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId("obs-node")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .retentionEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(fixedClock)
                .config(cfg)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(new JdbcWorkerNodeStore(provider, codec))
                .executionTransport(new DirectJdbcTransport(provider, dialect, logStore, codec))
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(codec)
                .traceContextProvider(() -> expectedTraceParent)
                .observationListener(listener)
                .build()) {
            engine.registerHandler(new SimpleJobHandler() {
                @Override
                public String name() {
                    return "obs-job";
                }

                @Override
                public JobResult execute(JobContext ctx) {
                    capturedTrace.set(ctx.traceParent());
                    return JobResult.ok("done");
                }
            });
            engine.start();

            String execId = engine.client().enqueue(EnqueueRequest.oneShot("obs-job", null));
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (System.nanoTime() < deadline) {
                JobExecution snap = engine.client().findExecution(execId).orElseThrow();
                if (snap.status().isTerminal()) {
                    assertThat(snap.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(snap.traceParent()).isEqualTo(expectedTraceParent);
                    break;
                }
                Thread.sleep(20);
            }

            assertThat(capturedTrace.get()).isEqualTo(expectedTraceParent);
            assertThat(enqueued.get()).isEqualTo(1);
            assertThat(claimed.get()).isEqualTo(1);
            assertThat(scopeOpened.get()).isEqualTo(1);
            assertThat(scopeClosed.get()).isEqualTo(1);
            assertThat(completed.get()).isEqualTo(1);
            assertThat(engine.findUnregisteredDefinitions()).isEmpty();
        }

        // 重启但不注册 obs-job：DB 定义必须保留且被标记为未注册
        try (JobEngine restarted = JobEngine.builder()
                .clock(fixedClock)
                .config(cfg)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(new JdbcWorkerNodeStore(provider, codec))
                .executionTransport(new DirectJdbcTransport(provider, dialect, logStore, codec))
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(codec)
                .build()) {
            restarted.start();
            List<JobDefinition> unregistered = restarted.findUnregisteredDefinitions();
            assertThat(unregistered).hasSize(1);
            assertThat(unregistered.get(0).definitionKey()).isEqualTo("obs-job");
            assertThat(restarted.client().findDefinition(TenantScope.DEFAULT_ID, "obs-job")).isPresent();
        }
    }
}
