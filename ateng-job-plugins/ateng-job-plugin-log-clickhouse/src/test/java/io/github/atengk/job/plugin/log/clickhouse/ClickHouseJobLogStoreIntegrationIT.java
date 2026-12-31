package io.github.atengk.job.plugin.log.clickhouse;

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
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.plugin.log.clickhouse.spring.AtengJobClickHouseLogAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝三（ClickHouse 纯 JDK 零 SDK 列存日志存储与全文检索）·
 * Testcontainers 真实 ClickHouse 容器端到端集成测试（由 {@code -Ptestcontainers} 触发）。
 *
 * <p>拉起带鉴权的真实 ClickHouse 容器，端到端验收：</p>
 * <ol>
 *   <li>自动幂等建 {@code MergeTree} 表（校验 {@code system.tables} 分区键、排序键与表级 {@code TTL}）、
 *       {@code X-ClickHouse-User}/{@code X-ClickHouse-Key} 认证、高吞吐 GZIP {@code JSONEachRow} 批刷、
 *       零关系库热表双写与按 {@code (attempt, seq)} 跨页回放；</li>
 *   <li>Basic Auth 鉴权与业务重试跨 {@code attempt=1}/{@code attempt=2} 日志严格隔离；</li>
 *   <li>原生参数化短轮询 {@code tail()} 实时追踪两阶段日志并经终态排空回调唯一一次 {@code onComplete()}；</li>
 *   <li>跨 {@code JobExecution} 全文关键词（含恶意 SQL 注入字符、反斜杠路径与通配符）、租户、定义键、
 *       工作组数据域白名单、级别与时间窗检索及跨页精确计数；</li>
 *   <li>Spring Boot 自动装配无缝接管默认 {@code JobLogStore} 并暴露 {@code SearchableJobLogStore}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
class ClickHouseJobLogStoreIntegrationIT {

    private static final Logger log = LoggerFactory.getLogger(ClickHouseJobLogStoreIntegrationIT.class);

    private static final String DEFAULT_CLICKHOUSE_IMAGE = "clickhouse/clickhouse-server:26.8.77.10";
    private static final String IT_USER = "ateng_ch_it";
    private static final String IT_PASSWORD = "ateng_ch_it_password";

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void verifiesFullLifecycleAgainstRealClickHouseContainer() throws Exception {
        String image = System.getProperty("ateng.job.it.clickhouse.image", DEFAULT_CLICKHOUSE_IMAGE);
        try (GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(image))
                .withExposedPorts(8123)
                .withEnv("CLICKHOUSE_USER", IT_USER)
                .withEnv("CLICKHOUSE_PASSWORD", IT_PASSWORD)
                .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
                .waitingFor(Wait.forHttp("/ping")
                        .forPort(8123)
                        .forStatusCode(200)
                        .forResponsePredicate(body -> body != null && body.trim().startsWith("Ok"))
                        .withStartupTimeout(Duration.ofSeconds(120)))) {
            container.start();
            String endpoint = "http://" + container.getHost() + ":" + container.getMappedPort(8123);
            String version = executeRawQuery(endpoint, "SELECT version()");
            log.info("真实 ClickHouse 容器就绪 [endpoint={}, version={}]", endpoint, version.trim());
            assertThat(version).isNotBlank();

            String suffix = UUID.randomUUID().toString().substring(0, 6);
            String mainTable = "ateng_job_it_main_" + suffix;
            String searchTable = "ateng_job_it_search_" + suffix;
            String springTable = "ateng_job_it_spring_" + suffix;

            verifyAutoDdlBatchWriteNoJdbcDualWriteAndPagination(endpoint, mainTable);
            verifyBasicAuthAndRetryAttemptIsolation(endpoint, mainTable);
            verifyLiveTailTerminalDrain(endpoint, mainTable);
            verifyCrossExecutionFullTextSearchAndSqlInjectionSafety(endpoint, searchTable);
            verifySpringBootAutoConfigurationEndToEnd(endpoint, springTable);
        }
    }

    private void verifyAutoDdlBatchWriteNoJdbcDualWriteAndPagination(String endpoint, String tableName) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        ClickHouseLogStoreConfig chConfig = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .clickHouseKeyAuth(IT_USER, IT_PASSWORD)
                .database("default")
                .table(tableName)
                .autoCreateTable(true)
                .ttlDays(30)
                .tenantPartitionBuckets(16)
                .gzipEnabled(true)
                .bulkBatchSize(80)
                .bulkFlushInterval(Duration.ofMillis(50))
                .maxQueryBatchSize(75)
                .defaultWorkerGroup("orders")
                .build();

        int totalLines = 350;
        SimpleJobHandler batchHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "ch-batch-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                for (int i = 1; i <= totalLines; i++) {
                    if (i % 50 == 0) {
                        ctx.logWarn("ch-batch-warn-" + i);
                    } else {
                        ctx.logInfo("ch-batch-info-" + i);
                    }
                }
                return JobResult.ok("logged-" + totalLines);
            }
        };

        try (ClickHouseJobLogStore chLogStore = new ClickHouseJobLogStore(
                chConfig, ClickHouseExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("ch-batch-node")
                             .workerGroup("orders")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logBatchSize(70)
                             .logFlushInterval(Duration.ofMillis(40))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, chLogStore, jsonCodec))
                     .logStore(chLogStore)
                     .eventSink(chLogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(batchHandler)
                     .build()) {

            // 1. 验证启动期无需写入即已自动异步幂等建好 MergeTree 表，再手工调用亦保持严格幂等
            awaitTableExists(endpoint, tableName, Duration.ofSeconds(10));
            assertThat(chLogStore.ensureTableInitialized()).isTrue();

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate("ch-batch-job", null));
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(20));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(chLogStore.flush(Duration.ofSeconds(20)))
                    .as("ClickHouse 批刷应在 20s 内排空，当前统计: %s", chLogStore.stats())
                    .isTrue();

            // 1. 严格零 JDBC 热表双写
            assertThat(countJdbcLogRows(ds)).isZero();

            // 2. 校验 system.tables 中真实的 MergeTree 引擎、排序键、分区键与表级 TTL
            String tableMeta = executeRawQuery(endpoint,
                    "SELECT engine, sorting_key, partition_key, create_table_query "
                            + "FROM system.tables WHERE database = 'default' AND name = '" + tableName + "' FORMAT JSONEachRow");
            assertThat(tableMeta)
                    .contains("\"engine\":\"MergeTree\"")
                    .contains("tenant_id, execution_id, attempt, seq")
                    .contains("toYYYYMM(logged_time)")
                    .contains("cityHash64(tenant_id)")
                    .contains("TTL logged_time + toIntervalDay(30)");

            // 3. 跨页（pageSize=90, maxQueryBatchSize=75）按 (attempt, seq) 精准回放全部 350 行
            List<ExecutionLogEntry> all = awaitAllLogs(engine.client(), execId, 1, totalLines, 90, Duration.ofSeconds(15));
            assertThat(all).hasSize(totalLines);
            for (int i = 0; i < totalLines; i++) {
                ExecutionLogEntry entry = all.get(i);
                assertThat(entry.executionId()).isEqualTo(execId);
                assertThat(entry.attempt()).isEqualTo(1);
                assertThat(entry.seq()).isEqualTo(i + 1L);
                assertThat(entry.level()).isEqualTo(((i + 1) % 50 == 0) ? LogLevel.WARN : LogLevel.INFO);
            }
        }
    }

    private void verifyBasicAuthAndRetryAttemptIsolation(String endpoint, String tableName) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        ClickHouseLogStoreConfig chConfig = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .basicAuth(IT_USER, IT_PASSWORD)
                .database("default")
                .table(tableName)
                .bulkFlushInterval(Duration.ofMillis(40))
                .defaultWorkerGroup("retry-group")
                .build();

        SimpleJobHandler retryHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "ch-retry-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                if (ctx.attempt() == 1) {
                    for (int i = 1; i <= 4; i++) {
                        ctx.logWarn("ch-a1-" + i);
                    }
                    throw new IllegalStateException("attempt-1 fail");
                }
                for (int i = 1; i <= 5; i++) {
                    ctx.logInfo("ch-a2-" + i);
                }
                return JobResult.ok("attempt-2 ok");
            }
        };

        try (ClickHouseJobLogStore chLogStore = new ClickHouseJobLogStore(
                chConfig, ClickHouseExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("ch-retry-node")
                             .workerGroup("retry-group")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logFlushInterval(Duration.ofMillis(30))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, chLogStore, jsonCodec))
                     .logStore(chLogStore)
                     .eventSink(chLogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(retryHandler)
                     .build()) {

            engine.start();
            engine.client().createDefinition(CreateJobDefinitionRequest.builder("ch-retry-def", "ch-retry-job")
                    .workerGroup("retry-group")
                    .maxRetries(1)
                    .retryBackoffMs(50L)
                    .build());

            String execId = engine.client().triggerDefinition("ch-retry-def").id();
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(20));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.attempt()).isEqualTo(2);
            assertThat(chLogStore.flush(Duration.ofSeconds(20))).isTrue();

            List<ExecutionLogEntry> a1 = awaitAllLogs(engine.client(), execId, 1, 4, 20, Duration.ofSeconds(10));
            List<ExecutionLogEntry> a2 = awaitAllLogs(engine.client(), execId, 2, 5, 20, Duration.ofSeconds(10));
            assertThat(a1.subList(0, 4)).extracting(ExecutionLogEntry::message)
                    .containsExactly("ch-a1-1", "ch-a1-2", "ch-a1-3", "ch-a1-4");
            assertThat(a2).extracting(ExecutionLogEntry::message)
                    .containsExactly("ch-a2-1", "ch-a2-2", "ch-a2-3", "ch-a2-4", "ch-a2-5");
        }
    }

    private void verifyLiveTailTerminalDrain(String endpoint, String tableName) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        ClickHouseLogStoreConfig chConfig = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .clickHouseKeyAuth(IT_USER, IT_PASSWORD)
                .database("default")
                .table(tableName)
                .bulkBatchSize(5)
                .bulkFlushInterval(Duration.ofMillis(40))
                .tailPollInterval(Duration.ofMillis(80))
                .terminalDrainDelay(Duration.ofMillis(150))
                .defaultWorkerGroup("tail-group")
                .build();

        CountDownLatch phase1Done = new CountDownLatch(1);
        CountDownLatch proceedPhase2 = new CountDownLatch(1);
        SimpleJobHandler streamingHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "ch-tail-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                for (int i = 1; i <= 4; i++) {
                    ctx.logInfo("ch-p1-" + i);
                }
                phase1Done.countDown();
                try {
                    if (!proceedPhase2.await(15, TimeUnit.SECONDS)) {
                        return JobResult.failed("TIMEOUT", "wait phase2 timeout");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return JobResult.failed("INTERRUPTED", "interrupted");
                }
                for (int i = 1; i <= 4; i++) {
                    ctx.logInfo("ch-p2-" + i);
                }
                return JobResult.ok("tail-ok");
            }
        };

        try (ClickHouseJobLogStore chLogStore = new ClickHouseJobLogStore(
                chConfig, ClickHouseExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("ch-tail-node")
                             .workerGroup("tail-group")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             .pollMinBackoff(Duration.ofMillis(30))
                             .pollMaxBackoff(Duration.ofMillis(80))
                             .logFlushInterval(Duration.ofMillis(30))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(new DirectJdbcTransport(provider, dialect, chLogStore, jsonCodec))
                     .logStore(chLogStore)
                     .eventSink(chLogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(streamingHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate("ch-tail-job", null));
            assertThat(phase1Done.await(15, TimeUnit.SECONDS)).isTrue();

            CopyOnWriteArrayList<ExecutionLogEntry> streamed = new CopyOnWriteArrayList<>();
            CountDownLatch observedP1 = new CountDownLatch(1);
            AtomicInteger completeCount = new AtomicInteger(0);
            CountDownLatch completed = new CountDownLatch(1);
            AtomicReference<Throwable> errRef = new AtomicReference<>();

            try (AutoCloseable handle = engine.client().tailLogs(execId, 1, 0L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> entries) {
                    streamed.addAll(entries);
                    if (streamed.stream().anyMatch(e -> "ch-p1-4".equals(e.message()))) {
                        observedP1.countDown();
                    }
                }

                @Override
                public void onComplete() {
                    completeCount.incrementAndGet();
                    completed.countDown();
                }

                @Override
                public void onError(Throwable error) {
                    errRef.compareAndSet(null, error);
                }
            })) {
                assertThat(observedP1.await(15, TimeUnit.SECONDS)).isTrue();
                proceedPhase2.countDown();
                assertThat(awaitTerminal(engine, execId, Duration.ofSeconds(15)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(completed.await(15, TimeUnit.SECONDS)).isTrue();
            }

            assertThat(errRef.get()).isNull();
            assertThat(completeCount.get()).isEqualTo(1);
            assertThat(chLogStore.activeTailCount()).isZero();
            assertThat(streamed).extracting(ExecutionLogEntry::message).containsExactly(
                    "ch-p1-1", "ch-p1-2", "ch-p1-3", "ch-p1-4",
                    "ch-p2-1", "ch-p2-2", "ch-p2-3", "ch-p2-4");
        }
    }

    private void verifyCrossExecutionFullTextSearchAndSqlInjectionSafety(String endpoint, String tableName) throws Exception {
        ClickHouseLogStoreConfig chConfig = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .clickHouseKeyAuth(IT_USER, IT_PASSWORD)
                .database("default")
                .table(tableName)
                .bulkBatchSize(20)
                .bulkFlushInterval(Duration.ofMillis(30))
                .build();

        ClickHouseExecutionMetadataProvider metaProvider = execId -> switch (execId) {
            case "s-exec-1" -> java.util.Optional.of(new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "order-sync", "orders", 1_700_000_000_000L, null, true));
            case "s-exec-2" -> java.util.Optional.of(new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "billing-settle", "billing", 1_700_000_000_000L, null, true));
            case "s-exec-3" -> java.util.Optional.of(new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-b", "order-sync", "orders", 1_700_000_000_000L, null, true));
            default -> java.util.Optional.empty();
        };

        long baseTs = Clock.systemUTC().millis() - 10_000L;
        try (ClickHouseJobLogStore store = new ClickHouseJobLogStore(chConfig, metaProvider)) {
            store.appendBatch(List.of(
                    new ExecutionLogEntry("s-exec-1", 1, 1L, "tenant-a", LogLevel.ERROR, baseTs + 100L,
                            "gateway payment timeout '; DROP TABLE " + tableName + "; -- path=C:\\logs\\err 100%_ok"),
                    new ExecutionLogEntry("s-exec-1", 1, 2L, "tenant-a", LogLevel.INFO, baseTs + 200L,
                            "retry succeeded orderId=9001"),
                    new ExecutionLogEntry("s-exec-2", 1, 1L, "tenant-a", LogLevel.ERROR, baseTs + 300L,
                            "billing payment timeout invoiceId=8002"),
                    new ExecutionLogEntry("s-exec-3", 1, 1L, "tenant-b", LogLevel.ERROR, baseTs + 400L,
                            "tenant-b payment timeout orderId=7003")
            ));
            assertThat(store.flush(Duration.ofSeconds(10))).isTrue();

            // 1. 租户隔离 + 全文多词匹配（大小写不敏感，按 logged_at 倒序，绝不泄露 tenant-b）
            PageResult<LogSearchHit> tenantAHits = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("PAYMENT timeout")
                    .level(LogLevel.ERROR)
                    .fromMs(baseTs)
                    .toMs(baseTs + 1_000L)
                    .page(1)
                    .size(10)
                    .build());
            assertThat(tenantAHits.total()).isEqualTo(2L);
            assertThat(tenantAHits.items()).extracting(LogSearchHit::executionId)
                    .containsExactly("s-exec-2", "s-exec-1");

            // 2. 跨页分页与精确 total
            PageResult<LogSearchHit> page1 = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .level(LogLevel.ERROR)
                    .page(1)
                    .size(1)
                    .build());
            PageResult<LogSearchHit> page2 = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .level(LogLevel.ERROR)
                    .page(2)
                    .size(1)
                    .build());
            assertThat(page1.total()).isEqualTo(2L);
            assertThat(page2.total()).isEqualTo(2L);
            assertThat(page1.items()).extracting(LogSearchHit::executionId).containsExactly("s-exec-2");
            assertThat(page2.items()).extracting(LogSearchHit::executionId).containsExactly("s-exec-1");

            // 3. 真实 ClickHouse 参数化防 SQL 注入实测：含单引号、分号、DROP TABLE、反斜杠与 %_ 字面量安全命中
            PageResult<LogSearchHit> injectionHits = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("'; DROP TABLE C:\\logs\\err 100%_ok")
                    .definitionKey("order-sync")
                    .allowedWorkerGroups(Set.of("orders"))
                    .build());
            assertThat(injectionHits.total()).isEqualTo(1L);
            assertThat(injectionHits.items()).hasSize(1);
            LogSearchHit hit = injectionHits.items().get(0);
            assertThat(hit.executionId()).isEqualTo("s-exec-1");
            assertThat(hit.definitionKey()).isEqualTo("order-sync");
            assertThat(hit.workerGroup()).isEqualTo("orders");
            assertThat(hit.attempt()).isEqualTo(1);
            assertThat(hit.seq()).isEqualTo(1L);

            // 3.1 向真实 ClickHouse 故意再写入一条重复主键行（模拟批刷超时重试导致的 MergeTree 重复），
            //     实证 LIMIT 1 BY + uniqExact 对 search() 列表与 total 均严格去重
            insertRawDuplicateRow(endpoint, tableName,
                    "{\"tenant_id\":\"tenant-a\",\"execution_id\":\"s-exec-1\",\"definition_key\":\"order-sync\","
                            + "\"worker_group\":\"orders\",\"attempt\":1,\"seq\":1,\"level\":\"ERROR\","
                            + "\"logged_at\":" + (baseTs + 100L) + ","
                            + "\"message\":\"gateway payment timeout '; DROP TABLE " + tableName
                            + "; -- path=C:\\\\logs\\\\err 100%_ok\"}\n");
            PageResult<LogSearchHit> dedupedPage = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .level(LogLevel.ERROR)
                    .page(1)
                    .size(1)
                    .build());
            assertThat(dedupedPage.total()).isEqualTo(2L);
            PageResult<LogSearchHit> dedupedAll = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .level(LogLevel.ERROR)
                    .page(1)
                    .size(10)
                    .build());
            assertThat(dedupedAll.total()).isEqualTo(2L);
            assertThat(dedupedAll.items()).extracting(LogSearchHit::executionId)
                    .containsExactly("s-exec-2", "s-exec-1");

            // 4. 越权访问未授权工作组返回空页
            PageResult<LogSearchHit> crossGroupBlocked = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .workerGroup("billing")
                    .allowedWorkerGroups(Set.of("orders"))
                    .build());
            assertThat(crossGroupBlocked.total()).isZero();
            assertThat(crossGroupBlocked.items()).isEmpty();
        }
    }

    private void verifySpringBootAutoConfigurationEndToEnd(String endpoint, String tableName) {
        SimpleJobHandler springHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "ch-spring-e2e-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ctx.logInfo("spring-ch-unique-token-alpha");
                ctx.logError("spring-ch-unique-token-beta");
                return JobResult.ok("spring-ok");
            }
        };

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobClickHouseLogAutoConfiguration.class,
                        AtengJobAutoConfiguration.class))
                .withBean(DataSource.class, this::createMigratedH2)
                .withBean(SimpleJobHandler.class, () -> springHandler)
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.worker-group=spring-ch",
                        "ateng.job.worker.poll-min-backoff=30ms",
                        "ateng.job.worker.poll-max-backoff=80ms",
                        "ateng.job.log.clickhouse.enabled=true",
                        "ateng.job.log.clickhouse.endpoint=" + endpoint,
                        "ateng.job.log.clickhouse.auth-mode=CLICKHOUSE_KEY",
                        "ateng.job.log.clickhouse.username=" + IT_USER,
                        "ateng.job.log.clickhouse.clickhouse-key=" + IT_PASSWORD,
                        "ateng.job.log.clickhouse.table=" + tableName,
                        "ateng.job.log.clickhouse.bulk-flush-interval=40ms",
                        "ateng.job.log.clickhouse.default-worker-group=spring-ch"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context).hasSingleBean(SearchableJobLogStore.class);
                    ClickHouseJobLogStore chStore = context.getBean(ClickHouseJobLogStore.class);

                    JobEngine engine = context.getBean(JobEngine.class);
                    String execId = engine.client().enqueue(EnqueueRequest.immediate("ch-spring-e2e-job", null));
                    assertThat(awaitTerminal(engine, execId, Duration.ofSeconds(15)).status())
                            .isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(chStore.flush(Duration.ofSeconds(10))).isTrue();

                    List<ExecutionLogEntry> logs = awaitAllLogs(
                            engine.client(), execId, 1, 2, 20, Duration.ofSeconds(10));
                    assertThat(logs).extracting(ExecutionLogEntry::message)
                            .containsExactly("spring-ch-unique-token-alpha", "spring-ch-unique-token-beta");

                    PageResult<LogSearchHit> searched = chStore.search(LogSearchQuery.builder()
                            .tenantId("default")
                            .keyword("unique-token-beta")
                            .level(LogLevel.ERROR)
                            .allowedWorkerGroups(Set.of("spring-ch"))
                            .build());
                    assertThat(searched.total()).isEqualTo(1L);
                    assertThat(searched.items().get(0).executionId()).isEqualTo(execId);
                });
    }

    private static void awaitTableExists(String endpoint, String tableName, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            String res = executeRawQuery(endpoint,
                    "SELECT count() FROM system.tables WHERE database = 'default' AND name = '" + tableName + "'");
            if ("1".equals(res.trim())) {
                return;
            }
            Thread.sleep(50L);
        }
        String finalRes = executeRawQuery(endpoint,
                "SELECT count() FROM system.tables WHERE database = 'default' AND name = '" + tableName + "'");
        assertThat(finalRes.trim()).isEqualTo("1");
    }

    private static void insertRawDuplicateRow(String endpoint, String tableName, String jsonRow) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String insertSql = "INSERT INTO `default`.`" + tableName + "` "
                + "(`tenant_id`, `execution_id`, `definition_key`, `worker_group`, "
                + "`attempt`, `seq`, `level`, `logged_at`, `message`) FORMAT JSONEachRow";
        String url = endpoint + "/?database=default&query="
                + URLEncoder.encode(insertSql, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("X-ClickHouse-User", IT_USER)
                .header("X-ClickHouse-Key", IT_PASSWORD)
                .header("Content-Type", "application/x-ndjson; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(jsonRow, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).as("插入重复测试行响应: %s", resp.body()).isEqualTo(200);
    }

    private static String executeRawQuery(String endpoint, String sql) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String url = endpoint + "/?query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("X-ClickHouse-User", IT_USER)
                .header("X-ClickHouse-Key", IT_PASSWORD)
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).as("ClickHouse 查询响应: %s", resp.body()).isEqualTo(200);
        return resp.body();
    }

    private static long countJdbcLogRows(DataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM ateng_job_execution_log");
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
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
        ds.setURL("jdbc:h2:mem:ateng_job_ch_it_" + UUID.randomUUID().toString().replace("-", "")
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
}
