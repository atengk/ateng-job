package io.github.atengk.job.plugin.log.s3;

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
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.plugin.log.s3.spring.AtengJobS3LogAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
 * 接缝三（S3 / MinIO 纯 JDK SigV4 热缓冷归与兜底补归）· 测试接缝 5（Testcontainers）真实 MinIO 容器集成测试
 * （由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整覆盖真实 MinIO 对象存储容器端到端验收标准：
 * <ol>
 *   <li>运行期通过 JDBC 热表正常 SSE 实时尾看 → 任务进入终态后自动压缩 {@code .jsonl.gz} 归档至
 *       {@code tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.jsonl.gz} 并清空对应 JDBC 热行 →
 *       历史查询透明从 MinIO 流式解压返回一致日志与游标分页；</li>
 *   <li>宕机补归混沌验证：关闭即时异步归档模拟节点崩溃残留多 {@code attempt} 热表日志，
 *       经由 {@link JobEngine#runRetentionCleanupOnce()} 周期扫表兜底后成功幂等上传至 MinIO 并清理残余热行，
 *       重复扫表保持幂等无报错；</li>
 *   <li>运行期超阈值分段归档、冷热透明合并查询与终态单文件合并清理；</li>
 *   <li>Spring Boot 自动装配端到端接管 {@code JobLogStore} 与 {@code RetentionStore} 并与真实 MinIO 互通。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class S3JobLogStoreIntegrationIT {

    private static final Logger log = LoggerFactory.getLogger(S3JobLogStoreIntegrationIT.class);
    private static final DockerImageName MINIO_IMAGE = DockerImageName.parse("cgr.dev/chainguard/minio:latest");
    private static final String MINIO_ACCESS_KEY = "atengminio";
    private static final String MINIO_SECRET_KEY = "atengminiopass";
    private static final String TEST_BUCKET = "ateng-job-it-logs";

    private static GenericContainer<?> minioContainer;
    private static String minioEndpoint;

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @BeforeAll
    static void startMinioContainer() {
        minioContainer = new GenericContainer<>(MINIO_IMAGE)
                .withExposedPorts(9000)
                .withEnv("MINIO_ROOT_USER", MINIO_ACCESS_KEY)
                .withEnv("MINIO_ROOT_PASSWORD", MINIO_SECRET_KEY)
                .withCommand("server", "/data")
                .waitingFor(Wait.forHttp("/minio/health/live")
                        .forPort(9000)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(60)));
        minioContainer.start();
        minioEndpoint = "http://" + minioContainer.getHost() + ":" + minioContainer.getMappedPort(9000);
        log.info("真实 MinIO 容器已就绪: {}", minioEndpoint);

        // 预建测试桶
        S3LogStoreConfig initCfg = baseConfigBuilder().autoCreateBucket(true).build();
        try (S3HttpClient initClient = new S3HttpClient(initCfg, Clock.systemUTC())) {
            initClient.ensureBucketExists();
        }
    }

    @AfterAll
    static void stopMinioContainer() {
        if (minioContainer != null) {
            minioContainer.stop();
        }
    }

    @Test
    void endToEndHotSseTailThenTerminalGzipArchiveToMinioAndColdPagination() throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        S3LogStoreConfig s3Config = baseConfigBuilder()
                .asyncArchiveEnabled(true)
                .segmentArchiveThreshold(0)
                .archiveGracePeriod(Duration.ofMillis(250))
                .tailPollInterval(Duration.ofMillis(50))
                .build();

        CountDownLatch phase1Flushed = new CountDownLatch(1);
        CountDownLatch releasePhase2 = new CountDownLatch(1);
        AtomicReference<Boolean> ranOnVirtualThread = new AtomicReference<>(Boolean.FALSE);
        int phase1Lines = 200;
        int phase2Lines = 250;
        int totalLines = phase1Lines + phase2Lines;

        SimpleJobHandler streamingHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "s3-hot-tail-cold-archive-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ranOnVirtualThread.set(isCurrentThreadVirtual());
                for (int i = 1; i <= phase1Lines; i++) {
                    ctx.logInfo("s3-line-" + i);
                }
                phase1Flushed.countDown();
                try {
                    if (!releasePhase2.await(15, TimeUnit.SECONDS)) {
                        return JobResult.failed("TIMEOUT", "phase2 wait timeout");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return JobResult.failed("INTERRUPTED", "interrupted");
                }
                for (int i = phase1Lines + 1; i <= totalLines; i++) {
                    if (i % 50 == 0) {
                        ctx.logWarn("s3-line-" + i);
                    } else {
                        ctx.logInfo("s3-line-" + i);
                    }
                }
                return JobResult.ok("archived-" + totalLines);
            }
        };

        boolean expectVirtualThreads = Boolean.getBoolean("ateng.job.virtual-threads")
                && Runtime.version().feature() >= 21;

        try (S3JobLogStore s3LogStore = new S3JobLogStore(s3Config, provider, dialect, Clock.systemUTC());
             S3HttpClient verifyClient = new S3HttpClient(s3Config, Clock.systemUTC());
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("s3-it-e2e-node")
                             .workerGroup("orders")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logBatchSize(50)
                             .logFlushInterval(Duration.ofMillis(40))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .retentionStore(s3LogStore.wrapRetentionStore(new JdbcRetentionStore(provider, dialect)))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, s3LogStore, jsonCodec))
                     .logStore(s3LogStore)
                     .eventSink(s3LogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(streamingHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate("s3-hot-tail-cold-archive-job", null));
            assertThat(phase1Flushed.await(10, TimeUnit.SECONDS)).isTrue();

            // 1. 运行期通过 JDBC 热表正常 SSE 实时尾看
            CopyOnWriteArrayList<ExecutionLogEntry> tailed = new CopyOnWriteArrayList<>();
            CountDownLatch phase1Observed = new CountDownLatch(1);
            AtomicInteger completeCount = new AtomicInteger(0);
            CountDownLatch completed = new CountDownLatch(1);

            try (AutoCloseable handle = engine.client().tailLogs(execId, 1, 0L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> entries) {
                    tailed.addAll(entries);
                    if (tailed.size() >= phase1Lines) {
                        phase1Observed.countDown();
                    }
                }

                @Override
                public void onComplete() {
                    completeCount.incrementAndGet();
                    completed.countDown();
                }
            })) {
                assertThat(phase1Observed.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(countHotRows(ds, execId)).isGreaterThanOrEqualTo(phase1Lines);

                // 2. 放行阶段 2 并等待终态 + 实时尾看收口
                releasePhase2.countDown();
                JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(15));
                assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(completed.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(completeCount.get()).isEqualTo(1);
                assertThat(tailed).hasSize(totalLines);

                // 3. 等待终态异步归档完成：JDBC 热表对应行彻底清空 + MinIO 预期对象键真实落盘
                awaitCondition(() -> countHotRowsQuietly(ds, execId) == 0, Duration.ofSeconds(15));
                String expectedKey = s3Config.buildArchiveObjectKey(
                        terminal.tenantId(), terminal.createdAt(), execId, 1);
                assertThat(verifyClient.headObject(expectedKey))
                        .as("期望在真实 MinIO 找到规范路径冷归档对象: " + expectedKey)
                        .isTrue();

                // 4. 历史查询透明从 MinIO 流式解压分页读回全部 450 行并逐行核对一致
                List<ExecutionLogEntry> coldAll = fetchAllPages(engine.client(), execId, 1, 120);
                assertThat(coldAll).hasSize(totalLines);
                for (int i = 0; i < totalLines; i++) {
                    ExecutionLogEntry e = coldAll.get(i);
                    assertThat(e.seq()).isEqualTo(i + 1L);
                    assertThat(e.message()).isEqualTo("s3-line-" + (i + 1));
                    LogLevel expectedLevel = (i + 1 > phase1Lines && (i + 1) % 50 == 0)
                            ? LogLevel.WARN : LogLevel.INFO;
                    assertThat(e.level()).isEqualTo(expectedLevel);
                }
            }

            assertThat(s3LogStore.activeTailCount()).isZero();
            if (expectVirtualThreads) {
                assertThat(ranOnVirtualThread.get())
                        .as("JDK 21+ 开启 -Dateng.job.virtual-threads=true 时任务须运行于虚拟线程")
                        .isTrue();
            }
        }
    }

    @Test
    void chaosCrashRecoverySweepsResidualHotLogsIdempotentlyViaRetentionToMinio() throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        // 模拟节点在终态后崩溃：关闭即时异步归档，仅依赖调度器周期 Retention 扫表兜底补归
        S3LogStoreConfig s3Config = baseConfigBuilder()
                .asyncArchiveEnabled(false)
                .segmentArchiveThreshold(0)
                .archiveGracePeriod(Duration.ZERO)
                .build();

        SimpleJobHandler retryHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "s3-chaos-retry-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                if (ctx.attempt() == 1) {
                    for (int i = 1; i <= 5; i++) {
                        ctx.logWarn("crash-a1-" + i);
                    }
                    throw new IllegalStateException("attempt 1 simulated failure");
                }
                for (int i = 1; i <= 6; i++) {
                    ctx.logInfo("crash-a2-" + i);
                }
                return JobResult.ok("recovered-ok");
            }
        };

        try (S3JobLogStore s3LogStore = new S3JobLogStore(s3Config, provider, dialect, Clock.systemUTC());
             S3HttpClient verifyClient = new S3HttpClient(s3Config, Clock.systemUTC());
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("s3-it-chaos-node")
                             .workerGroup("chaos")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logFlushInterval(Duration.ofMillis(40))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .retentionStore(s3LogStore.wrapRetentionStore(new JdbcRetentionStore(provider, dialect)))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, s3LogStore, jsonCodec))
                     .logStore(s3LogStore)
                     .eventSink(s3LogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(retryHandler)
                     .build()) {

            engine.start();
            engine.client().createDefinition(CreateJobDefinitionRequest.builder("s3-chaos-def", "s3-chaos-retry-job")
                    .workerGroup("chaos")
                    .maxRetries(1)
                    .retryBackoffMs(50L)
                    .build());

            String execId = engine.client().triggerDefinition("s3-chaos-def").id();
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(15));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.attempt()).isEqualTo(2);

            // 1. 节点崩溃模拟态：热表仍完整残留 attempt=1 与 attempt=2 全部日志，MinIO 尚未生成对象
            int residualHot = countHotRows(ds, execId);
            assertThat(residualHot).isGreaterThanOrEqualTo(11);
            String key1 = s3Config.buildArchiveObjectKey(terminal.tenantId(), terminal.createdAt(), execId, 1);
            String key2 = s3Config.buildArchiveObjectKey(terminal.tenantId(), terminal.createdAt(), execId, 2);
            assertThat(verifyClient.headObject(key1)).isFalse();
            assertThat(verifyClient.headObject(key2)).isFalse();

            // 2. 触发一轮周期 Retention 兜底补归：自动幂等上传至 MinIO 并清理残余热行
            engine.runRetentionCleanupOnce();
            assertThat(countHotRows(ds, execId)).isZero();
            assertThat(verifyClient.headObject(key1)).isTrue();
            assertThat(verifyClient.headObject(key2)).isTrue();
            assertThat(s3LogStore.archivedExecutionCount()).isEqualTo(1L);

            // 3. 重复触发多轮扫表必须完全幂等无报错
            engine.runRetentionCleanupOnce();
            S3JobLogStore.ArchiveSweepResult repeatSweep = s3LogStore.archivePendingTerminalExecutions();
            assertThat(repeatSweep.archivedExecutions()).isZero();
            assertThat(repeatSweep.failedExecutions()).isZero();

            // 4. 历史查询透明从真实 MinIO 流式解压返回两轮尝试各自完整日志
            List<ExecutionLogEntry> a1 = fetchAllPages(engine.client(), execId, 1, 50);
            List<ExecutionLogEntry> a2 = fetchAllPages(engine.client(), execId, 2, 50);
            assertThat(a1.subList(0, 5)).extracting(ExecutionLogEntry::message)
                    .containsExactly("crash-a1-1", "crash-a1-2", "crash-a1-3", "crash-a1-4", "crash-a1-5");
            assertThat(a2).extracting(ExecutionLogEntry::message)
                    .containsExactly("crash-a2-1", "crash-a2-2", "crash-a2-3", "crash-a2-4", "crash-a2-5", "crash-a2-6");
        }
    }

    @Test
    void supportsMidRunSegmentArchivingAndTerminalConsolidationInRealMinio() throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        S3LogStoreConfig s3Config = baseConfigBuilder()
                .asyncArchiveEnabled(true)
                .segmentArchiveThreshold(80)
                .archiveGracePeriod(Duration.ZERO)
                .build();

        CountDownLatch stage1Done = new CountDownLatch(1);
        CountDownLatch allowStage2 = new CountDownLatch(1);
        SimpleJobHandler longHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "s3-segment-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                for (int i = 1; i <= 150; i++) {
                    ctx.logInfo("seg-real-" + i);
                }
                stage1Done.countDown();
                try {
                    if (!allowStage2.await(15, TimeUnit.SECONDS)) {
                        return JobResult.failed("TIMEOUT", "stage2 timeout");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return JobResult.failed("INTERRUPTED", "interrupted");
                }
                for (int i = 151; i <= 200; i++) {
                    ctx.logInfo("seg-real-" + i);
                }
                return JobResult.ok("seg-done");
            }
        };

        try (S3JobLogStore s3LogStore = new S3JobLogStore(s3Config, provider, dialect, Clock.systemUTC());
             S3HttpClient verifyClient = new S3HttpClient(s3Config, Clock.systemUTC());
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("s3-it-seg-node")
                             .workerGroup("seg")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logBatchSize(50)
                             .logFlushInterval(Duration.ofMillis(40))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, s3LogStore, jsonCodec))
                     .logStore(s3LogStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(longHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate("s3-segment-job", null));
            assertThat(stage1Done.await(10, TimeUnit.SECONDS)).isTrue();

            // 1. 运行期自动异步触发分段归档，待 MinIO 出现临时分段对象并释放热表旧行
            awaitCondition(() -> s3LogStore.segmentArchiveCount() >= 1L && countHotRowsQuietly(ds, execId) < 150,
                    Duration.ofSeconds(15));

            // 运行期冷热融合查询 1..150 零漏行
            List<ExecutionLogEntry> midQuery = fetchAllPages(engine.client(), execId, 1, 60);
            assertThat(midQuery).hasSize(150);
            assertThat(midQuery.get(0).seq()).isEqualTo(1L);
            assertThat(midQuery.get(149).seq()).isEqualTo(150L);

            // 2. 放行阶段 2 并等待终态归档：合并分段 + 剩余热行为唯一权威单文件并删除临时 part 文件
            allowStage2.countDown();
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(15));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);

            s3LogStore.archiveExecutionNow(execId);
            assertThat(countHotRows(ds, execId)).isZero();

            String finalKey = s3Config.buildArchiveObjectKey(terminal.tenantId(), terminal.createdAt(), execId, 1);
            String segPrefix = s3Config.buildSegmentPrefix(terminal.tenantId(), terminal.createdAt(), execId, 1);
            assertThat(verifyClient.headObject(finalKey)).isTrue();
            assertThat(verifyClient.listObjectKeys(segPrefix)).isEmpty();

            List<ExecutionLogEntry> finalAll = fetchAllPages(engine.client(), execId, 1, 80);
            assertThat(finalAll).hasSize(200);
            assertThat(finalAll.get(0).message()).isEqualTo("seg-real-1");
            assertThat(finalAll.get(199).message()).isEqualTo("seg-real-200");
        }
    }

    @Test
    void springBootAutoConfigurationWiresS3LogStoreAndRetentionDecoratorAgainstRealMinio() {
        SimpleJobHandler springHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "s3-spring-e2e-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ctx.logInfo("spring-s3-hello");
                ctx.logWarn("spring-s3-world");
                return JobResult.ok("spring-s3-ok");
            }
        };

        JdbcDataSource ds = createMigratedH2();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobS3LogAutoConfiguration.class,
                        AtengJobAutoConfiguration.class))
                .withBean(DataSource.class, () -> ds)
                .withBean(SimpleJobHandler.class, () -> springHandler)
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.worker-group=spring-s3",
                        "ateng.job.worker.poll-min-backoff=30ms",
                        "ateng.job.worker.poll-max-backoff=80ms",
                        "ateng.job.log.s3.enabled=true",
                        "ateng.job.log.s3.endpoint=" + minioEndpoint,
                        "ateng.job.log.s3.region=us-east-1",
                        "ateng.job.log.s3.bucket=" + TEST_BUCKET,
                        "ateng.job.log.s3.key-prefix=spring-it",
                        "ateng.job.log.s3.access-key=" + MINIO_ACCESS_KEY,
                        "ateng.job.log.s3.secret-key=" + MINIO_SECRET_KEY,
                        "ateng.job.log.s3.addressing-style=PATH_STYLE",
                        "ateng.job.log.s3.archive-grace-period=100ms"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context.getBean(JobLogStore.class)).isInstanceOf(S3JobLogStore.class);
                    assertThat(context).hasSingleBean(RetentionStore.class);
                    assertThat(context.getBean(RetentionStore.class)).isInstanceOf(S3ArchivingRetentionStore.class);

                    JobEngine engine = context.getBean(JobEngine.class);
                    String execId = engine.client().enqueue(EnqueueRequest.immediate("s3-spring-e2e-job", null));
                    assertThat(awaitTerminal(engine, execId, Duration.ofSeconds(10)).status())
                            .isEqualTo(JobExecutionStatus.SUCCEEDED);

                    // 等待自动异步归档清空热表，再透明从真实 MinIO 读回
                    awaitCondition(() -> countHotRowsQuietly(ds, execId) == 0, Duration.ofSeconds(15));
                    List<ExecutionLogEntry> coldLogs = engine.client().queryLogs(execId, 1, 0L, 20);
                    assertThat(coldLogs).extracting(ExecutionLogEntry::message)
                            .containsExactly("spring-s3-hello", "spring-s3-world");
                });
    }

    private static S3LogStoreConfig.Builder baseConfigBuilder() {
        return S3LogStoreConfig.builder()
                .endpoint(minioEndpoint)
                .region("us-east-1")
                .bucket(TEST_BUCKET)
                .accessKey(MINIO_ACCESS_KEY)
                .secretKey(MINIO_SECRET_KEY)
                .addressingStyle(S3LogStoreConfig.AddressingStyle.PATH_STYLE);
    }

    private static List<ExecutionLogEntry> fetchAllPages(JobClient client, String execId, int attempt, int pageSize) {
        List<ExecutionLogEntry> all = new ArrayList<>();
        long afterSeq = 0L;
        while (true) {
            List<ExecutionLogEntry> page = client.queryLogs(execId, attempt, afterSeq, pageSize);
            if (page.isEmpty()) {
                break;
            }
            all.addAll(page);
            afterSeq = page.get(page.size() - 1).seq();
            if (page.size() < pageSize) {
                break;
            }
        }
        return all;
    }

    private static JdbcDataSource createMigratedH2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_s3_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), Clock.systemUTC()).migrate();
        return ds;
    }

    private static int countHotRows(JdbcDataSource ds, String execId) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM ateng_job_execution_log WHERE execution_id = ?")) {
            ps.setString(1, execId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static int countHotRowsQuietly(JdbcDataSource ds, String execId) {
        try {
            return countHotRows(ds, execId);
        } catch (Exception ex) {
            return -1;
        }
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

    private static void awaitCondition(java.util.function.BooleanSupplier condition, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static boolean isCurrentThreadVirtual() {
        try {
            return (boolean) Thread.class.getMethod("isVirtual").invoke(Thread.currentThread());
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }
}
