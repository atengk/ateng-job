package io.github.atengk.job.plugin.log.es;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝三无容器 HTTP 桩契约测试：完整验证 {@link EsJobLogStore} 的异步 {@code _bulk} 批刷、
 * GZIP 压缩、终态排空、50,000 行截断提示、Basic/API Key 鉴权头、部分条目重试与故障降级指标、
 * {@code search_after} 游标回放、实时 {@code tail} 终态收口及跨执行全文检索安全过滤。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class EsJobLogStoreTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    private HttpServer server;
    private String endpoint;
    private final List<Map<String, Object>> storedDocs = new CopyOnWriteArrayList<>();
    private final List<String> capturedAuthHeaders = new CopyOnWriteArrayList<>();
    private final List<String> capturedBulkEncodings = new CopyOnWriteArrayList<>();
    private final List<String> capturedSearchBodies = new CopyOnWriteArrayList<>();
    private final AtomicInteger templatePutCount = new AtomicInteger(0);
    private final AtomicInteger bulkCallCount = new AtomicInteger(0);
    private final AtomicInteger failFirstNBulks = new AtomicInteger(0);
    private final AtomicBoolean injectPartialBulk429Once = new AtomicBoolean(false);
    private final AtomicBoolean injectPartialBulk400Once = new AtomicBoolean(false);
    private final AtomicInteger refreshCallCount = new AtomicInteger(0);
    private final AtomicBoolean blockBulkIndefinitely = new AtomicBoolean(false);
    private volatile CountDownLatch releaseBlockedBulk = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handleRequest);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        releaseBlockedBulk.countDown();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void flushesAsyncBulkWithGzipTemplateAuthHeadersAndTruncationNotice() throws Exception {
        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .basicAuth("elastic", "pass123")
                .indexPrefix("test-logs")
                .gzipEnabled(true)
                .bulkBatchSize(10)
                .bulkFlushInterval(Duration.ofSeconds(10))
                .maxLinesPerExecution(5)
                .build();

        EsExecutionMetadataProvider metaProvider = execId -> Optional.of(
                new EsExecutionMetadataProvider.ExecutionMetadata(
                        "tenant-a", "order-job", "orders", 1_700_000_000_000L, null, false));

        try (EsJobLogStore store = new EsJobLogStore(config, metaProvider)) {
            // 灌入 8 条日志，期望仅保留 5 条业务日志 + 1 条唯一 SYSTEM 截断提示（共 6 条）
            List<ExecutionLogEntry> batch = new ArrayList<>();
            for (int i = 1; i <= 8; i++) {
                batch.add(new ExecutionLogEntry(
                        "exec-trunc", 1, i, "tenant-a", LogLevel.INFO, 1_700_000_000_000L + i, "line-" + i));
            }
            store.appendBatch(batch);

            // 通过终态事件 Sink 立即唤醒刷盘（不调用 store.flush，真证无需等待 10s bulkFlushInterval 即可排空）
            store.asTerminationEventSink().onEvent(new ExecutionEvent(
                    ExecutionEventType.EXECUTION_SUCCEEDED,
                    "exec-trunc", "tenant-a", "order-job", "orders", "order-handler",
                    1, 1_700_000_010_000L, "ok", null, null
            ));

            awaitCondition(() -> storedDocs.size() == 6 && store.stats().flushedDocs() == 6L, Duration.ofSeconds(3));
            assertThat(templatePutCount.get()).isEqualTo(1);
            assertThat(capturedBulkEncodings).contains("gzip");
            String expectedBasic = "Basic " + Base64.getEncoder()
                    .encodeToString("elastic:pass123".getBytes(StandardCharsets.UTF_8));
            assertThat(capturedAuthHeaders).isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo(expectedBasic));

            // 已截断后再次追加日志应被静默忽略，不再增加行数或重复写截断提示
            store.appendBatch(List.of(new ExecutionLogEntry(
                    "exec-trunc", 1, 9L, "tenant-a", LogLevel.INFO, 1_700_000_011_000L, "ignored-after-trunc")));
            assertThat(store.flush(Duration.ofSeconds(2))).isTrue();

            List<ExecutionLogEntry> queried = store.query("exec-trunc", 1, 0L, 20);
            assertThat(queried).hasSize(6);
            assertThat(queried.subList(0, 5)).extracting(ExecutionLogEntry::message)
                    .containsExactly("line-1", "line-2", "line-3", "line-4", "line-5");
            assertThat(JobLogStore.isTruncationNotice(queried.get(5))).isTrue();
            assertThat(queried.get(5).seq()).isEqualTo(6L);
            assertThat(store.stats().truncatedExecutions()).isEqualTo(1L);
            assertThat(store.stats().flushedDocs()).isEqualTo(6L);
        }
    }

    @Test
    void sendsApiKeyHeaderRetriesTransientAndPartialBulkErrorsAndReportsDegradedMetrics() {
        failFirstNBulks.set(1);
        injectPartialBulk429Once.set(true);

        AtomicInteger metricFlushed = new AtomicInteger(0);
        AtomicInteger metricRetries = new AtomicInteger(0);
        AtomicInteger metricFailed = new AtomicInteger(0);
        EsLogStoreMetrics probeMetrics = new EsLogStoreMetrics() {
            @Override
            public void onBulkSuccess(int docs, long latencyNanos) {
                metricFlushed.addAndGet(docs);
            }

            @Override
            public void onBulkRetry() {
                metricRetries.incrementAndGet();
            }

            @Override
            public void onBulkFailure(int failedDocs) {
                metricFailed.addAndGet(failedDocs);
            }
        };

        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .apiKeyAuth("id-1", "secret-1")
                .autoCreateTemplate(false)
                .gzipEnabled(false)
                .bulkBatchSize(10)
                .bulkFlushInterval(Duration.ofMillis(50))
                .maxBulkRetries(3)
                .retryInitialBackoff(Duration.ofMillis(10))
                .build();

        try (EsJobLogStore store = new EsJobLogStore(config, null, probeMetrics, Clock.systemUTC())) {
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-retry", 1, 1L, "default", LogLevel.INFO, 1_700_000_000_001L, "ok-1"),
                    new ExecutionLogEntry("exec-retry", 1, 2L, "default", LogLevel.WARN, 1_700_000_000_002L, "retry-2")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();

            String expectedApiKey = "ApiKey " + Base64.getEncoder()
                    .encodeToString("id-1:secret-1".getBytes(StandardCharsets.UTF_8));
            assertThat(capturedAuthHeaders).isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo(expectedApiKey));
            // 第 1 次 503 重试 + 第 2 次部分 429 重试 + 第 3 次全部成功 = 3 次 _bulk
            assertThat(bulkCallCount.get()).isEqualTo(3);
            assertThat(metricRetries.get()).isEqualTo(2);
            assertThat(metricFlushed.get()).isEqualTo(2);
            assertThat(metricFailed.get()).isZero();
            assertThat(storedDocs).hasSize(2);

            // 故障耗尽重试降级上报：连续 5 次 503 超出 maxBulkRetries=3
            failFirstNBulks.set(5);
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-fail", 1, 1L, "default", LogLevel.ERROR, 1_700_000_000_003L, "lost")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();
            assertThat(metricFailed.get()).isEqualTo(1);
            assertThat(store.stats().failedDocs()).isEqualTo(1L);

            // 部分 400 永久失败条目：先清零上段残留的 503 计数器，验证合法条目正常落盘、400 条目不触发重试直接计入失败
            failFirstNBulks.set(0);
            int callsBefore400 = bulkCallCount.get();
            int retriesBefore400 = metricRetries.get();
            injectPartialBulk400Once.set(true);
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-400", 1, 1L, "default", LogLevel.INFO, 1_700_000_000_004L, "valid-doc"),
                    new ExecutionLogEntry("exec-400", 1, 2L, "default", LogLevel.ERROR, 1_700_000_000_005L, "bad-doc")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();
            assertThat(bulkCallCount.get()).isEqualTo(callsBefore400 + 1);
            assertThat(metricRetries.get()).isEqualTo(retriesBefore400);
            assertThat(metricFlushed.get()).isEqualTo(3);
            assertThat(metricFailed.get()).isEqualTo(2);
        }
    }

    @Test
    void dropsExcessLogsNonBlockinglyWithoutSpuriousTruncationOrShutdownRetryStorm() {
        blockBulkIndefinitely.set(true);
        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTemplate(false)
                .queueCapacity(16)
                .bulkBatchSize(50)
                .bulkFlushInterval(Duration.ofMillis(20))
                .maxLinesPerExecution(20)
                .shutdownFlushTimeout(Duration.ofMillis(120))
                .requestTimeout(Duration.ofSeconds(2))
                .maxBulkRetries(3)
                .retryInitialBackoff(Duration.ofMillis(50))
                .build();

        EsJobLogStore store = new EsJobLogStore(config);
        try {
            // 同批 25 条（超过 maxLines=20 会生成末尾截断提示，但队列容量仅 16），
            // 断言队列严格不越界且不因前置业务行被丢弃而误发截断提示
            List<ExecutionLogEntry> burst = new ArrayList<>();
            for (int i = 1; i <= 25; i++) {
                burst.add(new ExecutionLogEntry("exec-overflow", 1, i, "default", LogLevel.INFO,
                        1_700_000_000_000L + i, "m-" + i));
            }
            store.appendBatch(burst);
            assertThat(store.stats().droppedDocs()).isGreaterThan(0L);
            assertThat(store.pendingQueueSize()).isLessThanOrEqualTo(16);
            assertThat(store.stats().truncatedExecutions()).isZero();

            // 强制停机超时收尾：不得在强中断后触发虚假重试风暴
            store.close();
            assertThat(store.stats().retryCount()).isZero();
        } finally {
            releaseBlockedBulk.countDown();
            store.close();
        }
    }

    @Test
    void drainsAllTailLogsWhenMaxQueryBatchSizeSmallerThanTailBatchSizeAndSupportsCrossAttemptAndCancel() throws Exception {
        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTemplate(false)
                .refreshOnFlush(false)
                .bulkBatchSize(20)
                .bulkFlushInterval(Duration.ofMillis(20))
                .maxQueryBatchSize(2)
                .tailBatchSize(50)
                .tailPollInterval(Duration.ofMillis(30))
                .terminalDrainDelay(Duration.ofMillis(30))
                .build();

        AtomicBoolean isTerminal = new AtomicBoolean(false);
        EsExecutionMetadataProvider metaProvider = execId -> Optional.of(
                new EsExecutionMetadataProvider.ExecutionMetadata(
                        "tenant-a", "multi-attempt-job", "orders", 1_700_000_000_000L, null, isTerminal.get()));

        try (EsJobLogStore store = new EsJobLogStore(config, metaProvider)) {
            List<ExecutionLogEntry> entries = new ArrayList<>();
            for (int i = 1; i <= 8; i++) {
                entries.add(new ExecutionLogEntry("exec-multi", 1, i, "tenant-a", LogLevel.INFO,
                        1_700_000_000_000L + i, "a1-" + i));
            }
            for (int i = 1; i <= 7; i++) {
                entries.add(new ExecutionLogEntry("exec-multi", 2, i, "tenant-a", LogLevel.WARN,
                        1_700_000_001_000L + i, "a2-" + i));
            }
            store.appendBatch(entries);
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();

            // 1. maxQueryBatchSize(2) < tailBatchSize(50) 且跨 attempt(1 -> 2) 断点续传 + 终态排空
            CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
            AtomicInteger completes = new AtomicInteger(0);
            CountDownLatch done = new CountDownLatch(1);
            CountDownLatch sawA1End = new CountDownLatch(1);
            try (AutoCloseable handle = store.tail("exec-multi", 1, 2L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> batch) {
                    received.addAll(batch);
                    if (received.size() >= 13) {
                        sawA1End.countDown();
                    }
                }

                @Override
                public void onComplete() {
                    completes.incrementAndGet();
                    done.countDown();
                }

                @Override
                public void onError(Throwable error) {
                    done.countDown();
                }
            })) {
                assertThat(sawA1End.await(5, TimeUnit.SECONDS)).isTrue();
                isTerminal.set(true);
                assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            }

            assertThat(completes.get()).isEqualTo(1);
            assertThat(refreshCallCount.get()).isGreaterThanOrEqualTo(2);
            assertThat(received).hasSize(13);
            assertThat(received).extracting(ExecutionLogEntry::message).containsExactly(
                    "a1-3", "a1-4", "a1-5", "a1-6", "a1-7", "a1-8",
                    "a2-1", "a2-2", "a2-3", "a2-4", "a2-5", "a2-6", "a2-7");

            // 2. 活跃执行中主动 cancel(close) 绝不误发 onComplete
            isTerminal.set(false);
            AtomicInteger cancelCompletes = new AtomicInteger(0);
            CountDownLatch firstBatch = new CountDownLatch(1);
            AutoCloseable cancelHandle = store.tail("exec-multi", 1, 0L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> batch) {
                    firstBatch.countDown();
                }

                @Override
                public void onComplete() {
                    cancelCompletes.incrementAndGet();
                }

                @Override
                public void onError(Throwable error) {
                }
            });
            assertThat(firstBatch.await(5, TimeUnit.SECONDS)).isTrue();
            cancelHandle.close();
            assertThat(cancelCompletes.get()).isZero();
            awaitCondition(() -> store.activeTailCount() == 0, Duration.ofSeconds(3));
        }
    }

    @Test
    void runsFlushAndTailOnVirtualThreadsWhenEnabledOnJdk21Plus() throws Exception {
        if (Runtime.version().feature() < 21) {
            return;
        }
        Method isVirtualMethod = Thread.class.getMethod("isVirtual");
        AtomicReference<Thread> flushThreadRef = new AtomicReference<>();
        AtomicReference<Thread> tailThreadRef = new AtomicReference<>();
        CountDownLatch flushedLatch = new CountDownLatch(1);
        CountDownLatch tailSawLatch = new CountDownLatch(1);

        EsLogStoreMetrics metricsProbe = new EsLogStoreMetrics() {
            @Override
            public void onBulkSuccess(int docs, long latencyNanos) {
                flushThreadRef.compareAndSet(null, Thread.currentThread());
                flushedLatch.countDown();
            }
        };
        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTemplate(false)
                .virtualThreads(true)
                .bulkBatchSize(5)
                .bulkFlushInterval(Duration.ofMillis(20))
                .tailPollInterval(Duration.ofMillis(30))
                .terminalDrainDelay(Duration.ofMillis(20))
                .build();
        EsExecutionMetadataProvider terminalMeta = execId -> Optional.of(
                new EsExecutionMetadataProvider.ExecutionMetadata(
                        "default", "vt-job", "default", 1_700_000_000_000L, null, true));

        try (EsJobLogStore store = new EsJobLogStore(config, terminalMeta, metricsProbe, Clock.systemUTC())) {
            store.appendBatch(List.of(new ExecutionLogEntry(
                    "exec-vt", 1, 1L, "default", LogLevel.INFO, 1_700_000_000_001L, "vt-line")));
            assertThat(flushedLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(flushThreadRef.get()).isNotNull();
            assertThat((Boolean) isVirtualMethod.invoke(flushThreadRef.get())).isTrue();

            try (AutoCloseable handle = store.tail("exec-vt", 1, 0L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> batch) {
                    tailThreadRef.compareAndSet(null, Thread.currentThread());
                    tailSawLatch.countDown();
                }

                @Override
                public void onComplete() {
                }

                @Override
                public void onError(Throwable error) {
                }
            })) {
                assertThat(tailSawLatch.await(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(tailThreadRef.get()).isNotNull();
            assertThat((Boolean) isVirtualMethod.invoke(tailThreadRef.get())).isTrue();
        }
    }

    @Test
    void supportsSearchAfterPaginationLiveTailTerminalDrainAndCrossExecutionSearchSecurity() throws Exception {
        EsLogStoreConfig config = EsLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTemplate(false)
                .bulkBatchSize(5)
                .bulkFlushInterval(Duration.ofMillis(30))
                .maxQueryBatchSize(3)
                .maxSearchWindow(100)
                .tailPollInterval(Duration.ofMillis(40))
                .tailBatchSize(3)
                .terminalDrainDelay(Duration.ofMillis(60))
                .build();

        AtomicBoolean isTerminal = new AtomicBoolean(false);
        EsExecutionMetadataProvider metaProvider = execId -> switch (execId) {
            case "exec-a" -> Optional.of(new EsExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "orders-sync", "orders", 1_700_000_000_000L, null, isTerminal.get()));
            case "exec-b" -> Optional.of(new EsExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "billing-job", "billing", 1_700_000_000_000L, null, true));
            default -> Optional.empty();
        };

        try (EsJobLogStore store = new EsJobLogStore(config, metaProvider)) {
            // 1. 写入 7 条日志并用 maxQueryBatchSize=3 跨多页 search_after 精准回放
            for (int i = 1; i <= 7; i++) {
                store.appendBatch(List.of(new ExecutionLogEntry(
                        "exec-a", 1, i, "tenant-a", i == 7 ? LogLevel.ERROR : LogLevel.INFO,
                        1_700_000_000_000L + i * 100L, "order-step-" + i + " payment timeout")));
            }
            store.appendBatch(List.of(new ExecutionLogEntry(
                    "exec-b", 1, 1L, "tenant-a", LogLevel.ERROR,
                    1_700_000_001_000L, "billing payment timeout secret")));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();

            List<ExecutionLogEntry> page = store.query("exec-a", 1, 2L, 5);
            assertThat(page).extracting(ExecutionLogEntry::seq).containsExactly(3L, 4L, 5L, 6L, 7L);

            // 2. 实时 tail 订阅断点续传 + 追加新行 + 终态排空回调唯一一次 onComplete
            CopyOnWriteArrayList<ExecutionLogEntry> tailed = new CopyOnWriteArrayList<>();
            AtomicInteger completes = new AtomicInteger(0);
            CountDownLatch doneLatch = new CountDownLatch(1);
            CountDownLatch sawSeq7 = new CountDownLatch(1);
            AtomicReference<Throwable> errRef = new AtomicReference<>();

            try (AutoCloseable handle = store.tail("exec-a", 1, 5L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> entries) {
                    tailed.addAll(entries);
                    if (tailed.stream().anyMatch(e -> e.seq() == 7L)) {
                        sawSeq7.countDown();
                    }
                }

                @Override
                public void onComplete() {
                    completes.incrementAndGet();
                    doneLatch.countDown();
                }

                @Override
                public void onError(Throwable error) {
                    errRef.set(error);
                }
            })) {
                assertThat(sawSeq7.await(5, TimeUnit.SECONDS)).isTrue();
                store.appendBatch(List.of(new ExecutionLogEntry(
                        "exec-a", 1, 8L, "tenant-a", LogLevel.INFO, 1_700_000_002_000L, "tail-final-line")));
                isTerminal.set(true);
                assertThat(doneLatch.await(5, TimeUnit.SECONDS)).isTrue();
            }

            assertThat(errRef.get()).isNull();
            assertThat(completes.get()).isEqualTo(1);
            assertThat(store.activeTailCount()).isZero();
            assertThat(tailed).extracting(ExecutionLogEntry::seq).containsExactly(6L, 7L, 8L);

            // 3. 跨执行全文检索：allowedWorkerGroups 严格隔离 + 空集/越权零请求短路 + maxSearchWindow 保护
            capturedSearchBodies.clear();
            PageResult<LogSearchHit> ordersOnly = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("payment timeout")
                    .allowedWorkerGroups(Set.of("orders"))
                    .level(LogLevel.ERROR)
                    .build());
            assertThat(ordersOnly.total()).isEqualTo(1L);
            assertThat(ordersOnly.items()).extracting(LogSearchHit::executionId).containsExactly("exec-a");
            assertThat(ordersOnly.items().get(0).definitionKey()).isEqualTo("orders-sync");
            assertThat(capturedSearchBodies.get(0)).contains("\"worker_group\":\"orders\"");

            // 请求未授权工作组或空授权集合：直接短路返回空页，不发送任何 _search 网络请求
            int beforeShortCircuit = capturedSearchBodies.size();
            PageResult<LogSearchHit> forbidden = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .workerGroup("billing")
                    .allowedWorkerGroups(Set.of("orders"))
                    .build());
            assertThat(forbidden.items()).isEmpty();
            assertThat(forbidden.total()).isZero();
            PageResult<LogSearchHit> emptyAllowed = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .allowedWorkerGroups(Set.of())
                    .build());
            assertThat(emptyAllowed.items()).isEmpty();
            assertThat(capturedSearchBodies).hasSize(beforeShortCircuit);

            // 深分页超过 maxSearchWindow=100 拦截
            assertThatThrownBy(() -> store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .page(3)
                    .size(50)
                    .build()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxSearchWindow");
        }
    }

    // =========================================================================
    // 内存 ES/OpenSearch REST 桩处理逻辑
    // =========================================================================

    private void handleRequest(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null) {
            capturedAuthHeaders.add(auth);
        }
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        byte[] rawBody = exchange.getRequestBody().readAllBytes();
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        String bodyText = (encoding != null && encoding.toLowerCase().contains("gzip"))
                ? gunzip(rawBody)
                : new String(rawBody, StandardCharsets.UTF_8);

        if ("PUT".equals(method) && path.startsWith("/_index_template/")) {
            templatePutCount.incrementAndGet();
            writeJson(exchange, 200, "{\"acknowledged\":true}");
            return;
        }
        if ("POST".equals(method) && path.equals("/_bulk")) {
            if (encoding != null) {
                capturedBulkEncodings.add(encoding.toLowerCase());
            }
            if (blockBulkIndefinitely.get()) {
                try {
                    releaseBlockedBulk.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                writeJson(exchange, 503, "{\"error\":\"blocked\"}");
                return;
            }
            bulkCallCount.incrementAndGet();
            if (failFirstNBulks.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
                writeJson(exchange, 503, "{\"error\":\"cluster_unavailable\"}");
                return;
            }
            handleBulk(exchange, bodyText);
            return;
        }
        if ("POST".equals(method) && path.endsWith("/_search")) {
            capturedSearchBodies.add(bodyText);
            handleSearch(exchange, bodyText);
            return;
        }
        if ("POST".equals(method) && path.endsWith("/_refresh")) {
            refreshCallCount.incrementAndGet();
            writeJson(exchange, 200, "{\"_shards\":{\"total\":1,\"successful\":1,\"failed\":0}}");
            return;
        }
        writeJson(exchange, 404, "{\"error\":\"not_found\"}");
    }

    @SuppressWarnings("unchecked")
    private void handleBulk(HttpExchange exchange, String ndjson) throws IOException {
        String[] lines = ndjson.split("\n");
        List<Map<String, Object>> parsedPairs = new ArrayList<>();
        for (int i = 0; i + 1 < lines.length; i += 2) {
            if (lines[i].isBlank() || lines[i + 1].isBlank()) {
                continue;
            }
            Map<String, Object> doc = JSON.fromJson(lines[i + 1], Map.class);
            parsedPairs.add(doc);
        }

        if (injectPartialBulk429Once.compareAndSet(true, false) && parsedPairs.size() >= 2) {
            upsertDoc(parsedPairs.get(0));
            String resp = "{\"took\":2,\"errors\":true,\"items\":["
                    + "{\"index\":{\"status\":201}},"
                    + "{\"index\":{\"status\":429,\"error\":{\"type\":\"es_rejected_execution_exception\"}}}"
                    + "]}";
            writeJson(exchange, 200, resp);
            return;
        }
        if (injectPartialBulk400Once.compareAndSet(true, false) && parsedPairs.size() >= 2) {
            upsertDoc(parsedPairs.get(0));
            String resp = "{\"took\":2,\"errors\":true,\"items\":["
                    + "{\"index\":{\"status\":201}},"
                    + "{\"index\":{\"status\":400,\"error\":{\"type\":\"mapper_parsing_exception\"}}}"
                    + "]}";
            writeJson(exchange, 200, resp);
            return;
        }

        for (Map<String, Object> doc : parsedPairs) {
            upsertDoc(doc);
        }
        writeJson(exchange, 200, "{\"took\":1,\"errors\":false,\"items\":[]}");
    }

    private void upsertDoc(Map<String, Object> doc) {
        String key = doc.get("execution_id") + ":" + doc.get("attempt") + ":" + doc.get("seq");
        storedDocs.removeIf(existing ->
                key.equals(existing.get("execution_id") + ":" + existing.get("attempt") + ":" + existing.get("seq")));
        storedDocs.add(doc);
    }

    @SuppressWarnings("unchecked")
    private void handleSearch(HttpExchange exchange, String dslText) throws IOException {
        Map<String, Object> dsl = JSON.fromJson(dslText, Map.class);
        int from = dsl.get("from") instanceof Number n ? n.intValue() : 0;
        int size = dsl.get("size") instanceof Number n ? n.intValue() : 50;
        Map<String, Object> bool = (Map<String, Object>) ((Map<String, Object>) dsl.get("query")).get("bool");
        List<Map<String, Object>> filters = (List<Map<String, Object>>) bool.getOrDefault("filter", List.of());
        List<Map<String, Object>> musts = (List<Map<String, Object>>) bool.getOrDefault("must", List.of());
        List<Object> searchAfter = (List<Object>) dsl.get("search_after");
        boolean isCrossSearch = Boolean.TRUE.equals(dsl.get("track_total_hits"));

        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> doc : storedDocs) {
            if (!matchesFilters(doc, filters)) {
                continue;
            }
            if (!matchesMusts(doc, musts)) {
                continue;
            }
            matched.add(doc);
        }

        if (isCrossSearch) {
            matched.sort(Comparator
                    .comparingLong((Map<String, Object> d) -> asLong(d.get("logged_at"))).reversed()
                    .thenComparingInt(d -> asInt(d.get("attempt"))).reversed()
                    .thenComparingLong(d -> asLong(d.get("seq"))).reversed());
        } else {
            matched.sort(Comparator
                    .comparingInt((Map<String, Object> d) -> asInt(d.get("attempt")))
                    .thenComparingLong(d -> asLong(d.get("seq"))));
            if (searchAfter != null && searchAfter.size() == 2) {
                int saAttempt = asInt(searchAfter.get(0));
                long saSeq = asLong(searchAfter.get(1));
                matched.removeIf(d -> {
                    int a = asInt(d.get("attempt"));
                    long s = asLong(d.get("seq"));
                    return a < saAttempt || (a == saAttempt && s <= saSeq);
                });
            }
        }

        long total = matched.size();
        int start = Math.min(from, matched.size());
        int end = Math.min(start + size, matched.size());
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map<String, Object> doc : matched.subList(start, end)) {
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("_source", doc);
            hit.put("sort", List.of(asInt(doc.get("attempt")), asLong(doc.get("seq"))));
            hits.add(hit);
        }
        Map<String, Object> resp = Map.of(
                "hits", Map.of(
                        "total", Map.of("value", total, "relation", "eq"),
                        "hits", hits
                )
        );
        writeJson(exchange, 200, JSON.toJson(resp));
    }

    @SuppressWarnings("unchecked")
    private static boolean matchesFilters(Map<String, Object> doc, List<Map<String, Object>> filters) {
        for (Map<String, Object> f : filters) {
            if (f.containsKey("term")) {
                Map<String, Object> term = (Map<String, Object>) f.get("term");
                for (Map.Entry<String, Object> e : term.entrySet()) {
                    Object actual = doc.get(e.getKey());
                    if (actual == null || !String.valueOf(actual).equals(String.valueOf(e.getValue()))) {
                        return false;
                    }
                }
            } else if (f.containsKey("terms")) {
                Map<String, Object> terms = (Map<String, Object>) f.get("terms");
                for (Map.Entry<String, Object> e : terms.entrySet()) {
                    List<?> allowed = (List<?>) e.getValue();
                    Object actual = doc.get(e.getKey());
                    if (actual == null || allowed.stream().noneMatch(v -> String.valueOf(v).equals(String.valueOf(actual)))) {
                        return false;
                    }
                }
            } else if (f.containsKey("range")) {
                Map<String, Object> range = (Map<String, Object>) f.get("range");
                for (Map.Entry<String, Object> e : range.entrySet()) {
                    long actual = asLong(doc.get(e.getKey()));
                    Map<String, Object> bounds = (Map<String, Object>) e.getValue();
                    if (bounds.containsKey("gt") && actual <= asLong(bounds.get("gt"))) {
                        return false;
                    }
                    if (bounds.containsKey("gte") && actual < asLong(bounds.get("gte"))) {
                        return false;
                    }
                    if (bounds.containsKey("lte") && actual > asLong(bounds.get("lte"))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean matchesMusts(Map<String, Object> doc, List<Map<String, Object>> musts) {
        for (Map<String, Object> m : musts) {
            if (m.containsKey("match")) {
                Map<String, Object> match = (Map<String, Object>) m.get("match");
                for (Map.Entry<String, Object> e : match.entrySet()) {
                    String text = String.valueOf(doc.getOrDefault(e.getKey(), "")).toLowerCase();
                    Map<String, Object> spec = (Map<String, Object>) e.getValue();
                    String kw = String.valueOf(spec.get("query")).toLowerCase();
                    for (String token : kw.split("\\s+")) {
                        if (!token.isBlank() && !text.contains(token)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static int asInt(Object val) {
        return val instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(val));
    }

    private static long asLong(Object val) {
        return val instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(val));
    }

    private static String gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream gzipIn = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return new String(gzipIn.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
