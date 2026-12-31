package io.github.atengk.job.plugin.log.clickhouse;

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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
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
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝三无容器 HTTP 桩契约测试：完整验证 {@link ClickHouseJobLogStore} 的幂等 {@code MergeTree} 建表、
 * {@code JSONEachRow} + GZIP 批刷、终态排空、50,000 行截断提示、Basic 与 {@code X-ClickHouse-User}/{@code X-ClickHouse-Key}
 * 鉴权、瞬态重试/404 缺表自愈与降级指标、{@code param_*} 参数化防 SQL 注入查询、GZIP 响应透明解压、
 * 实时 {@code tail} 终态收口、跨执行检索工作组隔离及 JDK 21+ 虚拟线程实跑。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class ClickHouseJobLogStoreTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    private HttpServer server;
    private String endpoint;
    private final List<Map<String, Object>> storedRows = new CopyOnWriteArrayList<>();
    private final List<String> capturedAuthHeaders = new CopyOnWriteArrayList<>();
    private final List<String> capturedChUsers = new CopyOnWriteArrayList<>();
    private final List<String> capturedChKeys = new CopyOnWriteArrayList<>();
    private final List<String> capturedInsertEncodings = new CopyOnWriteArrayList<>();
    private final List<String> capturedSelectSqls = new CopyOnWriteArrayList<>();
    private final List<Map<String, String>> capturedSelectParams = new CopyOnWriteArrayList<>();
    private final AtomicInteger ddlCallCount = new AtomicInteger(0);
    private final AtomicInteger insertCallCount = new AtomicInteger(0);
    private final AtomicInteger failFirstNInserts = new AtomicInteger(0);
    private final AtomicBoolean returnUnknownTableOnceOnInsert = new AtomicBoolean(false);
    private final AtomicBoolean return400OnceOnInsert = new AtomicBoolean(false);
    private final AtomicBoolean returnUnknownTableOnSelect = new AtomicBoolean(false);
    private final AtomicBoolean compressSelectResponse = new AtomicBoolean(false);
    private final AtomicBoolean blockInsertIndefinitely = new AtomicBoolean(false);
    private volatile CountDownLatch releaseBlockedInsert = new CountDownLatch(1);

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
        releaseBlockedInsert.countDown();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void flushesAsyncJsonEachRowWithGzipDdlBasicAuthAndTruncationNotice() throws Exception {
        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .basicAuth("ch_user", "ch_pass")
                .database("ateng_logs")
                .table("job_logs")
                .gzipEnabled(true)
                .bulkBatchSize(10)
                .bulkFlushInterval(Duration.ofSeconds(10))
                .maxLinesPerExecution(5)
                .build();

        ClickHouseExecutionMetadataProvider metaProvider = execId -> Optional.of(
                new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                        "tenant-a", "order-job", "orders", 1_700_000_000_000L, null, false));

        try (ClickHouseJobLogStore store = new ClickHouseJobLogStore(config, metaProvider)) {
            // 启动期零写入即自动异步触发幂等建表 DDL
            awaitCondition(() -> ddlCallCount.get() == 1, Duration.ofSeconds(3));

            List<ExecutionLogEntry> batch = new ArrayList<>();
            for (int i = 1; i <= 8; i++) {
                // 故意留空首条 entry.tenantId()，验证自动回退至 meta.tenantId()="tenant-a"
                String entryTenant = (i == 1) ? "   " : "tenant-a";
                batch.add(new ExecutionLogEntry(
                        "exec-trunc", 1, i, entryTenant, LogLevel.INFO, 1_700_000_000_000L + i, "line-" + i));
            }
            store.appendBatch(batch);

            // 通过终态事件 Sink 立即唤醒刷盘，无需等待 10s bulkFlushInterval
            store.asTerminationEventSink().onEvent(new ExecutionEvent(
                    ExecutionEventType.EXECUTION_SUCCEEDED,
                    "exec-trunc", "tenant-a", "order-job", "orders", "order-handler",
                    1, 1_700_000_010_000L, "ok", null, null
            ));

            awaitCondition(() -> storedRows.size() == 6 && store.stats().flushedRows() == 6L, Duration.ofSeconds(3));
            assertThat(ddlCallCount.get()).isEqualTo(1);
            assertThat(capturedInsertEncodings).contains("gzip");
            String expectedBasic = "Basic " + Base64.getEncoder()
                    .encodeToString("ch_user:ch_pass".getBytes(StandardCharsets.UTF_8));
            assertThat(capturedAuthHeaders).isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo(expectedBasic));

            // 已截断后追加日志静默忽略，绝不重复追加截断提示
            store.appendBatch(List.of(new ExecutionLogEntry(
                    "exec-trunc", 1, 9L, "tenant-a", LogLevel.INFO, 1_700_000_011_000L, "ignored-after-trunc")));
            assertThat(store.flush(Duration.ofSeconds(2))).isTrue();

            List<ExecutionLogEntry> queried = store.query("exec-trunc", 1, 0L, 20);
            assertThat(queried).hasSize(6);
            assertThat(queried.get(0).tenantId()).isEqualTo("tenant-a");
            assertThat(queried.subList(0, 5)).extracting(ExecutionLogEntry::message)
                    .containsExactly("line-1", "line-2", "line-3", "line-4", "line-5");
            assertThat(JobLogStore.isTruncationNotice(queried.get(5))).isTrue();
            assertThat(queried.get(5).seq()).isEqualTo(6L);
            assertThat(store.stats().truncatedExecutions()).isEqualTo(1L);
            assertThat(store.stats().flushedRows()).isEqualTo(6L);
        }
    }

    @Test
    void sendsClickHouseKeyHeadersRetriesTransientAndUnknownTableAndReportsDegradedMetrics() throws Exception {
        failFirstNInserts.set(1);

        AtomicInteger metricFlushed = new AtomicInteger(0);
        AtomicInteger metricRetries = new AtomicInteger(0);
        AtomicInteger metricFailed = new AtomicInteger(0);
        ClickHouseLogStoreMetrics probeMetrics = new ClickHouseLogStoreMetrics() {
            @Override
            public void onInsertSuccess(int rows, long latencyNanos) {
                metricFlushed.addAndGet(rows);
            }

            @Override
            public void onInsertRetry() {
                metricRetries.incrementAndGet();
            }

            @Override
            public void onInsertFailure(int failedRows) {
                metricFailed.addAndGet(failedRows);
            }
        };

        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .clickHouseKeyAuth("svc_writer", "ch-secret-key")
                .autoCreateTable(true)
                .gzipEnabled(false)
                .bulkBatchSize(10)
                .bulkFlushInterval(Duration.ofMillis(40))
                .maxBulkRetries(3)
                .retryInitialBackoff(Duration.ofMillis(10))
                .build();

        try (ClickHouseJobLogStore store = new ClickHouseJobLogStore(config, null, probeMetrics, Clock.systemUTC())) {
            // 1. 瞬态 503 重试恢复 + X-ClickHouse-User / X-ClickHouse-Key 头校验
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-retry", 1, 1L, "default", LogLevel.INFO, 1_700_000_000_001L, "ok-1"),
                    new ExecutionLogEntry("exec-retry", 1, 2L, "default", LogLevel.WARN, 1_700_000_000_002L, "ok-2")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();
            assertThat(capturedChUsers).isNotEmpty().allSatisfy(u -> assertThat(u).isEqualTo("svc_writer"));
            assertThat(capturedChKeys).isNotEmpty().allSatisfy(k -> assertThat(k).isEqualTo("ch-secret-key"));
            assertThat(capturedAuthHeaders).isEmpty();
            assertThat(insertCallCount.get()).isEqualTo(2);
            assertThat(metricRetries.get()).isEqualTo(1);
            assertThat(metricFlushed.get()).isEqualTo(2);
            assertThat(metricFailed.get()).isZero();

            // 2. 404 UNKNOWN_TABLE 缺表自愈：先等待启动期 DDL 完成后再测缺表自动补建并重试成功
            awaitCondition(() -> ddlCallCount.get() >= 1, Duration.ofSeconds(3));
            int ddlBefore = ddlCallCount.get();
            returnUnknownTableOnceOnInsert.set(true);
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-heal", 1, 1L, "default", LogLevel.INFO, 1_700_000_000_010L, "healed")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();
            assertThat(ddlCallCount.get()).isEqualTo(ddlBefore + 1);
            assertThat(metricFlushed.get()).isEqualTo(3);
            assertThat(metricFailed.get()).isZero();

            // 2.1 元数据提供器抛异常时 appendBatch 静默降级不抛异常，日志正常落盘
            ClickHouseExecutionMetadataProvider brokenMeta = execId -> {
                throw new IllegalStateException("simulated db outage");
            };
            try (ClickHouseJobLogStore fallbackStore = new ClickHouseJobLogStore(config, brokenMeta)) {
                fallbackStore.appendBatch(List.of(new ExecutionLogEntry(
                        "exec-meta-err", 1, 1L, "tenant-fallback", LogLevel.INFO, 1_700_000_000_015L, "survived")));
                assertThat(fallbackStore.flush(Duration.ofSeconds(5))).isTrue();
                assertThat(fallbackStore.stats().flushedRows()).isEqualTo(1L);
            }

            // 3. 503 耗尽重试次数降级放弃并上报指标
            failFirstNInserts.set(5);
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-fail", 1, 1L, "default", LogLevel.ERROR, 1_700_000_000_020L, "lost")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();
            assertThat(metricFailed.get()).isEqualTo(1);
            assertThat(store.stats().failedRows()).isEqualTo(1L);

            // 4. 400 不可重试错误直接降级不重试
            failFirstNInserts.set(0);
            int callsBefore400 = insertCallCount.get();
            int retriesBefore400 = metricRetries.get();
            return400OnceOnInsert.set(true);
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-400", 1, 1L, "default", LogLevel.ERROR, 1_700_000_000_030L, "bad")
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();
            assertThat(insertCallCount.get()).isEqualTo(callsBefore400 + 1);
            assertThat(metricRetries.get()).isEqualTo(retriesBefore400);
            assertThat(metricFailed.get()).isEqualTo(2);
        }
    }

    @Test
    void dropsExcessLogsNonBlockinglyWithoutSpuriousTruncationOrShutdownRetryStorm() {
        blockInsertIndefinitely.set(true);
        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTable(false)
                .queueCapacity(16)
                .bulkBatchSize(50)
                .bulkFlushInterval(Duration.ofMillis(20))
                .maxLinesPerExecution(20)
                .shutdownFlushTimeout(Duration.ofMillis(120))
                .requestTimeout(Duration.ofSeconds(2))
                .maxBulkRetries(3)
                .retryInitialBackoff(Duration.ofMillis(50))
                .build();

        ClickHouseJobLogStore store = new ClickHouseJobLogStore(config);
        try {
            List<ExecutionLogEntry> burst = new ArrayList<>();
            for (int i = 1; i <= 25; i++) {
                burst.add(new ExecutionLogEntry("exec-overflow", 1, i, "default", LogLevel.INFO,
                        1_700_000_000_000L + i, "m-" + i));
            }
            store.appendBatch(burst);
            assertThat(store.stats().droppedRows()).isGreaterThan(0L);
            assertThat(store.pendingQueueSize()).isLessThanOrEqualTo(16);
            assertThat(store.stats().truncatedExecutions()).isZero();

            store.close();
            assertThat(store.stats().retryCount()).isZero();
        } finally {
            releaseBlockedInsert.countDown();
            store.close();
        }
    }

    @Test
    void supportsCursorPaginationGzipResponseLiveTailCrossAttemptDrainAndCancel() throws Exception {
        compressSelectResponse.set(true);
        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTable(false)
                .bulkBatchSize(20)
                .bulkFlushInterval(Duration.ofMillis(20))
                .maxQueryBatchSize(2)
                .tailBatchSize(50)
                .tailPollInterval(Duration.ofMillis(30))
                .terminalDrainDelay(Duration.ofMillis(30))
                .build();

        AtomicBoolean isTerminal = new AtomicBoolean(false);
        ClickHouseExecutionMetadataProvider metaProvider = execId -> Optional.of(
                new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                        "tenant-a", "multi-attempt-job", "orders", 1_700_000_000_000L, null, isTerminal.get()));

        try (ClickHouseJobLogStore store = new ClickHouseJobLogStore(config, metaProvider)) {
            List<ExecutionLogEntry> entries = new ArrayList<>();
            for (int i = 1; i <= 7; i++) {
                entries.add(new ExecutionLogEntry("exec-multi", 1, i, "tenant-a", LogLevel.INFO,
                        1_700_000_000_000L + i, "a1-" + i));
            }
            for (int i = 1; i <= 5; i++) {
                entries.add(new ExecutionLogEntry("exec-multi", 2, i, "tenant-a", LogLevel.WARN,
                        1_700_000_001_000L + i, "a2-" + i));
            }
            store.appendBatch(entries);
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();

            // 1. query 跨页（maxQueryBatchSize=2）+ GZIP 响应透明解压
            List<ExecutionLogEntry> page = store.query("exec-multi", 1, 2L, 5);
            assertThat(page).extracting(ExecutionLogEntry::seq).containsExactly(3L, 4L, 5L, 6L, 7L);

            // 2. tail 跨 attempt(1 -> 2) 续传 + 终态排空回调唯一一次 onComplete
            CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
            AtomicInteger completes = new AtomicInteger(0);
            CountDownLatch done = new CountDownLatch(1);
            CountDownLatch sawInitial = new CountDownLatch(1);

            try (AutoCloseable handle = store.tail("exec-multi", 1, 5L, new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> batch) {
                    received.addAll(batch);
                    if (received.size() >= 7) {
                        sawInitial.countDown();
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
                assertThat(sawInitial.await(5, TimeUnit.SECONDS)).isTrue();
                store.appendBatch(List.of(new ExecutionLogEntry(
                        "exec-multi", 2, 6L, "tenant-a", LogLevel.INFO, 1_700_000_002_000L, "a2-final")));
                isTerminal.set(true);
                assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            }

            assertThat(completes.get()).isEqualTo(1);
            assertThat(received).extracting(ExecutionLogEntry::message).containsExactly(
                    "a1-6", "a1-7", "a2-1", "a2-2", "a2-3", "a2-4", "a2-5", "a2-final");

            // 3. 活跃态主动 cancel(close) 绝不误发 onComplete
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
    void supportsCrossExecutionSearchWithSqlInjectionSafetyWorkerGroupIsolationAndUnknownTableGrace() {
        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTable(false)
                .bulkBatchSize(10)
                .bulkFlushInterval(Duration.ofMillis(30))
                .maxSearchWindow(100)
                .build();

        ClickHouseExecutionMetadataProvider metaProvider = execId -> switch (execId) {
            case "exec-a" -> Optional.of(new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "orders-sync", "orders", 1_700_000_000_000L, null, true));
            case "exec-b" -> Optional.of(new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-a", "billing-job", "billing", 1_700_000_000_000L, null, true));
            case "exec-c" -> Optional.of(new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                    "tenant-b", "orders-sync", "orders", 1_700_000_000_000L, null, true));
            default -> Optional.empty();
        };

        try (ClickHouseJobLogStore store = new ClickHouseJobLogStore(config, metaProvider)) {
            // 1. 表尚未创建（404 UNKNOWN_TABLE）时首次查询与检索优雅返回空而非抛错
            returnUnknownTableOnSelect.set(true);
            assertThat(store.query("exec-a", 1, 0L, 10)).isEmpty();
            PageResult<LogSearchHit> emptyTable = store.search(LogSearchQuery.builder().tenantId("tenant-a").build());
            assertThat(emptyTable.total()).isZero();
            assertThat(emptyTable.items()).isEmpty();
            returnUnknownTableOnSelect.set(false);

            // 2. 写入包含 SQL 注入敏感字符与反斜杠的日志行
            String trickyMessage = "err '; DROP TABLE ateng_job_execution_log; -- path=C:\\logs\\err";
            store.appendBatch(List.of(
                    new ExecutionLogEntry("exec-a", 1, 1L, "tenant-a", LogLevel.ERROR, 1_700_000_000_100L, trickyMessage),
                    new ExecutionLogEntry("exec-a", 1, 2L, "tenant-a", LogLevel.ERROR, 1_700_000_000_200L,
                            "second payment timeout"),
                    new ExecutionLogEntry("exec-b", 1, 1L, "tenant-a", LogLevel.ERROR, 1_700_000_000_300L,
                            "billing payment timeout"),
                    new ExecutionLogEntry("exec-c", 1, 1L, "tenant-b", LogLevel.ERROR, 1_700_000_000_400L, trickyMessage)
            ));
            assertThat(store.flush(Duration.ofSeconds(5))).isTrue();

            capturedSelectSqls.clear();
            capturedSelectParams.clear();

            // 3. 恶意 SQL 注入关键词经 param_* 参数化安全匹配，且严格隔离租户与工作组
            PageResult<LogSearchHit> injectionSearch = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .keyword("'; DROP TABLE C:\\logs\\err")
                    .allowedWorkerGroups(Set.of("orders"))
                    .level(LogLevel.ERROR)
                    .build());
            assertThat(injectionSearch.total()).isEqualTo(1L);
            assertThat(injectionSearch.items()).hasSize(1);
            assertThat(injectionSearch.items().get(0).executionId()).isEqualTo("exec-a");
            assertThat(capturedSelectSqls).allSatisfy(sql -> assertThat(sql)
                    .doesNotContain("DROP TABLE")
                    .doesNotContain("C:\\logs\\err")
                    .contains("{kw_0:String}"));
            assertThat(capturedSelectParams.get(0)).containsValue("C:\\logs\\err");

            // 4. 分页精确 total（size=1 触发 COUNT 查询）
            PageResult<LogSearchHit> p1 = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .level(LogLevel.ERROR)
                    .page(1)
                    .size(1)
                    .build());
            PageResult<LogSearchHit> p2 = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .level(LogLevel.ERROR)
                    .page(2)
                    .size(1)
                    .build());
            assertThat(p1.total()).isEqualTo(3L);
            assertThat(p2.total()).isEqualTo(3L);
            assertThat(p1.items().get(0).executionId()).isEqualTo("exec-b");
            assertThat(p2.items().get(0).executionId()).isEqualTo("exec-a");

            // 5. 未授权工作组或空授权集直接短路返空，零网络请求
            int callsBeforeShortCircuit = capturedSelectSqls.size();
            PageResult<LogSearchHit> forbidden = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .workerGroup("billing")
                    .allowedWorkerGroups(Set.of("orders"))
                    .build());
            assertThat(forbidden.total()).isZero();
            assertThat(forbidden.items()).isEmpty();
            PageResult<LogSearchHit> emptyAllowed = store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .allowedWorkerGroups(Set.of())
                    .build());
            assertThat(emptyAllowed.items()).isEmpty();
            assertThat(capturedSelectSqls).hasSize(callsBeforeShortCircuit);

            // 6. 深分页超 maxSearchWindow=100 快速失败
            assertThatThrownBy(() -> store.search(LogSearchQuery.builder()
                    .tenantId("tenant-a")
                    .page(3)
                    .size(50)
                    .build()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxSearchWindow");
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

        ClickHouseLogStoreMetrics metricsProbe = new ClickHouseLogStoreMetrics() {
            @Override
            public void onInsertSuccess(int rows, long latencyNanos) {
                flushThreadRef.compareAndSet(null, Thread.currentThread());
                flushedLatch.countDown();
            }
        };
        ClickHouseLogStoreConfig config = ClickHouseLogStoreConfig.builder()
                .endpoint(endpoint)
                .autoCreateTable(false)
                .virtualThreads(true)
                .bulkBatchSize(5)
                .bulkFlushInterval(Duration.ofMillis(20))
                .tailPollInterval(Duration.ofMillis(30))
                .terminalDrainDelay(Duration.ofMillis(20))
                .build();
        ClickHouseExecutionMetadataProvider terminalMeta = execId -> Optional.of(
                new ClickHouseExecutionMetadataProvider.ExecutionMetadata(
                        "default", "vt-job", "default", 1_700_000_000_000L, null, true));

        try (ClickHouseJobLogStore store = new ClickHouseJobLogStore(config, terminalMeta, metricsProbe, Clock.systemUTC())) {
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

    // =========================================================================
    // 内存 ClickHouse HTTP 协议桩处理逻辑
    // =========================================================================

    private void handleRequest(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null) {
            capturedAuthHeaders.add(auth);
        }
        String chUser = exchange.getRequestHeaders().getFirst("X-ClickHouse-User");
        if (chUser != null) {
            capturedChUsers.add(chUser);
        }
        String chKey = exchange.getRequestHeaders().getFirst("X-ClickHouse-Key");
        if (chKey != null) {
            capturedChKeys.add(chKey);
        }

        Map<String, String> queryMap = parseQueryString(exchange.getRequestURI().getRawQuery());
        byte[] rawBody = exchange.getRequestBody().readAllBytes();
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        String bodyText = (encoding != null && encoding.toLowerCase().contains("gzip"))
                ? gunzip(rawBody)
                : new String(rawBody, StandardCharsets.UTF_8);

        String urlQuery = queryMap.getOrDefault("query", "");
        if (urlQuery.startsWith("INSERT INTO")) {
            if (encoding != null) {
                capturedInsertEncodings.add(encoding.toLowerCase());
            }
            if (blockInsertIndefinitely.get()) {
                try {
                    releaseBlockedInsert.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                writeText(exchange, 503, "Code: 159. DB::Exception: blocked", false);
                return;
            }
            insertCallCount.incrementAndGet();
            if (returnUnknownTableOnceOnInsert.compareAndSet(true, false)) {
                writeText(exchange, 404, "Code: 60. DB::Exception: Table does not exist. (UNKNOWN_TABLE)", false);
                return;
            }
            if (return400OnceOnInsert.compareAndSet(true, false)) {
                writeText(exchange, 400, "Code: 27. DB::Exception: Cannot parse input", false);
                return;
            }
            if (failFirstNInserts.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
                writeText(exchange, 503, "Code: 202. DB::Exception: Too many simultaneous queries", false);
                return;
            }
            handleInsert(exchange, bodyText);
            return;
        }

        if (bodyText.startsWith("CREATE TABLE IF NOT EXISTS")) {
            ddlCallCount.incrementAndGet();
            writeText(exchange, 200, "", false);
            return;
        }

        if (bodyText.startsWith("SELECT ")) {
            if (returnUnknownTableOnSelect.get()) {
                writeText(exchange, 404, "Code: 60. DB::Exception: Table does not exist. (UNKNOWN_TABLE)", false);
                return;
            }
            Map<String, String> params = extractClickHouseParams(queryMap);
            capturedSelectSqls.add(bodyText);
            capturedSelectParams.add(params);
            handleSelect(exchange, bodyText, params);
            return;
        }

        writeText(exchange, 400, "Unsupported stub request", false);
    }

    @SuppressWarnings("unchecked")
    private void handleInsert(HttpExchange exchange, String jsonEachRow) throws IOException {
        for (String line : jsonEachRow.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> row = JSON.fromJson(line, Map.class);
            storedRows.add(row);
        }
        writeText(exchange, 200, "", false);
    }

    private void handleSelect(HttpExchange exchange, String sql, Map<String, String> params) throws IOException {
        boolean gzipResp = compressSelectResponse.get();
        if (sql.contains("WHERE execution_id = {execution_id:String}") && sql.contains("AND attempt = {attempt:Int32}")) {
            String execId = params.get("execution_id");
            int attempt = Integer.parseInt(params.get("attempt"));
            long afterSeq = Long.parseLong(params.get("after_seq"));
            int limit = Integer.parseInt(params.get("limit"));
            List<Map<String, Object>> matched = storedRows.stream()
                    .filter(r -> execId.equals(r.get("execution_id"))
                            && asInt(r.get("attempt")) == attempt
                            && asLong(r.get("seq")) > afterSeq)
                    .sorted(Comparator.comparingLong(r -> asLong(r.get("seq"))))
                    .limit(limit)
                    .toList();
            writeText(exchange, 200, encodeRowsQuoted64(matched), gzipResp);
            return;
        }

        if (sql.contains("WHERE execution_id = {execution_id:String}") && sql.contains("cursor_attempt")) {
            String execId = params.get("execution_id");
            int cursorAttempt = Integer.parseInt(params.get("cursor_attempt"));
            long cursorSeq = Long.parseLong(params.get("cursor_seq"));
            int limit = Integer.parseInt(params.get("limit"));
            List<Map<String, Object>> matched = storedRows.stream()
                    .filter(r -> execId.equals(r.get("execution_id"))
                            && (asInt(r.get("attempt")) > cursorAttempt
                            || (asInt(r.get("attempt")) == cursorAttempt && asLong(r.get("seq")) > cursorSeq)))
                    .sorted(Comparator.comparingInt((Map<String, Object> r) -> asInt(r.get("attempt")))
                            .thenComparingLong(r -> asLong(r.get("seq"))))
                    .limit(limit)
                    .toList();
            writeText(exchange, 200, encodeRowsQuoted64(matched), gzipResp);
            return;
        }

        // 跨执行检索（明细或去重 COUNT）
        List<Map<String, Object>> matched = deduplicateByExecutionAttemptSeq(filterCrossExecutionRows(params));
        if (sql.startsWith("SELECT uniqExact(")) {
            writeText(exchange, 200, "{\"total\":\"" + matched.size() + "\"}\n", gzipResp);
            return;
        }
        matched.sort(Comparator
                .comparingLong((Map<String, Object> r) -> asLong(r.get("logged_at"))).reversed()
                .thenComparingInt(r -> asInt(r.get("attempt"))).reversed()
                .thenComparingLong(r -> asLong(r.get("seq"))).reversed()
                .thenComparing(r -> String.valueOf(r.get("execution_id")), Comparator.reverseOrder()));
        int offset = Integer.parseInt(params.getOrDefault("offset", "0"));
        int limit = Integer.parseInt(params.getOrDefault("limit", "50"));
        int start = Math.min(offset, matched.size());
        int end = Math.min(start + limit, matched.size());
        writeText(exchange, 200, encodeRowsQuoted64(matched.subList(start, end)), gzipResp);
    }

    private List<Map<String, Object>> filterCrossExecutionRows(Map<String, String> params) {
        String tenantId = params.get("tenant_id");
        String singleWg = params.get("worker_group");
        List<String> wgList = new ArrayList<>();
        for (int i = 0; params.containsKey("wg_" + i); i++) {
            wgList.add(params.get("wg_" + i));
        }
        String defKey = params.get("definition_key");
        String level = params.get("level");
        Long fromMs = params.containsKey("from_ms") ? Long.parseLong(params.get("from_ms")) : null;
        Long toMs = params.containsKey("to_ms") ? Long.parseLong(params.get("to_ms")) : null;
        List<String> kwTokens = new ArrayList<>();
        for (int i = 0; params.containsKey("kw_" + i); i++) {
            kwTokens.add(params.get("kw_" + i).toLowerCase());
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : storedRows) {
            if (tenantId != null && !tenantId.equals(String.valueOf(row.get("tenant_id")))) {
                continue;
            }
            if (singleWg != null && !singleWg.equals(String.valueOf(row.get("worker_group")))) {
                continue;
            }
            if (!wgList.isEmpty() && !wgList.contains(String.valueOf(row.get("worker_group")))) {
                continue;
            }
            if (defKey != null && !defKey.equals(String.valueOf(row.get("definition_key")))) {
                continue;
            }
            if (level != null && !level.equals(String.valueOf(row.get("level")))) {
                continue;
            }
            long loggedAt = asLong(row.get("logged_at"));
            if (fromMs != null && loggedAt < fromMs) {
                continue;
            }
            if (toMs != null && loggedAt > toMs) {
                continue;
            }
            String messageLower = String.valueOf(row.getOrDefault("message", "")).toLowerCase();
            boolean kwMatch = true;
            for (String token : kwTokens) {
                if (!messageLower.contains(token)) {
                    kwMatch = false;
                    break;
                }
            }
            if (kwMatch) {
                result.add(row);
            }
        }
        return result;
    }

    private static List<Map<String, Object>> deduplicateByExecutionAttemptSeq(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = row.get("execution_id") + ":" + asInt(row.get("attempt")) + ":" + asLong(row.get("seq"));
            unique.putIfAbsent(key, row);
        }
        return new ArrayList<>(unique.values());
    }

    private static String encodeRowsQuoted64(List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            // 模拟 ClickHouse 默认 64 位整数以字符串返回
            copy.put("seq", String.valueOf(row.get("seq")));
            copy.put("logged_at", String.valueOf(row.get("logged_at")));
            sb.append(JSON.toJson(copy)).append('\n');
        }
        return sb.toString();
    }

    private static Map<String, String> parseQueryString(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                map.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static Map<String, String> extractClickHouseParams(Map<String, String> queryMap) {
        Map<String, String> params = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : queryMap.entrySet()) {
            if (entry.getKey().startsWith("param_")) {
                params.put(entry.getKey().substring("param_".length()), unescapeTsvParam(entry.getValue()));
            }
        }
        return params;
    }

    private static String unescapeTsvParam(String escaped) {
        StringBuilder out = new StringBuilder(escaped.length());
        for (int i = 0; i < escaped.length(); i++) {
            char c = escaped.charAt(i);
            if (c == '\\' && i + 1 < escaped.length()) {
                char next = escaped.charAt(++i);
                switch (next) {
                    case '\\' -> out.append('\\');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case '0' -> out.append('\0');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    default -> out.append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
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

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzipOut = new GZIPOutputStream(out)) {
            gzipOut.write(raw);
        }
        return out.toByteArray();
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

    private static void writeText(HttpExchange exchange, int status, String text, boolean compress) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (compress) {
            bytes = gzip(bytes);
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
        }
        exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
