package io.github.atengk.job.transport.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.ShardDispatchItem;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.transport.http.protocol.AppendLogsPayload;
import io.github.atengk.job.transport.http.protocol.AppendLogsResponse;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionResponse;
import io.github.atengk.job.transport.http.protocol.DispatchShardsPayload;
import io.github.atengk.job.transport.http.protocol.DispatchShardsResponse;
import io.github.atengk.job.transport.http.protocol.GetShardSummaryResponse;
import io.github.atengk.job.transport.http.protocol.QueryShardResultsResponse;
import io.github.atengk.job.transport.http.protocol.RetryExecutionResponse;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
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
 * 接缝 1 {@link HttpPullTransport} 客户端行为测试（对接本地 JDK {@link HttpServer}）：
 * 覆盖 HMAC 签名与 gzip 日志压缩、5xx 退避重试保留相同 {@code Idempotency-Key} 但更新 Nonce、
 * 4xx 不重试、双 Hub 故障切流与长轮询中断即退。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class HttpPullTransportTest {

    private final DefaultJobJsonCodec codec = new DefaultJobJsonCodec();

    @Test
    void retriesCompleteAndRetryOn5xxWithSameIdempotencyKeyAndFreshNonceAndGzipsLogs() throws Exception {
        String secret = "YOUR_TRANSPORT_UNIT_SECRET_123456";
        AtomicInteger completeAttempts = new AtomicInteger(0);
        CopyOnWriteArrayList<String> completeIdemKeys = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<String> completeNonces = new CopyOnWriteArrayList<>();
        AtomicReference<String> logsEncoding = new AtomicReference<>();
        AtomicReference<AppendLogsPayload> decodedLogs = new AtomicReference<>();
        AtomicInteger retryAttempts = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WorkerProtocolPaths.COMPLETE, exchange -> {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            assertValidHmac(exchange, WorkerProtocolPaths.COMPLETE, rawBody, secret);
            completeIdemKeys.add(exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.IDEMPOTENCY_KEY));
            completeNonces.add(exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.NONCE));
            if (completeAttempts.incrementAndGet() < 3) {
                writeJson(exchange, 503, "{\"status\":503,\"code\":\"TEMP\",\"message\":\"busy\"}");
                return;
            }
            writeJson(exchange, 200, codec.toJson(new CompleteExecutionResponse(true, false, List.of(), 1_767_000_000_000L)));
        });
        server.createContext(WorkerProtocolPaths.RETRY, exchange -> {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            assertValidHmac(exchange, WorkerProtocolPaths.RETRY, rawBody, secret);
            if (retryAttempts.incrementAndGet() == 1) {
                writeJson(exchange, 502, "{\"status\":502,\"code\":\"GATEWAY\",\"message\":\"bad gateway\"}");
                return;
            }
            writeJson(exchange, 200, codec.toJson(new RetryExecutionResponse(true, false, 1_767_000_001_000L)));
        });
        server.createContext(WorkerProtocolPaths.LOGS, exchange -> {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            // 签名必须校验的是 gzip 压缩后的网络层原始字节
            assertValidHmac(exchange, WorkerProtocolPaths.LOGS, rawBody, secret);
            String encoding = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.CONTENT_ENCODING);
            logsEncoding.set(encoding);
            byte[] jsonBytes;
            if (WorkerAuthHeaders.GZIP_ENCODING.equalsIgnoreCase(encoding)) {
                try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(rawBody))) {
                    jsonBytes = gzip.readAllBytes();
                }
            } else {
                jsonBytes = rawBody;
            }
            decodedLogs.set(codec.fromJson(new String(jsonBytes, StandardCharsets.UTF_8), AppendLogsPayload.class));
            writeJson(exchange, 200, codec.toJson(new AppendLogsResponse(decodedLogs.get().entries().size())));
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpPullTransportConfig config = HttpPullTransportConfig.builder(url)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256(secret))
                    .maxRetries(3)
                    .retryInitialBackoff(Duration.ofMillis(10))
                    .retryMaxBackoff(Duration.ofMillis(40))
                    .gzipLogsEnabled(true)
                    .gzipMinBytes(64)
                    .build();

            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                // 1. complete 遇 2 次 503 自动退避重试，第 3 次成功；同 Idempotency-Key + 每次新 Nonce
                CompleteResult result = transport.completeWithEvents(new ExecutionCompletion(
                        "exec-1", "worker-1", 1, JobExecutionStatus.SUCCEEDED, 100L, "done", null, null, null));
                assertThat(result.settled()).isTrue();
                assertThat(completeAttempts.get()).isEqualTo(3);
                assertThat(completeIdemKeys).hasSize(3).allMatch(k -> k.equals(completeIdemKeys.get(0)));
                assertThat(completeNonces).doesNotHaveDuplicates();

                // 2. retry 遇 502 自动重试成功
                boolean retried = transport.retry(new ExecutionRetryRequest(
                        "exec-2", "worker-1", 1, 6_000L, 1_000L, "TEMP", "retry", null));
                assertThat(retried).isTrue();
                assertThat(retryAttempts.get()).isEqualTo(2);

                // 3. 大批量日志自动启用 gzip 压缩且 HMAC 验签通过
                String longLine = "remote-log-payload-".repeat(20);
                transport.appendLogs(List.of(
                        new ExecutionLogEntry("exec-1", 1, 1L, "default", LogLevel.INFO, 123L, longLine),
                        new ExecutionLogEntry("exec-1", 1, 2L, "default", LogLevel.WARN, 124L, longLine)
                ));
                assertThat(logsEncoding.get()).isEqualTo("gzip");
                assertThat(decodedLogs.get().entries()).hasSize(2);
                assertThat(decodedLogs.get().entries().get(0).message()).isEqualTo(longLine);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dispatchesShardsWithGzipHmacAndIdempotencyAndStreamsResultsAndSummary() throws Exception {
        String secret = "YOUR_SHARDING_HTTP_SECRET_123456";
        AtomicInteger dispatchAttempts = new AtomicInteger(0);
        CopyOnWriteArrayList<String> dispatchIdemKeys = new CopyOnWriteArrayList<>();
        AtomicReference<String> dispatchEncoding = new AtomicReference<>();
        AtomicReference<DispatchShardsPayload> decodedDispatch = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WorkerProtocolPaths.SHARDS_DISPATCH, exchange -> {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            assertValidHmac(exchange, WorkerProtocolPaths.SHARDS_DISPATCH, rawBody, secret);
            dispatchIdemKeys.add(exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.IDEMPOTENCY_KEY));
            String encoding = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.CONTENT_ENCODING);
            dispatchEncoding.set(encoding);
            byte[] jsonBytes;
            if (WorkerAuthHeaders.GZIP_ENCODING.equalsIgnoreCase(encoding)) {
                try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(rawBody))) {
                    jsonBytes = gzip.readAllBytes();
                }
            } else {
                jsonBytes = rawBody;
            }
            decodedDispatch.set(codec.fromJson(new String(jsonBytes, StandardCharsets.UTF_8), DispatchShardsPayload.class));
            if (dispatchAttempts.incrementAndGet() == 1) {
                writeJson(exchange, 503, "{\"status\":503,\"code\":\"TEMP\",\"message\":\"busy\"}");
                return;
            }
            writeJson(exchange, 200, codec.toJson(new DispatchShardsResponse(true, 2, 0, 1_767_000_010_000L)));
        });
        server.createContext(WorkerProtocolPaths.SHARDS_RESULTS, exchange -> {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            assertValidHmac(exchange, WorkerProtocolPaths.SHARDS_RESULTS, rawBody, secret);
            writeJson(exchange, 200, codec.toJson(new QueryShardResultsResponse(
                    List.of(
                            new ShardResultItem("s-0", 0, JobExecutionStatus.SUCCEEDED, "ok0", "{\"v\":1}", null, null),
                            new ShardResultItem("s-1", 1, JobExecutionStatus.SUCCEEDED, "ok1", "{\"v\":2}", null, null)
                    ),
                    1, false, 1_767_000_011_000L)));
        });
        server.createContext(WorkerProtocolPaths.SHARDS_SUMMARY, exchange -> {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            assertValidHmac(exchange, WorkerProtocolPaths.SHARDS_SUMMARY, rawBody, secret);
            writeJson(exchange, 200, codec.toJson(new GetShardSummaryResponse(
                    new ShardSummaryStats(2, 0, 0, 2, 0, 0, 0), 1_767_000_012_000L)));
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpPullTransportConfig config = HttpPullTransportConfig.builder(url)
                    .defaultWorkerGroup("etl")
                    .authConfig(WorkerAuthConfig.hmacSha256(secret))
                    .maxRetries(2)
                    .retryInitialBackoff(Duration.ofMillis(10))
                    .gzipLogsEnabled(true)
                    .gzipMinBytes(64)
                    .build();
            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                ShardDispatchResult dispatchResult = transport.dispatchShards(new ShardDispatchRequest(
                        "parent-1", "map-1", "worker-1", 1, 2,
                        List.of(
                                new ShardDispatchItem(0, "{\"payload\":\"" + "x".repeat(80) + "\"}"),
                                new ShardDispatchItem(1, "{\"payload\":\"" + "y".repeat(80) + "\"}")
                        ),
                        1_000L));
                assertThat(dispatchResult.accepted()).isTrue();
                assertThat(dispatchResult.insertedCount()).isEqualTo(2);
                assertThat(dispatchAttempts.get()).isEqualTo(2);
                assertThat(dispatchIdemKeys).hasSize(2).allMatch(k -> k.equals(dispatchIdemKeys.get(0)));
                assertThat(dispatchEncoding.get()).isEqualTo("gzip");
                assertThat(decodedDispatch.get().items()).hasSize(2);

                ShardResultPage page = transport.queryShardResults("parent-1", -1, 200);
                assertThat(page.items()).hasSize(2);
                assertThat(page.nextAfterShardIndex()).isEqualTo(1);
                assertThat(page.hasMore()).isFalse();

                ShardSummaryStats summary = transport.getShardSummary("parent-1");
                assertThat(summary.total()).isEqualTo(2);
                assertThat(summary.succeeded()).isEqualTo(2);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsOverAcrossHubsAndDoesNotRetry4xxAndStopsPromptlyOnInterrupt() throws Exception {
        HttpServer downServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int closedPort = downServer.getAddress().getPort();
        downServer.stop(0);

        AtomicInteger healthyClaimCalls = new AtomicInteger(0);
        AtomicInteger forbiddenCalls = new AtomicInteger(0);
        CountDownLatch inLongPoll = new CountDownLatch(1);
        CountDownLatch releaseLongPoll = new CountDownLatch(1);

        HttpServer healthyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        healthyServer.setExecutor(Executors.newCachedThreadPool());
        healthyServer.createContext(WorkerProtocolPaths.CLAIM, exchange -> {
            int call = healthyClaimCalls.incrementAndGet();
            if (call == 1) {
                ClaimedExecution item = new ClaimedExecution(
                        "exec-failover", "default", "def-1", "job-a", "orders", "job-a",
                        1, "worker-1", 2_000L, null, 0L, 0, 5_000L, 0, null, 1_000L, 1_000L);
                writeJson(exchange, 200, codec.toJson(new ClaimBatchResponse(List.of(item), 1_000L)));
                return;
            }
            inLongPoll.countDown();
            try {
                releaseLongPoll.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            writeJson(exchange, 200, codec.toJson(ClaimBatchResponse.empty(1_000L)));
        });
        healthyServer.createContext(WorkerProtocolPaths.COMPLETE, exchange -> {
            forbiddenCalls.incrementAndGet();
            writeJson(exchange, 403,
                    "{\"status\":403,\"code\":\"WORKER_GROUP_FORBIDDEN\",\"message\":\"forbidden\",\"path\":\"/internal/worker/complete\"}");
        });
        healthyServer.start();
        try {
            String multiUrls = "http://127.0.0.1:" + closedPort + ",http://127.0.0.1:" + healthyServer.getAddress().getPort();
            HttpPullTransportConfig config = HttpPullTransportConfig.builder(multiUrls)
                    .defaultWorkerGroup("orders")
                    .connectTimeout(Duration.ofSeconds(2))
                    .requestTimeout(Duration.ofSeconds(5))
                    .maxRetries(3)
                    .retryInitialBackoff(Duration.ofMillis(10))
                    .circuitBreakerFailureThreshold(1)
                    .circuitBreakerOpenDuration(Duration.ofSeconds(30))
                    .build();

            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                // 1. 首选 Hub 不可达时自动切流至健康 Hub 成功认领
                List<ClaimedExecution> claimed = transport.claimBatch(
                        "worker-1", "orders", List.of("job-a"), 1_000L, 61_000L, 4, 2_000L);
                assertThat(claimed).extracting(ClaimedExecution::id).containsExactly("exec-failover");

                // 2. 403 越权拒绝立即抛错且绝不重试
                assertThatThrownBy(() -> transport.complete(new ExecutionCompletion(
                        "exec-other", "worker-1", 1, JobExecutionStatus.SUCCEEDED, 2_000L, null, null, null, null)))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(403);
                            assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                        });
                assertThat(forbiddenCalls.get()).isEqualTo(1);

                // 3. 长轮询阻塞时响应线程中断立刻退出并保留中断标志，不阻塞停机
                AtomicBoolean interruptedAfterExit = new AtomicBoolean(false);
                Thread pullThread = new Thread(() -> {
                    List<ClaimedExecution> result = transport.claimBatch(
                            "worker-1", "orders", List.of("job-a"), 1_000L, 61_000L, 4, 15_000L);
                    assertThat(result).isEmpty();
                    interruptedAfterExit.set(Thread.currentThread().isInterrupted());
                });
                pullThread.start();
                assertThat(inLongPoll.await(5, TimeUnit.SECONDS)).isTrue();
                long startNanos = System.nanoTime();
                pullThread.interrupt();
                pullThread.join(3_000L);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertThat(pullThread.isAlive()).isFalse();
                assertThat(interruptedAfterExit.get()).isTrue();
                assertThat(elapsedMs).isLessThan(2_000L);
            }
        } finally {
            releaseLongPoll.countDown();
            healthyServer.stop(0);
        }
    }

    @Test
    void dispatchShardsTranslatesServerShardLimitExceededIntoNonRetryableJobException() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WorkerProtocolPaths.SHARDS_DISPATCH, exchange -> writeJson(
                exchange, 400,
                "{\"code\":\"SHARD_LIMIT_EXCEEDED\",\"message\":\"分片总数超出服务端护栏上限\"}"));
        server.start();
        try {
            HttpPullTransportConfig config = HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + server.getAddress().getPort())
                    .defaultWorkerGroup("etl")
                    .authConfig(WorkerAuthConfig.none())
                    .requestTimeout(Duration.ofSeconds(3))
                    .build();
            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                assertThatThrownBy(() -> transport.dispatchShards(new ShardDispatchRequest(
                        "parent-limit", "map-limit", "worker-1", 1, 20_000,
                        List.of(new ShardDispatchItem(0, "{\"id\":0}")), 1_000L)))
                        .isInstanceOf(NonRetryableJobException.class)
                        .satisfies(ex -> assertThat(((NonRetryableJobException) ex).getErrorCode())
                                .isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED));
            }
        } finally {
            server.stop(0);
        }
    }

    private static void assertValidHmac(HttpExchange exchange, String path, byte[] rawBody, String secret) {
        long ts = Long.parseLong(exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.TIMESTAMP));
        String nonce = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.NONCE);
        String group = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.WORKER_GROUP);
        String sig = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.SIGNATURE);
        assertThat(WorkerHmacSigner.verify(secret, exchange.getRequestMethod(), path, ts, nonce, group, rawBody, sig))
                .as("HMAC 签名必须通过校验")
                .isTrue();
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
