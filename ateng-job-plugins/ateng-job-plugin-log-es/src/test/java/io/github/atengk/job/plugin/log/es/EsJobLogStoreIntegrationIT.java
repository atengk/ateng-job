package io.github.atengk.job.plugin.log.es;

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
import io.github.atengk.job.plugin.log.es.spring.AtengJobEsLogAutoConfiguration;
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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * 接缝三（Elasticsearch 8/9 & OpenSearch 2/3 纯 JDK 零 SDK 日志存储与全文检索）·
 * Testcontainers 真实双引擎容器端到端集成测试（由 {@code -Ptestcontainers} 触发）。
 *
 * <p>依次拉起真实 Elasticsearch 8.17 与 OpenSearch 2.19 单节点容器，分别端到端验收：</p>
 * <ol>
 *   <li>幂等初始化 {@code _index_template}、高吞吐 GZIP {@code _bulk} 批刷、零关系库热表双写与
 *       {@code search_after} 跨页按 {@code (attempt, seq)} 精准回放；</li>
 *   <li>业务重试跨 {@code attempt=1}/{@code attempt=2} 日志严格隔离；</li>
 *   <li>原生短轮询 {@code tail()} 实时追踪两阶段日志并经终态排空回调唯一一次 {@code onComplete()}；</li>
 *   <li>跨 {@code JobExecution} 全文关键词、租户、定义键、工作组数据域白名单、级别与时间范围检索；</li>
 *   <li>Spring Boot 自动装配无缝接管默认 {@code JobLogStore} 并暴露 {@code SearchableJobLogStore}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
class EsJobLogStoreIntegrationIT {

    private static final Logger log = LoggerFactory.getLogger(EsJobLogStoreIntegrationIT.class);

    private static final String DEFAULT_ES_IMAGE = "docker.elastic.co/elasticsearch/elasticsearch:8.17.4";
    private static final String DEFAULT_OPENSEARCH_IMAGE = "opensearchproject/opensearch:2.19.1";

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void verifiesFullLifecycleAgainstRealElasticsearchContainer() throws Exception {
        String image = System.getProperty("ateng.job.it.es.image", DEFAULT_ES_IMAGE);
        try (GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(image))
                .withExposedPorts(9200)
                .withEnv("discovery.type", "single-node")
                .withEnv("xpack.security.enabled", "false")
                .withEnv("xpack.security.http.ssl.enabled", "false")
                .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                .waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow&timeout=5s")
                        .forPort(9200)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(120)))) {
            container.start();
            String endpoint = "http://" + container.getHost() + ":" + container.getMappedPort(9200);
            String rootInfo = fetchRootInfo(endpoint);
            log.info("真实 Elasticsearch 容器就绪 [endpoint={}, info={}]", endpoint, rootInfo);
            assertThat(rootInfo).doesNotContain("\"opensearch\"");

            runFullEngineSuite("es", endpoint);
        }
    }

    @Test
    void verifiesFullLifecycleAgainstRealOpenSearchContainer() throws Exception {
        String image = System.getProperty("ateng.job.it.opensearch.image", DEFAULT_OPENSEARCH_IMAGE);
        try (GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(image))
                .withExposedPorts(9200)
                .withEnv("discovery.type", "single-node")
                .withEnv("DISABLE_SECURITY_PLUGIN", "true")
                .withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true")
                .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
                .waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow&timeout=5s")
                        .forPort(9200)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(120)))) {
            container.start();
            String endpoint = "http://" + container.getHost() + ":" + container.getMappedPort(9200);
            String rootInfo = fetchRootInfo(endpoint);
            log.info("真实 OpenSearch 容器就绪 [endpoint={}, info={}]", endpoint, rootInfo);
            assertThat(rootInfo).containsIgnoringCase("opensearch");

            runFullEngineSuite("os", endpoint);
        }
    }

    private void runFullEngineSuite(String tag, String endpoint) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String mainPrefix = "ateng-job-it-" + tag + "-main-" + suffix;
        String searchPrefix = "ateng-job-it-" + tag + "-search-" + suffix;
        String springPrefix = "ateng-job-it-" + tag + "-spring-" + suffix;
        verifyBatchWriteNoJdbcDualWriteAndSearchAfterPagination(tag, endpoint, mainPrefix);
        verifyRetryAttemptIsolation(tag, endpoint, mainPrefix);
        verifyLiveTailTerminalDrain(tag, endpoint, mainPrefix);
        verifyCrossExecutionFullTextSearchAndIsolation(tag, endpoint, searchPrefix);
        verifySpringBootAutoConfigurationEndToEnd(tag, endpoint, springPrefix);
    }

    private void verifyBatchWriteNoJdbcDualWriteAndSearchAfterPagination(String tag,
                                                                         String endpoint,
                                                                         String indexPrefix) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        EsLogStoreConfig esConfig = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .indexPrefix(indexPrefix)
                .autoCreateTemplate(true)
                .gzipEnabled(true)
                .refreshOnFlush(true)
                .bulkBatchSize(80)
                .bulkFlushInterval(Duration.ofMillis(50))
                .maxQueryBatchSize(75)
                .defaultWorkerGroup("orders")
                .build();

        int totalLines = 350;
        SimpleJobHandler batchHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return tag + "-batch-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                for (int i = 1; i <= totalLines; i++) {
                    if (i % 50 == 0) {
                        ctx.logWarn(tag + "-batch-warn-" + i);
                    } else {
                        ctx.logInfo(tag + "-batch-info-" + i);
                    }
                }
                return JobResult.ok("logged-" + totalLines);
            }
        };

        try (EsJobLogStore esLogStore = new EsJobLogStore(
                esConfig, EsExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId(tag + "-batch-node")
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
                     .executionTransport(new DirectJdbcTransport(provider, dialect, esLogStore, jsonCodec))
                     .logStore(esLogStore)
                     .eventSink(esLogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(batchHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate(tag + "-batch-job", null));
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(20));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(esLogStore.flush(Duration.ofSeconds(20)))
                    .as("ES/OpenSearch 批刷应在 20s 内排空，当前统计: %s", esLogStore.stats())
                    .isTrue();

            // 1. 严格零 JDBC 热表双写校验
            assertThat(countJdbcLogRows(ds)).isZero();

            // 2. 通过较小分页触发多次 search_after 回放全部 350 行，零丢行零重复
            List<ExecutionLogEntry> all = awaitAllLogs(engine.client(), execId, 1, totalLines, 90, Duration.ofSeconds(15));
            assertThat(all).hasSize(totalLines);
            for (int i = 0; i < totalLines; i++) {
                ExecutionLogEntry entry = all.get(i);
                assertThat(entry.executionId()).isEqualTo(execId);
                assertThat(entry.attempt()).isEqualTo(1);
                assertThat(entry.seq()).isEqualTo(i + 1L);
                assertThat(entry.level()).isEqualTo(((i + 1) % 50 == 0) ? LogLevel.WARN : LogLevel.INFO);
            }

            // 3. 验证模板已在真实引擎中幂等注册
            String tplResp = fetchTemplateInfo(endpoint, esConfig.templateName());
            assertThat(tplResp).contains(indexPrefix + "-*").contains("execution_id").contains("definition_key");
        }
    }

    private void verifyRetryAttemptIsolation(String tag, String endpoint, String indexPrefix) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        EsLogStoreConfig esConfig = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .indexPrefix(indexPrefix)
                .bulkFlushInterval(Duration.ofMillis(40))
                .defaultWorkerGroup("retry-group")
                .build();

        SimpleJobHandler retryHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return tag + "-retry-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                if (ctx.attempt() == 1) {
                    for (int i = 1; i <= 4; i++) {
                        ctx.logWarn(tag + "-a1-" + i);
                    }
                    throw new IllegalStateException("attempt-1 fail");
                }
                for (int i = 1; i <= 5; i++) {
                    ctx.logInfo(tag + "-a2-" + i);
                }
                return JobResult.ok("attempt-2 ok");
            }
        };

        try (EsJobLogStore esLogStore = new EsJobLogStore(
                esConfig, EsExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId(tag + "-retry-node")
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
                     .executionTransport(new DirectJdbcTransport(provider, dialect, esLogStore, jsonCodec))
                     .logStore(esLogStore)
                     .eventSink(esLogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(retryHandler)
                     .build()) {

            engine.start();
            engine.client().createDefinition(CreateJobDefinitionRequest.builder(tag + "-retry-def", tag + "-retry-job")
                    .workerGroup("retry-group")
                    .maxRetries(1)
                    .retryBackoffMs(50L)
                    .build());

            String execId = engine.client().triggerDefinition(tag + "-retry-def").id();
            JobExecution terminal = awaitTerminal(engine, execId, Duration.ofSeconds(20));
            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.attempt()).isEqualTo(2);
            assertThat(esLogStore.flush(Duration.ofSeconds(20)))
                    .as("ES/OpenSearch 批刷应在 20s 内排空，当前统计: %s", esLogStore.stats())
                    .isTrue();

            List<ExecutionLogEntry> a1 = awaitAllLogs(engine.client(), execId, 1, 4, 20, Duration.ofSeconds(10));
            List<ExecutionLogEntry> a2 = awaitAllLogs(engine.client(), execId, 2, 5, 20, Duration.ofSeconds(10));
            assertThat(a1.subList(0, 4)).extracting(ExecutionLogEntry::message)
                    .containsExactly(tag + "-a1-1", tag + "-a1-2", tag + "-a1-3", tag + "-a1-4");
            assertThat(a2).extracting(ExecutionLogEntry::message)
                    .containsExactly(tag + "-a2-1", tag + "-a2-2", tag + "-a2-3", tag + "-a2-4", tag + "-a2-5");
        }
    }

    private void verifyLiveTailTerminalDrain(String tag, String endpoint, String indexPrefix) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);

        EsLogStoreConfig esConfig = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .indexPrefix(indexPrefix)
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
                return tag + "-tail-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                for (int i = 1; i <= 4; i++) {
                    ctx.logInfo(tag + "-p1-" + i);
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
                    ctx.logInfo(tag + "-p2-" + i);
                }
                return JobResult.ok("tail-ok");
            }
        };

        try (EsJobLogStore esLogStore = new EsJobLogStore(
                esConfig, EsExecutionMetadataProvider.fromExecutionStore(() -> execStore));
             JobEngine engine = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId(tag + "-tail-node")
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
                     .executionTransport(new DirectJdbcTransport(provider, dialect, esLogStore, jsonCodec))
                     .logStore(esLogStore)
                     .eventSink(esLogStore.asTerminationEventSink())
                     .jsonCodec(jsonCodec)
                     .registerHandler(streamingHandler)
                     .build()) {

            engine.start();
            String execId = engine.client().enqueue(EnqueueRequest.immediate(tag + "-tail-job", null));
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
                    if (streamed.stream().anyMatch(e -> (tag + "-p1-4").equals(e.message()))) {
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
            assertThat(esLogStore.activeTailCount()).isZero();
            assertThat(streamed).extracting(ExecutionLogEntry::message).containsExactly(
                    tag + "-p1-1", tag + "-p1-2", tag + "-p1-3", tag + "-p1-4",
                    tag + "-p2-1", tag + "-p2-2", tag + "-p2-3", tag + "-p2-4");
        }
    }

    private void verifyCrossExecutionFullTextSearchAndIsolation(String tag,
                                                                String endpoint,
                                                                String indexPrefix) {
        EsLogStoreConfig esConfig = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .indexPrefix(indexPrefix)
                .bulkBatchSize(20)
                .bulkFlushInterval(Duration.ofMillis(30))
                .refreshOnFlush(true)
                .build();

        EsExecutionMetadataProvider metaProvider = execId -> switch (execId) {
            case "s-exec-1" -> java.util.Optional.of(new EsExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "order-sync", "orders", 1_700_000_000_000L, null, true));
            case "s-exec-2" -> java.util.Optional.of(new EsExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "billing-settle", "billing", 1_700_000_000_000L, null, true));
            case "s-exec-3" -> java.util.Optional.of(new EsExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-b", "order-sync", "orders", 1_700_000_000_000L, null, true));
            default -> java.util.Optional.empty();
        };

        long baseTs = Clock.systemUTC().millis() - 10_000L;
        try (EsJobLogStore store = new EsJobLogStore(esConfig, metaProvider)) {
            store.appendBatch(List.of(
                    new ExecutionLogEntry("s-exec-1", 1, 1L, "tenant-a", LogLevel.ERROR, baseTs + 100L,
                            "gateway payment timeout orderId=9001"),
                    new ExecutionLogEntry("s-exec-1", 1, 2L, "tenant-a", LogLevel.INFO, baseTs + 200L,
                            "retry succeeded orderId=9001"),
                    new ExecutionLogEntry("s-exec-2", 1, 1L, "tenant-a", LogLevel.ERROR, baseTs + 300L,
                            "billing payment timeout invoiceId=8002"),
                    new ExecutionLogEntry("s-exec-3", 1, 1L, "tenant-b", LogLevel.ERROR, baseTs + 400L,
                            "tenant-b payment timeout orderId=7003")
            ));
            assertThat(store.flush(Duration.ofSeconds(10))).isTrue();

            // 1. 租户隔离 + 全文关键词匹配（tenant-a 命中 2 条，按 logged_at 倒序，绝不泄露 tenant-b）
            PageResult<LogSearchHit> tenantAHits = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .level(LogLevel.ERROR)
                    .fromMs(baseTs)
                    .toMs(baseTs + 1_000L)
                    .page(1)
                    .size(10)
                    .build());
            assertThat(tenantAHits.total()).isEqualTo(2L);
            assertThat(tenantAHits.items()).extracting(LogSearchHit::executionId)
                    .containsExactly("s-exec-2", "s-exec-1");

            // 1.1 验证跨页分页（size=1 查 page=1 与 page=2）及 total 精确一致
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

            // 2. allowedWorkerGroups 强隔离 + definitionKey 过滤
            PageResult<LogSearchHit> ordersAllowed = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .definitionKey("order-sync")
                    .allowedWorkerGroups(Set.of("orders"))
                    .build());
            assertThat(ordersAllowed.total()).isEqualTo(1L);
            assertThat(ordersAllowed.items()).hasSize(1);
            LogSearchHit hit = ordersAllowed.items().get(0);
            assertThat(hit.executionId()).isEqualTo("s-exec-1");
            assertThat(hit.definitionKey()).isEqualTo("order-sync");
            assertThat(hit.workerGroup()).isEqualTo("orders");
            assertThat(hit.attempt()).isEqualTo(1);
            assertThat(hit.seq()).isEqualTo(1L);

            // 3. 越权请求未授权工作组返回空页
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

    private void verifySpringBootAutoConfigurationEndToEnd(String tag, String endpoint, String indexPrefix) {
        SimpleJobHandler springHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return tag + "-spring-e2e-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ctx.logInfo("spring-" + tag + "-unique-token-alpha");
                ctx.logError("spring-" + tag + "-unique-token-beta");
                return JobResult.ok("spring-ok");
            }
        };

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AtengJobEsLogAutoConfiguration.class,
                        AtengJobAutoConfiguration.class))
                .withBean(DataSource.class, this::createMigratedH2)
                .withBean(SimpleJobHandler.class, () -> springHandler)
                .withPropertyValues(
                        "ateng.job.console.enabled=false",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.worker-group=spring-" + tag,
                        "ateng.job.worker.poll-min-backoff=30ms",
                        "ateng.job.worker.poll-max-backoff=80ms",
                        "ateng.job.log.es.enabled=true",
                        "ateng.job.log.es.endpoint=" + endpoint,
                        "ateng.job.log.es.index-prefix=" + indexPrefix,
                        "ateng.job.log.es.bulk-flush-interval=40ms",
                        "ateng.job.log.es.default-worker-group=spring-" + tag
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JobLogStore.class);
                    assertThat(context).hasSingleBean(SearchableJobLogStore.class);
                    EsJobLogStore esStore = context.getBean(EsJobLogStore.class);

                    JobEngine engine = context.getBean(JobEngine.class);
                    String execId = engine.client().enqueue(EnqueueRequest.immediate(tag + "-spring-e2e-job", null));
                    assertThat(awaitTerminal(engine, execId, Duration.ofSeconds(15)).status())
                            .isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(esStore.flush(Duration.ofSeconds(10))).isTrue();

                    List<ExecutionLogEntry> logs = awaitAllLogs(
                            engine.client(), execId, 1, 2, 20, Duration.ofSeconds(10));
                    assertThat(logs).extracting(ExecutionLogEntry::message)
                            .containsExactly("spring-" + tag + "-unique-token-alpha",
                                    "spring-" + tag + "-unique-token-beta");

                    PageResult<LogSearchHit> searched = esStore.search(LogSearchQuery.builder()
                            .tenantId("default")
                            .keyword("unique-token-beta")
                            .level(LogLevel.ERROR)
                            .allowedWorkerGroups(Set.of("spring-" + tag))
                            .build());
                    assertThat(searched.total()).isEqualTo(1L);
                    assertThat(searched.items().get(0).executionId()).isEqualTo(execId);
                });
    }

    private static String fetchRootInfo(String endpoint) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint + "/"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.body();
    }

    private static String fetchTemplateInfo(String endpoint, String templateName) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint + "/_index_template/" + templateName))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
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
        ds.setURL("jdbc:h2:mem:ateng_job_es_it_" + UUID.randomUUID().toString().replace("-", "")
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
