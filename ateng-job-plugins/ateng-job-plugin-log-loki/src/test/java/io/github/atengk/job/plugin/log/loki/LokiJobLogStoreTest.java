package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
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
 * 接缝三（{@code JobLogStore}）可控本地 HTTP/WebSocket 桩全面单元测试。
 *
 * <p>完整覆盖：
 * <ol>
 *   <li>Push JSON 低基数 Label + Structured Metadata、{@code X-Scope-OrgID}、Basic/Bearer 鉴权与 GZIP 压缩解压；</li>
 *   <li>429/503 指数退避重试不丢行、400 客户端错误快速失败、50,000 行软上限与唯一 {@code SYSTEM} 截断提示；</li>
 *   <li>{@code query_range} 多窗口自动翻页、乱序去重排序与跨 {@code attempt} 隔离；</li>
 *   <li>纯 JDK {@code WebSocket} 实时 {@code /loki/api/v1/tail}（含多帧文本重组）与终态排空 {@code onComplete()}；</li>
 *   <li>反向代理拒绝 WebSocket 握手（HTTP 426 / 429）或运行期断连时无缝降级短轮询 {@code query_range} 并完整排空；</li>
 *   <li>取消订阅立即释放 WebSocket 与守护线程（零泄漏）及虚拟线程并发安全回归。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class LokiJobLogStoreTest {

    @Test
    void pushesCompressedStructuredMetadataWithAuthOrgHeadersRetriesTransientErrorsAndEnforcesSoftLimit() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            // 前 2 次 Push 返回 429 与 503，验证自动指数退避重试且不污染本地幂等状态
            stub.remainingPushFailures.set(2);

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .scopeOrgId("org-alpha")
                    .bearerAuth("secret-api-token")
                    .serviceLabel("ateng-job")
                    .gzipEnabled(true)
                    .maxPushRetries(3)
                    .retryInitialBackoff(Duration.ofMillis(20))
                    .maxLinesPerExecution(3)
                    .build();

            LokiExecutionMetadataProvider metaProvider = execId -> Optional.of(
                    new LokiExecutionMetadataProvider.ExecutionMetadata(
                            "tenant-1", "orders", System.currentTimeMillis() - 5000L, null, false));

            try (LokiJobLogStore store = new LokiJobLogStore(config, metaProvider)) {
                long now = System.currentTimeMillis();
                // 写入 5 行（含重复 seq=2），超过 maxLinesPerExecution=3 应保留 3 条业务日志 + 唯一 1 条 SYSTEM 截断提示
                store.appendBatch(List.of(
                        new ExecutionLogEntry("exec-limit", 1, 1, "tenant-1", LogLevel.INFO, now, "line-1"),
                        new ExecutionLogEntry("exec-limit", 1, 2, "tenant-1", LogLevel.INFO, now + 1, "line-2"),
                        new ExecutionLogEntry("exec-limit", 1, 2, "tenant-1", LogLevel.INFO, now + 1, "line-2-dup"),
                        new ExecutionLogEntry("exec-limit", 1, 3, "tenant-1", LogLevel.WARN, now + 2, "line-3"),
                        new ExecutionLogEntry("exec-limit", 1, 4, "tenant-1", LogLevel.ERROR, now + 3, "line-4-dropped")
                ));
                // 截断后再次追加应直接静默短路，不再产生新的 HTTP Push
                int pushCallsAfterTrunc = stub.pushRequestCount.get();
                store.appendBatch(List.of(
                        new ExecutionLogEntry("exec-limit", 1, 5, "tenant-1", LogLevel.INFO, now + 4, "line-5-ignored")
                ));
                assertThat(stub.pushRequestCount.get()).isEqualTo(pushCallsAfterTrunc);

                // 校验请求头（GZIP + X-Scope-OrgID + Bearer Token）与低基数标签
                assertThat(stub.lastPushHeaders.get("content-encoding")).isEqualTo("gzip");
                assertThat(stub.lastPushHeaders.get("x-scope-orgid")).isEqualTo("org-alpha");
                assertThat(stub.lastPushHeaders.get("authorization")).isEqualTo("Bearer secret-api-token");
                assertThat(stub.lastPushRawJson.get())
                        .contains("\"stream\":{\"service\":\"ateng-job\",\"tenant_id\":\"tenant-1\",\"worker_group\":\"orders\"}")
                        .doesNotContain("line-4-dropped");

                // 校验查询结果：3 条业务日志 + 1 条 SYSTEM 截断提示
                List<ExecutionLogEntry> queried = store.query("exec-limit", 1, 0L, 10);
                assertThat(queried).hasSize(4);
                assertThat(queried).extracting(ExecutionLogEntry::message)
                        .containsExactly("line-1", "line-2", "line-3", JobLogStore.formatTruncationNotice(3));
                assertThat(JobLogStore.isTruncationNotice(queried.get(3))).isTrue();

                // 400 客户端错误应快速失败，不消耗重试次数
                stub.forcePushStatus.set(400);
                int beforeBadReq = stub.pushRequestCount.get();
                assertThatThrownBy(() -> store.appendBatch(List.of(
                        new ExecutionLogEntry("exec-400", 1, 1, "tenant-1", LogLevel.INFO, now, "bad"))))
                        .isInstanceOf(AtengJobException.class)
                        .hasMessageContaining("status=400");
                assertThat(stub.pushRequestCount.get()).isEqualTo(beforeBadReq + 1);
            }
        }
    }

    @Test
    void supportsMultiWindowPaginationAndDeduplicationAcrossAttempts() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            // 将单页上限调小为 4，强制验证 query() 自动推进时间窗多页翻页能力
            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .gzipEnabled(false)
                    .maxQueryLimit(4)
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config)) {
                long baseMs = System.currentTimeMillis() - 10_000L;
                List<ExecutionLogEntry> batch = new ArrayList<>();
                for (int seq = 1; seq <= 10; seq++) {
                    batch.add(new ExecutionLogEntry("exec-page", 1, seq, "default", LogLevel.INFO, baseMs + seq * 10L, "a1-" + seq));
                }
                batch.add(new ExecutionLogEntry("exec-page", 2, 1, "default", LogLevel.WARN, baseMs + 200L, "a2-1"));
                batch.add(new ExecutionLogEntry("exec-page", 2, 2, "default", LogLevel.INFO, baseMs + 210L, "a2-2"));
                store.appendBatch(batch);

                // 从游标 afterSeq=5 取 3 条（需跨多页越过前 5 条，精准返回 seq 6, 7, 8）
                List<ExecutionLogEntry> page = store.query("exec-page", 1, 5L, 3);
                assertThat(page).extracting(ExecutionLogEntry::seq).containsExactly(6L, 7L, 8L);
                assertThat(page).extracting(ExecutionLogEntry::message).containsExactly("a1-6", "a1-7", "a1-8");
                assertThat(stub.queryRangeRequestCount.get()).isGreaterThanOrEqualTo(2);

                // attempt=2 严格隔离
                List<ExecutionLogEntry> attempt2 = store.query("exec-page", 2, 0L, 10);
                assertThat(attempt2).extracting(ExecutionLogEntry::message).containsExactly("a2-1", "a2-2");
            }
        }
    }

    @Test
    void streamsLiveLogsViaPureJdkWebSocketWithFragmentedFramesAndCompletesOnTerminalDrain() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            AtomicBoolean isTerminal = new AtomicBoolean(false);
            long createdAt = System.currentTimeMillis() - 2000L;
            LokiExecutionMetadataProvider metaProvider = execId -> Optional.of(
                    new LokiExecutionMetadataProvider.ExecutionMetadata(
                            "t-ws", "orders", createdAt,
                            isTerminal.get() ? System.currentTimeMillis() : null,
                            isTerminal.get()));

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .scopeOrgId("org-ws")
                    .basicAuth("ws-user", "ws-pass")
                    .websocketTailEnabled(true)
                    .tailPollInterval(Duration.ofMillis(40))
                    .terminalDrainDelay(Duration.ofMillis(40))
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config, metaProvider)) {
                long t0 = System.currentTimeMillis();
                // 历史日志（应通过初始 Backfill 交付）
                store.appendBatch(List.of(
                        new ExecutionLogEntry("exec-ws", 1, 1, "t-ws", LogLevel.INFO, t0, "history-1")
                ));

                CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
                CountDownLatch wsLiveArrived = new CountDownLatch(1);
                CountDownLatch completed = new CountDownLatch(1);

                try (AutoCloseable handle = store.tail("exec-ws", 1, 0L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        received.addAll(entries);
                        if (received.stream().anyMatch(e -> "ws-frag-3".equals(e.message()))) {
                            wsLiveArrived.countDown();
                        }
                    }

                    @Override
                    public void onComplete() {
                        completed.countDown();
                    }
                })) {
                    // 等待真实 RFC 6455 WebSocket 握手建立并验证携带鉴权与租户头
                    assertThat(stub.wsConnectedLatch.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(stub.lastWsHeaders.get("x-scope-orgid")).isEqualTo("org-ws");
                    assertThat(stub.lastWsHeaders.get("authorization")).startsWith("Basic ");

                    // 经 WebSocket 推送重复的 history-1（应去重）+ 新增 ws-live-2 + 多帧分片 ws-frag-3
                    String wsFrame1 = LokiJsonCodec.encodePushPayload("ateng-job", "orders", List.of(
                            new LokiJsonCodec.PushItem(new ExecutionLogEntry("exec-ws", 1, 1, "t-ws", LogLevel.INFO, t0, "history-1"), "orders"),
                            new LokiJsonCodec.PushItem(new ExecutionLogEntry("exec-ws", 1, 2, "t-ws", LogLevel.INFO, t0 + 10, "ws-live-2"), "orders")
                    ));
                    String wsFrame2 = LokiJsonCodec.encodePushPayload("ateng-job", "orders", List.of(
                            new LokiJsonCodec.PushItem(new ExecutionLogEntry("exec-ws", 1, 3, "t-ws", LogLevel.WARN, t0 + 20, "ws-frag-3"), "orders")
                    ));
                    stub.sendWsText(wsFrame1, false);
                    stub.sendWsText(wsFrame2, true);

                    assertThat(wsLiveArrived.await(3, TimeUnit.SECONDS)).isTrue();

                    // 写入终态前最后一条尾批日志（仅落盘到 query_range，不经 WS 推），验证终态排空必不漏尾批！
                    store.appendBatch(List.of(
                            new ExecutionLogEntry("exec-ws", 1, 4, "t-ws", LogLevel.INFO, t0 + 30, "final-drained-4")
                    ));
                    isTerminal.set(true);

                    assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(received).extracting(ExecutionLogEntry::message)
                            .containsExactly("history-1", "ws-live-2", "ws-frag-3", "final-drained-4");
                    assertThat(store.websocketFallbackCount()).isZero();
                }
                assertThat(store.activeTailCount()).isZero();
            }
        }
    }

    @Test
    void automaticallyFallsBackToQueryRangePollingWhenWebSocketHandshakeRejectedAndDrainsCleanly() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            // 模拟反向代理/网关拒绝 WebSocket 升级（HTTP 426 Upgrade Required）
            stub.rejectWebSocketStatus.set(426);

            AtomicBoolean isTerminal = new AtomicBoolean(false);
            long createdAt = System.currentTimeMillis() - 2000L;
            LokiExecutionMetadataProvider metaProvider = execId -> Optional.of(
                    new LokiExecutionMetadataProvider.ExecutionMetadata(
                            "default", "billing", createdAt,
                            isTerminal.get() ? System.currentTimeMillis() : null,
                            isTerminal.get()));

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .websocketTailEnabled(true)
                    .tailPollInterval(Duration.ofMillis(30))
                    .terminalDrainDelay(Duration.ofMillis(30))
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config, metaProvider)) {
                long t0 = System.currentTimeMillis();
                store.appendBatch(List.of(
                        new ExecutionLogEntry("exec-fb", 1, 1, "default", LogLevel.INFO, t0, "step-1")
                ));

                CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
                CountDownLatch step2Arrived = new CountDownLatch(1);
                CountDownLatch completed = new CountDownLatch(1);

                try (AutoCloseable handle = store.tail("exec-fb", 1, 0L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        received.addAll(entries);
                        if (received.stream().anyMatch(e -> "step-2".equals(e.message()))) {
                            step2Arrived.countDown();
                        }
                    }

                    @Override
                    public void onComplete() {
                        completed.countDown();
                    }
                })) {
                    // 等待降级短轮询激活后再追加跨 attempt 增量日志
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (System.nanoTime() < deadline && store.websocketFallbackCount() < 1L) {
                        Thread.sleep(15);
                    }
                    assertThat(store.websocketFallbackCount()).isEqualTo(1L);

                    store.appendBatch(List.of(
                            new ExecutionLogEntry("exec-fb", 1, 2, "default", LogLevel.INFO, t0 + 10, "step-2"),
                            new ExecutionLogEntry("exec-fb", 2, 1, "default", LogLevel.WARN, t0 + 20, "retry-1")
                    ));
                    assertThat(step2Arrived.await(3, TimeUnit.SECONDS)).isTrue();

                    store.appendBatch(List.of(
                            new ExecutionLogEntry("exec-fb", 2, 2, "default", LogLevel.INFO, t0 + 30, "retry-2-final")
                    ));
                    isTerminal.set(true);

                    assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(received).extracting(ExecutionLogEntry::message)
                            .containsExactly("step-1", "step-2", "retry-1", "retry-2-final");
                    assertThat(received).extracting(ExecutionLogEntry::attempt)
                            .containsExactly(1, 1, 2, 2);
                }
                assertThat(store.activeTailCount()).isZero();
            }
        }
    }

    @Test
    void fallsBackWithoutBusySpinWhenActiveWebSocketDropsMidStream() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            AtomicBoolean isTerminal = new AtomicBoolean(false);
            long createdAt = System.currentTimeMillis() - 2000L;
            LokiExecutionMetadataProvider metaProvider = execId -> Optional.of(
                    new LokiExecutionMetadataProvider.ExecutionMetadata(
                            "t-drop", "orders", createdAt,
                            isTerminal.get() ? System.currentTimeMillis() : null,
                            isTerminal.get()));

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .websocketTailEnabled(true)
                    .tailPollInterval(Duration.ofMillis(80))
                    .terminalDrainDelay(Duration.ofMillis(40))
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config, metaProvider)) {
                long t0 = System.currentTimeMillis();
                CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
                CountDownLatch wsFirstArrived = new CountDownLatch(1);
                CountDownLatch pollSecondArrived = new CountDownLatch(1);
                CountDownLatch completed = new CountDownLatch(1);

                try (AutoCloseable handle = store.tail("exec-drop", 1, 0L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        received.addAll(entries);
                        if (received.stream().anyMatch(e -> "ws-before-drop".equals(e.message()))) {
                            wsFirstArrived.countDown();
                        }
                        if (received.stream().anyMatch(e -> "poll-after-drop".equals(e.message()))) {
                            pollSecondArrived.countDown();
                        }
                    }

                    @Override
                    public void onComplete() {
                        completed.countDown();
                    }
                })) {
                    assertThat(stub.wsConnectedLatch.await(3, TimeUnit.SECONDS)).isTrue();
                    String wsFrame = LokiJsonCodec.encodePushPayload("ateng-job", "orders", List.of(
                            new LokiJsonCodec.PushItem(
                                    new ExecutionLogEntry("exec-drop", 1, 1, "t-drop", LogLevel.INFO, t0, "ws-before-drop"),
                                    "orders")
                    ));
                    stub.sendWsText(wsFrame, false);
                    assertThat(wsFirstArrived.await(3, TimeUnit.SECONDS)).isTrue();

                    // 模拟中间网络闪断：服务端强关已建立的 WebSocket 连接
                    stub.dropAllWebSockets();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (System.nanoTime() < deadline && store.websocketFallbackCount() < 1L) {
                        Thread.sleep(15);
                    }
                    assertThat(store.websocketFallbackCount()).isEqualTo(1L);

                    // 校验降级短轮询按 tailPollInterval 节流，不会发生忙等爆发
                    int countBefore = stub.queryRangeRequestCount.get();
                    Thread.sleep(200);
                    int pollsIn200Ms = stub.queryRangeRequestCount.get() - countBefore;
                    assertThat(pollsIn200Ms).isBetween(1, 6);

                    // 降级后继续写入新日志并进入终态，验证无缝续跑且完整排空
                    store.appendBatch(List.of(
                            new ExecutionLogEntry("exec-drop", 1, 2, "t-drop", LogLevel.WARN, t0 + 50, "poll-after-drop")
                    ));
                    assertThat(pollSecondArrived.await(3, TimeUnit.SECONDS)).isTrue();
                    isTerminal.set(true);
                    assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(received).extracting(ExecutionLogEntry::message)
                            .containsExactly("ws-before-drop", "poll-after-drop");
                }
            }
        }
    }

    @Test
    void doesNotPolluteLocalStateWhenAppendBatchFailsAndRecoversOnSubsequentRetry() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .maxPushRetries(0)
                    .maxLinesPerExecution(5)
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config)) {
                long now = System.currentTimeMillis();
                List<ExecutionLogEntry> batch = List.of(
                        new ExecutionLogEntry("exec-retry-clean", 1, 1, "default", LogLevel.INFO, now, "m1"),
                        new ExecutionLogEntry("exec-retry-clean", 1, 2, "default", LogLevel.INFO, now + 1, "m2")
                );
                // 首次推送返回 503 且不重试：抛出异常后本地幂等状态不得提交
                stub.forcePushStatus.set(503);
                assertThatThrownBy(() -> store.appendBatch(batch))
                        .isInstanceOf(AtengJobException.class)
                        .hasMessageContaining("status=503");

                // 恢复 2xx 后重新调用 appendBatch 应完整写入，零丢行
                stub.forcePushStatus.set(0);
                store.appendBatch(batch);

                List<ExecutionLogEntry> queried = store.query("exec-retry-clean", 1, 0L, 10);
                assertThat(queried).extracting(ExecutionLogEntry::message).containsExactly("m1", "m2");
            }
        }
    }

    @Test
    void handlesSameNanosecondPageBoundaryAndOutOfOrderEntriesWithoutSkipping() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            // 构造多条落于完全相同纳秒时间戳的日志 + 乱序页：单页上限 2，验证重叠推进与去重零漏行
            long fixedTsNs = (System.currentTimeMillis() - 1000L) * 1_000_000L;
            long baseMs = fixedTsNs / 1_000_000L;
            stub.injectRawEntry(fixedTsNs, new ExecutionLogEntry("exec-same-ns", 1, 1, "default", LogLevel.INFO, baseMs, "s1"), "default");
            stub.injectRawEntry(fixedTsNs + 10L, new ExecutionLogEntry("exec-same-ns", 1, 3, "default", LogLevel.INFO, baseMs, "s3-early"), "default");
            stub.injectRawEntry(fixedTsNs + 10L, new ExecutionLogEntry("exec-same-ns", 1, 2, "default", LogLevel.INFO, baseMs, "s2-same-ts"), "default");
            stub.injectRawEntry(fixedTsNs + 20L, new ExecutionLogEntry("exec-same-ns", 1, 4, "default", LogLevel.INFO, baseMs, "s4"), "default");

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .maxQueryLimit(2)
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config)) {
                // 取前 2 条必须拿到连续的 seq 1, 2（不能因先遇到 seq 3 而提前返回 [1, 3] 跳过 2）
                List<ExecutionLogEntry> firstTwo = store.query("exec-same-ns", 1, 0L, 2);
                assertThat(firstTwo).extracting(ExecutionLogEntry::seq).containsExactly(1L, 2L);
                assertThat(firstTwo).extracting(ExecutionLogEntry::message).containsExactly("s1", "s2-same-ts");

                List<ExecutionLogEntry> nextTwo = store.query("exec-same-ns", 1, 2L, 2);
                assertThat(nextTwo).extracting(ExecutionLogEntry::seq).containsExactly(3L, 4L);
            }
        }
    }

    @Test
    void keepsTailOpenWhenUsingExplicitNoneMetadataProvider() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .websocketTailEnabled(false)
                    .tailPollInterval(Duration.ofMillis(25))
                    .build();

            AtomicBoolean completedCalled = new AtomicBoolean(false);
            try (LokiJobLogStore store = new LokiJobLogStore(config, LokiExecutionMetadataProvider.none())) {
                try (AutoCloseable handle = store.tail("exec-untracked", 1, 0L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                    }

                    @Override
                    public void onComplete() {
                        completedCalled.set(true);
                    }
                })) {
                    // 超过 3 个探测周期（25ms * 8 = 200ms），none() 不得误判为 NOT_FOUND 而提前发 onComplete
                    Thread.sleep(200);
                    assertThat(completedCalled.get()).isFalse();
                    assertThat(store.activeTailCount()).isEqualTo(1);
                }
                assertThat(store.activeTailCount()).isZero();
            }
        }
    }

    @Test
    void resumesTailFromNonZeroLastEventIdCursorAndSurvivesTransient429WithGzipResponse() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            // 响应启用 GZIP 压缩 + WebSocket 遇 429 限流拒绝 + query_range 首次遇 429 瞬态限流
            stub.gzipQueryResponses.set(true);
            stub.rejectWebSocketStatus.set(429);
            stub.remainingQuery429Failures.set(2);

            AtomicBoolean isTerminal = new AtomicBoolean(false);
            long createdAt = System.currentTimeMillis() - 2000L;
            LokiExecutionMetadataProvider metaProvider = execId -> Optional.of(
                    new LokiExecutionMetadataProvider.ExecutionMetadata(
                            "t-resume", "orders", createdAt,
                            isTerminal.get() ? System.currentTimeMillis() : null,
                            isTerminal.get()));

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .websocketTailEnabled(true)
                    .maxPushRetries(2)
                    .retryInitialBackoff(Duration.ofMillis(15))
                    .tailPollInterval(Duration.ofMillis(30))
                    .terminalDrainDelay(Duration.ofMillis(30))
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config, metaProvider)) {
                long t0 = System.currentTimeMillis();
                store.appendBatch(List.of(
                        new ExecutionLogEntry("exec-resume", 1, 1, "t-resume", LogLevel.INFO, t0, "a1-1"),
                        new ExecutionLogEntry("exec-resume", 1, 2, "t-resume", LogLevel.INFO, t0 + 1, "a1-2"),
                        new ExecutionLogEntry("exec-resume", 1, 3, "t-resume", LogLevel.INFO, t0 + 2, "a1-3"),
                        new ExecutionLogEntry("exec-resume", 2, 1, "t-resume", LogLevel.WARN, t0 + 3, "a2-1")
                ));

                CopyOnWriteArrayList<ExecutionLogEntry> received = new CopyOnWriteArrayList<>();
                AtomicReference<Throwable> tailErr = new AtomicReference<>();
                CountDownLatch completed = new CountDownLatch(1);

                // 从非零断点 (attempt=1, lastSeq=2) 续传：应跳过 a1-1/a1-2，无缝交付 a1-3、a2-1 与后续 a2-2
                try (AutoCloseable handle = store.tail("exec-resume", 1, 2L, new LogTailListener() {
                    @Override
                    public void onLogs(List<ExecutionLogEntry> entries) {
                        received.addAll(entries);
                    }

                    @Override
                    public void onComplete() {
                        completed.countDown();
                    }

                    @Override
                    public void onError(Throwable error) {
                        tailErr.compareAndSet(null, error);
                    }
                })) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (System.nanoTime() < deadline && received.size() < 2) {
                        Thread.sleep(20);
                    }
                    store.appendBatch(List.of(
                            new ExecutionLogEntry("exec-resume", 2, 2, "t-resume", LogLevel.INFO, t0 + 10, "a2-2")
                    ));
                    isTerminal.set(true);
                    assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
                }

                assertThat(tailErr.get()).isNull();
                assertThat(store.websocketFallbackCount()).isEqualTo(1L);
                assertThat(received).extracting(ExecutionLogEntry::message)
                        .containsExactly("a1-3", "a2-1", "a2-2");
            }
        }
    }

    @Test
    void detachesLateWebSocketAfterHandshakeTimeoutWithoutQueuePollutionOrSpin() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            // 让 WS 握手延迟 1.5s，超过 connectTimeout(200ms) + 1000ms = 1.2s，触发超时降级后延迟建连
            stub.wsHandshakeDelayMs.set(1500L);

            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .connectTimeout(Duration.ofMillis(200))
                    .websocketTailEnabled(true)
                    .tailPollInterval(Duration.ofMillis(80))
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config)) {
                try (AutoCloseable handle = store.tail("exec-ws-timeout", 1, 0L, entries -> {
                })) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (System.nanoTime() < deadline && store.websocketFallbackCount() < 1L) {
                        Thread.sleep(25);
                    }
                    assertThat(store.websocketFallbackCount()).isEqualTo(1L);

                    // 等待迟到握手完成（1.5s），确认不会引发高频 query_range 轮询风暴
                    Thread.sleep(500);
                    int before = stub.queryRangeRequestCount.get();
                    Thread.sleep(240);
                    int delta = stub.queryRangeRequestCount.get() - before;
                    assertThat(delta).isBetween(1, 6);
                }
                assertThat(store.activeTailCount()).isZero();
            }
        }
    }

    @Test
    void releasesWebSocketAndBackgroundThreadOnCancelAndHandlesVirtualThreadConcurrency() throws Exception {
        try (LocalLokiStubServer stub = new LocalLokiStubServer()) {
            LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                    .endpoint(stub.baseUrl())
                    .tailPollInterval(Duration.ofMillis(50))
                    .build();

            try (LokiJobLogStore store = new LokiJobLogStore(config)) {
                // 1. 取消活跃 WebSocket tail 订阅，验证 activeTailCount 立即归零无泄漏
                AutoCloseable handle = store.tail("exec-cancel", 1, 0L, entries -> {
                });
                assertThat(stub.wsConnectedLatch.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(store.activeTailCount()).isEqualTo(1);
                handle.close();
                handle.close();
                assertThat(store.activeTailCount()).isZero();

                // 2. 虚拟线程（或固定线程池）高并发写入与查询压力回归
                ExecutorService executor = newVirtualOrFixedExecutor(16);
                try {
                    int workers = 16;
                    CountDownLatch done = new CountDownLatch(workers);
                    AtomicReference<Throwable> err = new AtomicReference<>();
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < workers; i++) {
                        final int idx = i;
                        executor.submit(() -> {
                            try {
                                String execId = "vt-exec-" + (idx % 4);
                                store.appendBatch(List.of(
                                        new ExecutionLogEntry(execId, 1, idx + 1L, "default", LogLevel.INFO, now + idx, "vt-" + idx)
                                ));
                                store.query(execId, 1, 0L, 20);
                            } catch (Throwable ex) {
                                err.compareAndSet(null, ex);
                            } finally {
                                done.countDown();
                            }
                        });
                    }
                    assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(err.get()).isNull();
                } finally {
                    executor.shutdownNow();
                }
            }
        }
    }

    private static ExecutorService newVirtualOrFixedExecutor(int fallbackThreads) {
        try {
            return (ExecutorService) Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
        } catch (ReflectiveOperationException ignored) {
            return Executors.newFixedThreadPool(fallbackThreads);
        }
    }

    /**
     * 纯 JDK 17 实现的可控本地 Loki HTTP + RFC 6455 WebSocket 测试桩（零三方依赖）。
     */
    private static final class LocalLokiStubServer implements AutoCloseable {

        private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

        private final ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final CopyOnWriteArrayList<StoredEntry> storedEntries = new CopyOnWriteArrayList<>();

        private final AtomicInteger pushRequestCount = new AtomicInteger(0);
        private final AtomicInteger queryRangeRequestCount = new AtomicInteger(0);
        private final AtomicInteger remainingPushFailures = new AtomicInteger(0);
        private final AtomicInteger remainingQuery429Failures = new AtomicInteger(0);
        private final AtomicInteger forcePushStatus = new AtomicInteger(0);
        private final AtomicInteger rejectWebSocketStatus = new AtomicInteger(0);
        private final AtomicBoolean gzipQueryResponses = new AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicLong wsHandshakeDelayMs = new java.util.concurrent.atomic.AtomicLong(0L);

        private final Map<String, String> lastPushHeaders = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, String> lastWsHeaders = new java.util.concurrent.ConcurrentHashMap<>();
        private final AtomicReference<String> lastPushRawJson = new AtomicReference<>("");
        private final CountDownLatch wsConnectedLatch = new CountDownLatch(1);
        private final CopyOnWriteArrayList<Socket> wsSockets = new CopyOnWriteArrayList<>();

        private record StoredEntry(long tsNs, ExecutionLogEntry entry, String workerGroup) {
        }

        void injectRawEntry(long tsNs, ExecutionLogEntry entry, String workerGroup) {
            storedEntries.add(new StoredEntry(tsNs, entry, workerGroup));
        }

        private LocalLokiStubServer() throws IOException {
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            executor.submit(this::acceptLoop);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (running.get()) {
                try {
                    Socket socket = serverSocket.accept();
                    executor.submit(() -> handleConnection(socket));
                } catch (IOException ex) {
                    if (running.get()) {
                        return;
                    }
                }
            }
        }

        private void handleConnection(Socket socket) {
            boolean keepOpenForWs = false;
            try {
                BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();

                String requestLine = readAsciiLine(in);
                if (requestLine == null || requestLine.isBlank()) {
                    return;
                }
                String[] parts = requestLine.split(" ");
                String method = parts[0];
                String fullPath = parts.length > 1 ? parts[1] : "/";

                Map<String, String> headers = new LinkedHashMap<>();
                String line;
                while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                                line.substring(colon + 1).trim());
                    }
                }

                if (fullPath.startsWith("/loki/api/v1/tail")) {
                    keepOpenForWs = handleWebSocketHandshake(socket, headers, out);
                    return;
                }

                int contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                byte[] body = contentLength > 0 ? readExactBytes(in, contentLength) : new byte[0];

                if ("POST".equalsIgnoreCase(method) && fullPath.startsWith("/loki/api/v1/push")) {
                    handlePush(headers, body, out);
                } else if ("GET".equalsIgnoreCase(method) && fullPath.startsWith("/loki/api/v1/query_range")) {
                    handleQueryRange(fullPath, out);
                } else {
                    writeHttpResponse(out, 404, "text/plain", "not found");
                }
            } catch (Exception ignored) {
                // 测试关闭期间连接中断属正常现象
            } finally {
                if (!keepOpenForWs) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }

        private void handlePush(Map<String, String> headers, byte[] body, OutputStream out) throws IOException {
            pushRequestCount.incrementAndGet();
            lastPushHeaders.clear();
            lastPushHeaders.putAll(headers);

            int forced = forcePushStatus.get();
            if (forced > 0) {
                writeHttpResponse(out, forced, "text/plain", "forced error " + forced);
                return;
            }
            int rem = remainingPushFailures.getAndUpdate(v -> v > 0 ? v - 1 : 0);
            if (rem > 0) {
                int code = (rem % 2 == 0) ? 429 : 503;
                writeHttpResponse(out, code, "text/plain", "transient loki rate limit / unavailable");
                return;
            }

            byte[] plain = "gzip".equalsIgnoreCase(headers.get("content-encoding")) ? gunzip(body) : body;
            String json = new String(plain, StandardCharsets.UTF_8);
            lastPushRawJson.set(json);

            String parsedWorkerGroup = extractLabelValue(json, "worker_group");
            String effectiveGroup = parsedWorkerGroup != null ? parsedWorkerGroup : "default";
            LokiJsonCodec.ParsedLokiBatch parsed = LokiJsonCodec.parseTailMessage(json, null);
            for (ExecutionLogEntry entry : parsed.entries()) {
                long tsNs = entry.loggedAt() * 1_000_000L + Math.floorMod(entry.seq(), 1_000_000L);
                storedEntries.add(new StoredEntry(tsNs, entry, effectiveGroup));
            }
            writeHttpResponse(out, 204, "text/plain", "");
        }

        private void handleQueryRange(String fullPath, OutputStream out) throws IOException {
            queryRangeRequestCount.incrementAndGet();
            int rem429 = remainingQuery429Failures.getAndUpdate(v -> v > 0 ? v - 1 : 0);
            if (rem429 > 0) {
                writeHttpResponse(out, 429, "text/plain", "query rate limit exceeded");
                return;
            }
            Map<String, String> params = parseQueryParams(fullPath);
            String query = params.getOrDefault("query", "");
            long startNs = Long.parseLong(params.getOrDefault("start", "0"));
            long endNs = Long.parseLong(params.getOrDefault("end", String.valueOf(Long.MAX_VALUE)));
            int limit = Integer.parseInt(params.getOrDefault("limit", "5000"));

            String targetTenant = extractSelectorLabel(query, "tenant_id");
            String targetWorkerGroup = extractSelectorLabel(query, "worker_group");
            String targetExecId = extractFilterValue(query, "execution_id");
            String targetAttempt = extractFilterValue(query, "attempt");

            List<StoredEntry> matched = storedEntries.stream()
                    .filter(s -> s.tsNs() >= startNs && s.tsNs() <= endNs)
                    .filter(s -> targetTenant == null || targetTenant.equals(s.entry().tenantId()))
                    .filter(s -> targetWorkerGroup == null || targetWorkerGroup.equals(s.workerGroup()))
                    .filter(s -> targetExecId == null || targetExecId.equals(s.entry().executionId()))
                    .filter(s -> targetAttempt == null || targetAttempt.equals(Integer.toString(s.entry().attempt())))
                    .sorted(Comparator.comparingLong(StoredEntry::tsNs))
                    .limit(limit)
                    .toList();

            StringBuilder sb = new StringBuilder("{\"status\":\"success\",\"data\":{\"resultType\":\"streams\",\"result\":[");
            for (int i = 0; i < matched.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                StoredEntry s = matched.get(i);
                ExecutionLogEntry e = s.entry();
                sb.append("{\"stream\":{")
                        .append("\"service\":\"ateng-job\",")
                        .append("\"tenant_id\":\"").append(escapeJson(e.tenantId())).append("\",")
                        .append("\"worker_group\":\"").append(escapeJson(s.workerGroup())).append("\",")
                        .append("\"execution_id\":\"").append(escapeJson(e.executionId())).append("\",")
                        .append("\"attempt\":\"").append(e.attempt()).append("\",")
                        .append("\"seq\":\"").append(e.seq()).append("\",")
                        .append("\"level\":\"").append(e.level().name()).append("\",")
                        .append("\"logged_at_ms\":\"").append(e.loggedAt()).append("\"")
                        .append("},\"values\":[[\"")
                        .append(s.tsNs()).append("\",\"")
                        .append(escapeJson(e.message())).append("\"]]}");
            }
            sb.append("]}}");
            if (gzipQueryResponses.get()) {
                writeGzipHttpResponse(out, 200, "application/json", sb.toString());
            } else {
                writeHttpResponse(out, 200, "application/json", sb.toString());
            }
        }

        private boolean handleWebSocketHandshake(Socket socket, Map<String, String> headers, OutputStream out)
                throws Exception {
            lastWsHeaders.clear();
            lastWsHeaders.putAll(headers);
            long delay = wsHandshakeDelayMs.get();
            if (delay > 0L) {
                Thread.sleep(delay);
            }
            int reject = rejectWebSocketStatus.get();
            if (reject > 0) {
                writeHttpResponse(out, reject, "text/plain", "websocket rejected by proxy");
                return false;
            }
            String wsKey = headers.get("sec-websocket-key");
            if (wsKey == null) {
                writeHttpResponse(out, 400, "text/plain", "missing Sec-WebSocket-Key");
                return false;
            }
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            String accept = Base64.getEncoder().encodeToString(
                    sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.ISO_8859_1)));
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(response.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            wsSockets.add(socket);
            wsConnectedLatch.countDown();
            return true;
        }

        void dropAllWebSockets() {
            for (Socket socket : wsSockets) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            wsSockets.clear();
        }

        void sendWsText(String text, boolean splitIntoTwoFrames) throws IOException {
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            for (Socket socket : wsSockets) {
                if (socket.isClosed()) {
                    continue;
                }
                OutputStream out = socket.getOutputStream();
                if (splitIntoTwoFrames && payload.length > 4) {
                    int mid = payload.length / 2;
                    writeWsFrame(out, false, 0x1, payload, 0, mid);
                    writeWsFrame(out, true, 0x0, payload, mid, payload.length - mid);
                } else {
                    writeWsFrame(out, true, 0x1, payload, 0, payload.length);
                }
                out.flush();
            }
        }

        private static void writeWsFrame(OutputStream out, boolean fin, int opcode, byte[] data, int offset, int length)
                throws IOException {
            out.write((fin ? 0x80 : 0x00) | (opcode & 0x0F));
            if (length < 126) {
                out.write(length);
            } else if (length < 65536) {
                out.write(126);
                out.write((length >> 8) & 0xFF);
                out.write(length & 0xFF);
            } else {
                out.write(127);
                for (int shift = 56; shift >= 0; shift -= 8) {
                    out.write((int) (((long) length >> shift) & 0xFF));
                }
            }
            out.write(data, offset, length);
        }

        private static void writeGzipHttpResponse(OutputStream out, int status, String contentType, String body)
                throws IOException {
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            try (GZIPOutputStream gos = new GZIPOutputStream(compressed)) {
                gos.write(body.getBytes(StandardCharsets.UTF_8));
            }
            byte[] bodyBytes = compressed.toByteArray();
            String headers = "HTTP/1.1 " + status + " Status\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Encoding: gzip\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.write(bodyBytes);
            out.flush();
        }

        private static String extractSelectorLabel(String logQl, String key) {
            int braceEnd = logQl.indexOf('}');
            String selector = braceEnd > 0 ? logQl.substring(0, braceEnd) : logQl;
            String marker = key + "=\"";
            int idx = selector.indexOf(marker);
            if (idx < 0) {
                return null;
            }
            int start = idx + marker.length();
            int end = selector.indexOf('"', start);
            return end > start ? selector.substring(start, end) : null;
        }

        private static String extractLabelValue(String json, String key) {
            String marker = "\"" + key + "\":\"";
            int idx = json.indexOf(marker);
            if (idx < 0) {
                return null;
            }
            int start = idx + marker.length();
            int end = json.indexOf('"', start);
            return end > start ? json.substring(start, end) : null;
        }

        private static void writeHttpResponse(OutputStream out, int status, String contentType, String body)
                throws IOException {
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            String headers = "HTTP/1.1 " + status + " Status\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.write(bodyBytes);
            out.flush();
        }

        private static Map<String, String> parseQueryParams(String fullPath) {
            Map<String, String> params = new LinkedHashMap<>();
            int q = fullPath.indexOf('?');
            if (q < 0) {
                return params;
            }
            for (String pair : fullPath.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    params.put(
                            URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
            return params;
        }

        private static String extractFilterValue(String logQl, String key) {
            String marker = key + " = \"";
            int idx = logQl.indexOf(marker);
            if (idx < 0) {
                return null;
            }
            int start = idx + marker.length();
            int end = logQl.indexOf('"', start);
            return end > start ? logQl.substring(start, end) : null;
        }

        private static String escapeJson(String s) {
            if (s == null) {
                return "";
            }
            return s.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r");
        }

        private static String readAsciiLine(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int prev = -1;
            int ch;
            while ((ch = in.read()) != -1) {
                if (ch == '\n') {
                    byte[] bytes = baos.toByteArray();
                    int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                    return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
                }
                baos.write(ch);
                prev = ch;
            }
            return baos.size() == 0 ? null : baos.toString(StandardCharsets.ISO_8859_1);
        }

        private static byte[] readExactBytes(InputStream in, int length) throws IOException {
            byte[] data = new byte[length];
            int offset = 0;
            while (offset < length) {
                int n = in.read(data, offset, length - offset);
                if (n < 0) {
                    break;
                }
                offset += n;
            }
            return data;
        }

        private static byte[] gunzip(byte[] compressed) throws IOException {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                return gis.readAllBytes();
            }
        }

        @Override
        public void close() throws IOException {
            running.set(false);
            for (Socket ws : wsSockets) {
                try {
                    ws.close();
                } catch (IOException ignored) {
                }
            }
            serverSocket.close();
            executor.shutdownNow();
        }
    }
}
