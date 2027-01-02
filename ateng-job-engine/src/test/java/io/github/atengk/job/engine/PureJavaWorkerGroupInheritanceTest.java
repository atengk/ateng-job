package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 纯 Java 模式下 {@code JobHandler.workerGroup()} 缺省继承 {@code JobEngineConfig.workerGroup()}
 * 与 {@code WorkerNode} 心跳上报一致性测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class PureJavaWorkerGroupInheritanceTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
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

    @Test
    void inheritsEngineWorkerGroupForDefaultHandlerAndClaimsScheduledCronExecution() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T00:00:00Z"));
        AtomicInteger runs = new AtomicInteger();

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "pure-cron-tick";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                runs.incrementAndGet();
                return JobResult.ok("tick-" + ctx.workerGroup());
            }
        };

        try (JobEngine engine = createEngine(clock, "pure-node-1", "batch", true, handler)) {
            engine.start();
            JobClient client = engine.client();

            // 1. 首次自动建档的定义应继承 JobEngineConfig.workerGroup("batch")
            JobDefinition autoRegistered = client.findDefinition(TenantScope.DEFAULT_ID, "pure-cron-tick").orElseThrow();
            assertThat(autoRegistered.workerGroup()).isEqualTo("batch");

            // 2. 动态创建归属 batch 组的秒级 Cron 任务并触发扫描，验证被同一处理器正常认领成功
            client.createDefinition(CreateJobDefinitionRequest.builder("pure-cron-every-sec", "pure-cron-tick")
                    .workerGroup("batch")
                    .cron("0/1 * * * * *", ZoneId.of("Asia/Shanghai"))
                    .build());

            clock.advance(Duration.ofSeconds(1));
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);

            JobExecution terminal = awaitFirstTerminalExecution(client, "pure-cron-every-sec");
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.workerGroup()).isEqualTo("batch");
            assertThat(terminal.resultSummary()).isEqualTo("tick-batch");
            assertThat(runs.get()).isEqualTo(1);

            WorkerNodeInfo node = client.findWorkerNode("pure-node-1").orElseThrow();
            assertThat(node.workerGroup()).isEqualTo("batch");
            assertThat(node.registeredHandlers()).containsExactly("pure-cron-tick");
        }

        // 额外确认 JobEngineConfig 对首尾空白的 workerGroup 做规范化裁剪，与 resolveWorkerGroup 一致
        JobEngineConfig trimmed = JobEngineConfig.builder().workerGroup("  batch  ").build();
        assertThat(trimmed.workerGroup()).isEqualTo("batch");
    }

    @Test
    void respectsExplicitHandlerWorkerGroupAndReportsOnlyClaimableHandlersInNodeHeartbeat() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T00:00:00Z"));

        SimpleJobHandler inheritedHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "inherited-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("inherited-ok");
            }
        };
        SimpleJobHandler explicitHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "explicit-special-job";
            }

            @Override
            public String workerGroup() {
                return "special";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok("special-ok");
            }
        };

        try (JobEngine engine = createEngine(clock, "pure-node-2", "batch", true, inheritedHandler, explicitHandler)) {
            engine.start();
            JobClient client = engine.client();

            assertThat(client.findDefinition("inherited-job").orElseThrow().workerGroup()).isEqualTo("batch");
            assertThat(client.findDefinition("explicit-special-job").orElseThrow().workerGroup()).isEqualTo("special");

            // 节点心跳在 workerGroup="batch" 下仅上报真正归属 batch 组的可认领处理器，避免谎报 special 组处理器
            WorkerNodeInfo node = client.findWorkerNode("pure-node-2").orElseThrow();
            assertThat(node.workerGroup()).isEqualTo("batch");
            assertThat(node.registeredHandlers()).containsExactly("inherited-job");

            // 显式归属 special 组的处理器仍能被本节点正确认领执行
            JobExecution specialExec = client.triggerDefinition("explicit-special-job");
            JobExecution specialDone = awaitTerminal(client, specialExec.id());
            assertThat(specialDone.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(specialDone.resultSummary()).isEqualTo("special-ok");

            // 若在 batch 组下误绑定了一个仅归属 special 组的 handler，应被识别为 batch 组未注册定义
            client.createDefinition(CreateJobDefinitionRequest.builder("mismatched-batch-def", "explicit-special-job")
                    .workerGroup("batch")
                    .build());
            assertThat(engine.findUnregisteredDefinitions("batch"))
                    .extracting(JobDefinition::definitionKey)
                    .containsExactly("mismatched-batch-def");
        }
    }

    @Test
    void schedulerOnlyNodeDoesNotAdvertiseRegisteredHandlersInHeartbeat() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-29T00:00:00Z"));
        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "non-worker-handler";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                return JobResult.ok();
            }
        };

        try (JobEngine engine = createEngine(clock, "sched-only-node", "batch", false, handler)) {
            engine.start();
            WorkerNodeInfo node = engine.client().findWorkerNode("sched-only-node").orElseThrow();
            assertThat(node.workerGroup()).isEqualTo("batch");
            assertThat(node.registeredHandlers()).isEmpty();
        }
    }

    @Test
    void rejectsOverlongOrControlCharNodeIdAndWorkerGroupInEngineConfig() {
        assertThatThrownBy(() -> JobEngineConfig.builder().nodeId("n".repeat(129)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");
        assertThatThrownBy(() -> JobEngineConfig.builder().nodeId("pure-node\r\n").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
        assertThatThrownBy(() -> JobEngineConfig.builder().workerGroup("g".repeat(65)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64");
        assertThatThrownBy(() -> JobEngineConfig.builder().workerGroup("bad\tgroup").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
    }

    private static JobEngine createEngine(Clock clock,
                                          String nodeId,
                                          String workerGroup,
                                          boolean workerEnabled,
                                          SimpleJobHandler... handlers) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:pure_group_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        new JdbcSchemaMigrator(provider, dialect, clock).migrate();

        JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        JobEngine.Builder builder = JobEngine.builder()
                .clock(clock)
                .config(JobEngineConfig.builder()
                        .nodeId(nodeId)
                        .workerGroup(workerGroup)
                        .schedulerEnabled(true)
                        .workerEnabled(workerEnabled)
                        .consoleEnabled(false)
                        .pollMinBackoff(Duration.ofMillis(15))
                        .pollMaxBackoff(Duration.ofMillis(50))
                        .schedulerScanInterval(Duration.ofHours(1))
                        .heartbeatInterval(Duration.ofHours(1))
                        .leaseSweepInterval(Duration.ofHours(1))
                        .retentionEnabled(false)
                        .build())
                .definitionStore(new JdbcJobDefinitionStore(provider, dialect, jsonCodec))
                .executionStore(new JdbcJobExecutionStore(provider, dialect, jsonCodec))
                .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .jsonCodec(jsonCodec);
        for (SimpleJobHandler handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    private static JobExecution awaitFirstTerminalExecution(JobClient client, String definitionKey)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            List<JobExecution> list = client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, definitionKey, 10);
            if (!list.isEmpty() && list.get(0).status().isTerminal()) {
                return list.get(0);
            }
            Thread.sleep(20L);
        }
        List<JobExecution> current = client.findExecutionsByDefinition(TenantScope.DEFAULT_ID, definitionKey, 10);
        throw new AssertionError("等待任务进入终态超时: definitionKey=" + definitionKey + ", current=" + current);
    }

    private static JobExecution awaitTerminal(JobClient client, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution latest = client.findExecution(executionId).orElseThrow();
            if (latest.status().isTerminal()) {
                return latest;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("等待执行完成超时: executionId=" + executionId);
    }
}
