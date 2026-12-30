package io.github.atengk.job.engine;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1 嵌入式受控 {@code output_json} 端到端集成测试：
 * 验证合法结构化输出准确落库回读、超限输出拒绝落盘并触发 {@code OUTPUT_LIMIT_EXCEEDED} 终态失败、
 * 以及服务端存储层收口二次校验防御绕过 Worker 侧校验的超限写盘。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class StructuredOutputIntegrationTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T08:00:00Z"), ZoneOffset.UTC);

    @Test
    void persistsValidOutputJsonAndFailsWithoutTruncationWhenExceedingLimit() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_output_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        SqlDialect dialect = new H2Dialect();
        JobJsonCodec codec = new DefaultJobJsonCodec();
        new JdbcSchemaMigrator(provider, dialect, FIXED_CLOCK).migrate();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, codec, FIXED_CLOCK);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, codec, FIXED_CLOCK);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, codec, FIXED_CLOCK, 128);

        AtomicInteger overLimitAttempts = new AtomicInteger(0);

        JobEngine engine = JobEngine.builder()
                .clock(FIXED_CLOCK)
                .config(JobEngineConfig.builder()
                        .nodeId("output-node-1")
                        .schedulerEnabled(false)
                        .workerEnabled(true)
                        .retentionEnabled(false)
                        .maxOutputBytes(128)
                        .pollMinBackoff(Duration.ofMillis(10))
                        .pollMaxBackoff(Duration.ofMillis(30))
                        .build())
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(new JdbcWorkerNodeStore(provider, codec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .transactionHookRegistry(provider)
                .logStore(logStore)
                .jsonCodec(codec)
                .build();

        engine.registerHandler(new SimpleJobHandler() {
            @Override
            public String name() {
                return "output-ok-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("导出完成", "{\"count\":42,\"cursor\":\"batch-9\"}");
            }
        });
        engine.registerHandler(new SimpleJobHandler() {
            @Override
            public String name() {
                return "output-oversize-job";
            }

            @Override
            public int maxRetries() {
                return 2;
            }

            @Override
            public JobResult execute(JobContext context) {
                overLimitAttempts.incrementAndGet();
                return JobResult.ok("超限输出", "{\"blob\":\"" + "x".repeat(200) + "\"}");
            }
        });

        try {
            engine.start();

            String okExecId = engine.client().triggerDefinition("output-ok-job").id();
            JobExecution okExec = awaitTerminal(execStore, okExecId);
            assertThat(okExec.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(okExec.resultSummary()).isEqualTo("导出完成");
            assertThat(okExec.outputJson()).isEqualTo("{\"count\":42,\"cursor\":\"batch-9\"}");

            String oversizeExecId = engine.client().triggerDefinition("output-oversize-job").id();
            JobExecution oversizeExec = awaitTerminal(execStore, oversizeExecId);
            assertThat(oversizeExec.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(oversizeExec.errorCode()).isEqualTo(JobResult.ERROR_CODE_OUTPUT_LIMIT_EXCEEDED);
            assertThat(oversizeExec.outputJson()).isNull();
            assertThat(overLimitAttempts.get()).isEqualTo(1);
        } finally {
            engine.close();
        }
    }

    @Test
    void enforcesServerStoreLimitEvenWhenWorkerConfiguredWithHigherOutputLimit() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_output_srv_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        SqlDialect dialect = new H2Dialect();
        JobJsonCodec codec = new DefaultJobJsonCodec();
        new JdbcSchemaMigrator(provider, dialect, FIXED_CLOCK).migrate();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, codec, FIXED_CLOCK);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, codec, FIXED_CLOCK);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
        // 存储/中心侧收紧上限至 64 字节，Worker 侧保持宽松 1024 字节，验证中心侧防线兜底拒写并促发终态失败
        DirectJdbcTransport strictTransport = new DirectJdbcTransport(provider, dialect, logStore, codec, FIXED_CLOCK, 64);

        JobEngine engine = JobEngine.builder()
                .clock(FIXED_CLOCK)
                .config(JobEngineConfig.builder()
                        .nodeId("output-node-2")
                        .schedulerEnabled(false)
                        .workerEnabled(true)
                        .retentionEnabled(false)
                        .maxOutputBytes(1024)
                        .pollMinBackoff(Duration.ofMillis(10))
                        .pollMaxBackoff(Duration.ofMillis(30))
                        .build())
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(new JdbcWorkerNodeStore(provider, codec))
                .retentionStore(new JdbcRetentionStore(provider, dialect))
                .executionTransport(strictTransport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .transactionHookRegistry(provider)
                .logStore(logStore)
                .jsonCodec(codec)
                .build();

        engine.registerHandler(new SimpleJobHandler() {
            @Override
            public String name() {
                return "output-server-reject-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("done", "{\"data\":\"" + "z".repeat(80) + "\"}");
            }
        });

        try {
            engine.start();
            String execId = engine.client().triggerDefinition("output-server-reject-job").id();
            JobExecution exec = awaitTerminal(execStore, execId);
            assertThat(exec.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(exec.errorCode()).isEqualTo(JobResult.ERROR_CODE_OUTPUT_LIMIT_EXCEEDED);
            assertThat(exec.outputJson()).isNull();
        } finally {
            engine.close();
        }
    }

    private static JobExecution awaitTerminal(JdbcJobExecutionStore store, String executionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JobExecution exec = store.findById(executionId).orElse(null);
            if (exec != null && exec.status().isTerminal() && !store.isActive(executionId)) {
                return exec;
            }
            Thread.sleep(15);
        }
        throw new AssertionError("等待执行进入终态超时: " + executionId);
    }
}
