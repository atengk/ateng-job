package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.plugin.log.loki.spring.AtengJobLokiLogAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝三（Grafana Loki 3.0+ 纯 JDK 零 SDK 日志存储）· 测试接缝 5（Testcontainers）真实容器端到端集成测试
 * （由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整覆盖真实 Grafana Loki 3.7 容器（启用 {@code allow_structured_metadata: true} + {@code tsdb v13}）：
 * <ol>
 *   <li>高吞吐微批写入（650 行跨 7 批 GZIP 推送）与 {@code (attempt, seq)} 精准增量分页读取，
 *       并直查 Loki {@code /loki/api/v1/labels} 实证索引标签严格低基数（无 {@code execution_id}/{@code attempt}/{@code seq} 污染）；</li>
 *   <li>真实作业业务重试跨 {@code attempt=1} 与 {@code attempt=2} 日志严格隔离；</li>
 *   <li>真实 Loki {@code WebSocket /loki/api/v1/tail} 实时尾随（零降级）与关闭 WS 走 {@code query_range}
 *       短轮询两条路径完整贯穿至执行终态排空回调唯一一次 {@code onComplete()}；</li>
 *   <li>Spring Boot 自动装配端到端接管默认 {@code JobLogStore} 并完成真实任务执行与日志读回。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class LokiJobLogStoreIntegrationIT {

    private static final Logger log = LoggerFactory.getLogger(LokiJobLogStoreIntegrationIT.class);
    private static final DockerImageName LOKI_IMAGE = DockerImageName.parse("grafana/loki:3.7.11");

    private static GenericContainer<?> lokiContainer;
    private static String lokiEndpoint;

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @BeforeAll
    static void startLokiContainer() {
        lokiContainer = new GenericContainer<>(LOKI_IMAGE)
                .withExposedPorts(3100)
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("loki-test-config.yaml"),
                        "/etc/loki/local-config.yaml")
                .withCommand("-config.file=/etc/loki/local-config.yaml")
                .waitingFor(Wait.forHttp("/ready")
                        .forPort(3100)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(60)));
        lokiContainer.start();
        lokiEndpoint = "http://" + lokiContainer.getHost() + ":" + lokiContainer.getMappedPort(3100);
        log.info("真实 Grafana Loki 3.7 容器已就绪: {}", lokiEndpoint);
    }

    @AfterAll
    static void stopLokiContainer() {
        if (lokiContainer != null) {
            lokiContainer.stop();
        }
    }

    @Test
    void persistsMicroBatchLogsWithStrictLowCardinalityLabelsAndStructuredMetadataPagination() throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        LokiLogStoreConfig lokiConfig = LokiLogStoreConfig.builder()
                .endpoint(lokiEndpoint)
                .serviceLabel("ateng-job-it")
                .defaultWorkerGroup("orders")
                .gzipEnabled(true)
                .maxQueryLimit(200)
                .build();

        AtomicReference<Boolean> ranOnVirtualThread = new AtomicReference<>(Boolean.FALSE);
        int totalLines = 650;
        SimpleJobHandler batchLogHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "loki-micro-batch-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ranOnVirtualThread.set(isCurrentThreadVirtual());
                for (int i = 1; i <= totalLines; i++) {
                    if (i % 50 == 0) {
                        ctx.logWarn("micro-batch-line-" + i);
                    } else {
                        ctx.logInfo("micro-batch-line-" + i);
                    }
                }
                return JobResult.ok("logged-" + totalLines);
            }
        };

        boolean expectVirtualThreads = Boolean.getBoolean("ateng.job.virtual-threads")
                && Runtime.version().feature() >= 21;

        try (LokiJobLogStore lokiLogStore = new LokiJobLogStore(
                lokiConfig, LokiExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("loki-it-batch-node")
                             .workerGroup("orders")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(100))
                             .logBatchSize(100)
                             .logFlushInterval(Duration.ofMillis(50))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, lokiLogStore, jsonCodec))
                     .logStore(lokiLogStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(batchLogHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate("loki-micro-batch-job", null));
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(15));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            // 使用较小分页逐页按 afterSeq 递增拉取全部 650 行，验证零丢行、零重复与严格顺序
            List<ExecutionLogEntry> all = awaitAllLogs(engine.client(), execId, 1, totalLines, 150, Duration.ofSeconds(10));
            assertThat(all).hasSize(totalLines);
            for (int i = 0; i < totalLines; i++) {
                ExecutionLogEntry entry = all.get(i);
                assertThat(entry.executionId()).isEqualTo(execId);
                assertThat(entry.attempt()).isEqualTo(1);
                assertThat(entry.seq()).isEqualTo(i + 1L);
                assertThat(entry.message()).isEqualTo("micro-batch-line-" + (i + 1));
                assertThat(entry.level()).isEqualTo(((i + 1) % 50 == 0) ? LogLevel.WARN : LogLevel.INFO);
            }

            // 直查真实 Loki 索引 Label 列表，严格实证高基数字段未落入索引标签（全部存 Structured Metadata）
            String labelsJson = fetchLokiLabelsJson();
            assertThat(labelsJson)
                    .contains("\"service\"")
                    .contains("\"tenant_id\"")
                    .contains("\"worker_group\"")
                    .doesNotContain("\"execution_id\"")
                    .doesNotContain("\"attempt\"")
                    .doesNotContain("\"seq\"")
                    .doesNotContain("\"level\"")
                    .doesNotContain("\"logged_at_ms\"");

            if (expectVirtualThreads) {
                assertThat(ranOnVirtualThread.get())
                        .as("JDK 21+ 开启 -Dateng.job.virtual-threads=true 时任务须运行于虚拟线程")
                        .isTrue();
            }
        }
    }

    @Test
    void isolatesLogsAcrossRetryAttemptsInRealLoki() throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        LokiLogStoreConfig lokiConfig = LokiLogStoreConfig.builder()
                .endpoint(lokiEndpoint)
                .serviceLabel("ateng-job-it")
                .defaultWorkerGroup("retry-group")
                .build();

        SimpleJobHandler retryHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "loki-retry-isolation-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                int attempt = ctx.attempt();
                if (attempt == 1) {
                    for (int i = 1; i <= 5; i++) {
                        ctx.logWarn("attempt1-log-" + i);
                    }
                    throw new IllegalStateException("first attempt simulated failure");
                }
                for (int i = 1; i <= 6; i++) {
                    ctx.logInfo("attempt2-log-" + i);
                }
                return JobResult.ok("recovered-on-attempt-2");
            }
        };

        try (LokiJobLogStore lokiLogStore = new LokiJobLogStore(
                lokiConfig, LokiExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("loki-it-retry-node")
                             .workerGroup("retry-group")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logFlushInterval(Duration.ofMillis(40))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, lokiLogStore, jsonCodec))
                     .logStore(lokiLogStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(retryHandler)
                     .build()) {

            engine.start();
            engine.client().createDefinition(CreateJobDefinitionRequest.builder("loki-retry-def", "loki-retry-isolation-job")
                    .workerGroup("retry-group")
                    .maxRetries(1)
                    .retryBackoffMs(50L)
                    .build());

            String execId = engine.client().triggerDefinition("loki-retry-def").id();
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(15));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.attempt()).isEqualTo(2);

            List<ExecutionLogEntry> attempt1Logs = awaitAllLogs(engine.client(), execId, 1, 5, 50, Duration.ofSeconds(10));
            List<ExecutionLogEntry> attempt2Logs = awaitAllLogs(engine.client(), execId, 2, 6, 50, Duration.ofSeconds(10));

            assertThat(attempt1Logs).extracting(ExecutionLogEntry::attempt).containsOnly(1);
            assertThat(attempt1Logs.subList(0, 5)).extracting(ExecutionLogEntry::message)
                    .containsExactly("attempt1-log-1", "attempt1-log-2", "attempt1-log-3", "attempt1-log-4", "attempt1-log-5");

            assertThat(attempt2Logs).hasSize(6);
            assertThat(attempt2Logs).extracting(ExecutionLogEntry::attempt).containsOnly(2);
            assertThat(attempt2Logs).extracting(ExecutionLogEntry::message)
                    .containsExactly("attempt2-log-1", "attempt2-log-2", "attempt2-log-3",
                            "attempt2-log-4", "attempt2-log-5", "attempt2-log-6");
        }
    }

    @Test
    void tailsLiveLogsOverRealLokiWebSocketAndPollingFallbackThroughTerminalCompletion() throws Exception {
        verifyLiveTailEndToEnd(true, "ws-live");
        verifyLiveTailEndToEnd(false, "polling-live");
    }

    private void verifyLiveTailEndToEnd(boolean websocketEnabled, String tag) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        LokiLogStoreConfig lokiConfig = LokiLogStoreConfig.builder()
                .endpoint(lokiEndpoint)
                .serviceLabel("ateng-job-it")
                .defaultWorkerGroup("tail-" + tag)
                .websocketTailEnabled(websocketEnabled)
                .tailPollInterval(Duration.ofMillis(100))
                .terminalDrainDelay(Duration.ofMillis(250))
                .build();

        CountDownLatch phase1Written = new CountDownLatch(1);
        CountDownLatch proceedPhase2 = new CountDownLatch(1);
        SimpleJobHandler streamingHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "loki-live-tail-" + tag;
            }

            @Override
            public JobResult execute(JobContext ctx) {
                for (int i = 1; i <= 5; i++) {
                    ctx.logInfo(tag + "-p1-" + i);
                }
                phase1Written.countDown();
                try {
                    if (!proceedPhase2.await(10, TimeUnit.SECONDS)) {
                        return JobResult.failed("TIMEOUT", "wait phase2 timeout");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return JobResult.failed("INTERRUPTED", "interrupted");
                }
                for (int i = 1; i <= 5; i++) {
                    ctx.logInfo(tag + "-p2-" + i);
                }
                return JobResult.ok("tail-done-" + tag);
            }
        };

        try (LokiJobLogStore lokiLogStore = new LokiJobLogStore(
                lokiConfig, LokiExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("loki-it-tail-" + tag)
                             .workerGroup("tail-" + tag)
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logFlushInterval(Duration.ofMillis(40))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, lokiLogStore, jsonCodec))
                     .logStore(lokiLogStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(streamingHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate("loki-live-tail-" + tag, null));
            assertThat(phase1Written.await(10, TimeUnit.SECONDS)).isTrue();

            CopyOnWriteArrayList<ExecutionLogEntry> streamed = new CopyOnWriteArrayList<>();
            CountDownLatch phase1Observed = new CountDownLatch(1);
            AtomicInteger completeCount = new AtomicInteger(0);
            CountDownLatch completed = new CountDownLatch(1);
            AtomicReference<Throwable> tailError = new AtomicReference<>();

            try (AutoCloseable handle = engine.client().tailLogs(execId, 1, 0L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> entries) {
                    streamed.addAll(entries);
                    if (streamed.stream().anyMatch(e -> (tag + "-p1-5").equals(e.message()))) {
                        phase1Observed.countDown();
                    }
                }

                @Override
                public void onComplete() {
                    completeCount.incrementAndGet();
                    completed.countDown();
                }

                @Override
                public void onError(Throwable error) {
                    tailError.compareAndSet(null, error);
                }
            })) {
                assertThat(phase1Observed.await(10, TimeUnit.SECONDS))
                        .as("阶段 1 日志应实时到达 [" + tag + "]")
                        .isTrue();

                // 放行阶段 2 日志并结束任务，验证运行中增量推送 + 终态排空 onComplete() 唯一回调
                proceedPhase2.countDown();
                assertThat(awaitTerminal(engine, execId, Duration.ofSeconds(10)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(completed.await(10, TimeUnit.SECONDS))
                        .as("终态排空后必须回调 onComplete [" + tag + "]")
                        .isTrue();
            }

            assertThat(tailError.get()).isNull();
            assertThat(completeCount.get()).isEqualTo(1);
            assertThat(lokiLogStore.activeTailCount()).isZero();
            if (websocketEnabled) {
                assertThat(lokiLogStore.websocketFallbackCount())
                        .as("真实 Loki 3.7 容器支持 /loki/api/v1/tail WebSocket，不应触发降级")
                        .isZero();
            }

            assertThat(streamed).extracting(ExecutionLogEntry::message).containsExactly(
                    tag + "-p1-1", tag + "-p1-2", tag + "-p1-3", tag + "-p1-4", tag + "-p1-5",
                    tag + "-p2-1", tag + "-p2-2", tag + "-p2-3", tag + "-p2-4", tag + "-p2-5");
            assertThat(streamed).extracting(ExecutionLogEntry::seq)
                    .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        }
    }

    @Test
    void springBootAutoConfigurationWiresLokiJobLogStoreAgainstRealLoki() {
        SimpleJobHandler springHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "loki-spring-e2e-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ctx.logInfo("spring-loki-hello");
                ctx.logWarn("spring-loki-world");
                return JobResult.ok("spring-ok");
            }
        };

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobLokiLogAutoConfiguration.class,
                        AtengJobAutoConfiguration.class))
                .withBean(DataSource.class, this::createMigratedH2)
                .withBean(SimpleJobHandler.class, () -> springHandler)
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.worker-group=spring-loki",
                        "ateng.job.worker.poll-min-backoff=30ms",
                        "ateng.job.worker.poll-max-backoff=80ms",
                        "ateng.job.log.loki.enabled=true",
                        "ateng.job.log.loki.endpoint=" + lokiEndpoint,
                        "ateng.job.log.loki.service-label=ateng-job-it",
                        "ateng.job.log.loki.default-worker-group=spring-loki"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context.getBean(JobLogStore.class)).isInstanceOf(LokiJobLogStore.class);

                    JobEngine engine = context.getBean(JobEngine.class);
                    String execId = engine.client().enqueue(EnqueueRequest.immediate("loki-spring-e2e-job", null));
                    assertThat(awaitTerminal(engine, execId, Duration.ofSeconds(10)).status())
                            .isEqualTo(JobExecutionStatus.SUCCEEDED);

                    List<ExecutionLogEntry> logs = awaitAllLogs(
                            engine.client(), execId, 1, 2, 20, Duration.ofSeconds(10));
                    assertThat(logs).extracting(ExecutionLogEntry::message)
                            .containsExactly("spring-loki-hello", "spring-loki-world");
                });
    }

    private String fetchLokiLabelsJson() throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(lokiEndpoint + "/loki/api/v1/labels"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.body();
    }

    private List<ExecutionLogEntry> awaitAllLogs(JobClient client,
                                                 String executionId,
                                                 int attempt,
                                                 int expectedMinCount,
                                                 int pageSize,
                                                 Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        List<ExecutionLogEntry> latest = List.of();
        while (System.nanoTime() < deadline) {
            List<ExecutionLogEntry> collected = new ArrayList<>();
            long cursor = 0L;
            while (true) {
                List<ExecutionLogEntry> page = client.queryLogs(executionId, attempt, cursor, pageSize);
                if (page.isEmpty()) {
                    break;
                }
                collected.addAll(page);
                cursor = page.get(page.size() - 1).seq();
                if (page.size() < pageSize) {
                    break;
                }
            }
            latest = collected;
            if (collected.size() >= expectedMinCount) {
                return collected;
            }
            Thread.sleep(100);
        }
        return latest;
    }

    private JdbcDataSource createMigratedH2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_loki_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), Clock.systemUTC()).migrate();
        return ds;
    }

    private static JobExecution awaitTerminal(JobEngine engine, String executionId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = engine.client().findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(25);
        }
        return engine.client().findExecution(executionId).orElseThrow();
    }

    private static boolean isCurrentThreadVirtual() {
        try {
            return (boolean) Thread.class.getMethod("isVirtual").invoke(Thread.currentThread());
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }
}
