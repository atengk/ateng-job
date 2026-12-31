package io.github.atengk.job.plugin.event.webhook;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.security.SsrfPolicy;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link WebhookExecutionEventSink} 基于本地可控 {@link HttpServer} 的端到端单元测试。
 *
 * <p>完整覆盖标准 JSON 载荷与自定义静态头、无签名/HMAC-SHA256 签名与自定义签名头、PUT 方法、
 * 事件类型白名单过滤、默认防 SSRF 拦截（回环 / RFC1918 / 云元数据 / 重定向跳）与显式白名单放行、
 * 307 跨域重定向剥离敏感头与 302 拒跟防丢载荷、5xx/429 指数退避重试与 4xx 快速失败、
 * 慢响应体超时护栏及慢下游队列打满非阻塞降级。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WebhookExecutionEventSinkTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startLocalServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopLocalServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void deliversJsonPayloadCustomHeadersAndValidHmacSignatureWhenAllowlisted() throws Exception {
        List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(1);
        server.createContext("/webhook", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Headers headers = exchange.getRequestHeaders();
            captured.add(new CapturedRequest(
                    exchange.getRequestMethod(),
                    headers.getFirst("Content-Type"),
                    headers.getFirst("X-Tenant-Route"),
                    headers.getFirst("Authorization"),
                    headers.getFirst(WebhookExecutionEventSink.EVENT_TYPE_HEADER),
                    headers.getFirst(WebhookExecutionEventSink.EXECUTION_ID_HEADER),
                    headers.getFirst(WebhookSignatureSigner.DEFAULT_SIGNATURE_HEADER),
                    body
            ));
            // 返回略大于 512 字节的正常 200 回执，验证 2xx 静默排空与 Keep-Alive 兼容
            byte[] okBody = "ok-".repeat(256).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, okBody.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(okBody);
            }
            received.countDown();
        });

        String signingSecret = "webhook-hmac-secret-test";
        WebhookEventConfig config = WebhookEventConfig.builder(baseUrl + "/webhook")
                .header("X-Tenant-Route", "ops-alert")
                .signingSecret(signingSecret)
                .ssrfPolicy(SsrfPolicy.builder().allowCidr("127.0.0.0/8").build())
                .build();

        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                "exec-wh-01",
                "tenant-ops",
                "billing-settle",
                "billing",
                "billingSettleHandler",
                3,
                1735459200100L,
                "连续失败 3 次触发告警",
                "DOWNSTREAM_503",
                "支付网关超时",
                3,
                4
        );

        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(config)) {
            sink.onEvent(event);
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
            awaitCondition(() -> sink.stats().deliveredCount() == 1L);

            assertThat(captured).hasSize(1);
            CapturedRequest req = captured.get(0);
            assertThat(req.method()).isEqualTo("POST");
            assertThat(req.contentType()).contains("application/json");
            assertThat(req.customHeader()).isEqualTo("ops-alert");
            assertThat(req.eventHeader()).isEqualTo("ALERT_TRIGGERED");
            assertThat(req.executionIdHeader()).isEqualTo("exec-wh-01");
            assertThat(WebhookSignatureSigner.verify(req.body(), signingSecret, req.signatureHeader())).isTrue();

            ExecutionEvent decoded = jsonCodec.fromJson(new String(req.body(), StandardCharsets.UTF_8), ExecutionEvent.class);
            assertThat(decoded).isEqualTo(event);
        }
    }

    @Test
    void supportsUnsignedDeliveryPutMethodAndCustomSignatureHeader() throws Exception {
        List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
        CountDownLatch twoReceived = new CountDownLatch(2);
        server.createContext("/unsigned", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Headers headers = exchange.getRequestHeaders();
            captured.add(new CapturedRequest(
                    exchange.getRequestMethod(),
                    headers.getFirst("Content-Type"),
                    null,
                    null,
                    headers.getFirst(WebhookExecutionEventSink.EVENT_TYPE_HEADER),
                    headers.getFirst(WebhookExecutionEventSink.EXECUTION_ID_HEADER),
                    headers.getFirst(WebhookSignatureSigner.DEFAULT_SIGNATURE_HEADER),
                    body
            ));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            twoReceived.countDown();
        });
        server.createContext("/put-custom-sig", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Headers headers = exchange.getRequestHeaders();
            captured.add(new CapturedRequest(
                    exchange.getRequestMethod(),
                    headers.getFirst("Content-Type"),
                    null,
                    null,
                    headers.getFirst(WebhookExecutionEventSink.EVENT_TYPE_HEADER),
                    headers.getFirst(WebhookExecutionEventSink.EXECUTION_ID_HEADER),
                    headers.getFirst("X-Custom-Hmac"),
                    body
            ));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            twoReceived.countDown();
        });

        SsrfPolicy localAllow = SsrfPolicy.builder().allowHost("127.0.0.1").build();
        try (WebhookExecutionEventSink unsignedSink = new WebhookExecutionEventSink(
                WebhookEventConfig.builder(baseUrl + "/unsigned").ssrfPolicy(localAllow).build());
             WebhookExecutionEventSink putSink = new WebhookExecutionEventSink(
                     WebhookEventConfig.builder(baseUrl + "/put-custom-sig")
                             .method("PUT")
                             .signingSecret("custom-put-secret")
                             .signatureHeader("X-Custom-Hmac")
                             .ssrfPolicy(localAllow)
                             .build())) {
            unsignedSink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "unsigned-1"));
            putSink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "put-1"));

            assertThat(twoReceived.await(5, TimeUnit.SECONDS)).isTrue();
            CapturedRequest unsignedReq = captured.stream()
                    .filter(r -> "unsigned-1".equals(r.executionIdHeader())).findFirst().orElseThrow();
            assertThat(unsignedReq.signatureHeader()).isNull();

            CapturedRequest putReq = captured.stream()
                    .filter(r -> "put-1".equals(r.executionIdHeader())).findFirst().orElseThrow();
            assertThat(putReq.method()).isEqualTo("PUT");
            assertThat(WebhookSignatureSigner.verify(putReq.body(), "custom-put-secret", putReq.signatureHeader())).isTrue();
        }
    }

    @Test
    void filtersEventsOutsideConfiguredAllowlist() throws Exception {
        AtomicInteger hits = new AtomicInteger(0);
        CountDownLatch alertReceived = new CountDownLatch(1);
        server.createContext("/alerts", exchange -> {
            exchange.getRequestBody().readAllBytes();
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            alertReceived.countDown();
        });

        WebhookEventConfig config = WebhookEventConfig.builder(baseUrl + "/alerts")
                .ssrfPolicy(SsrfPolicy.builder().allowHost("127.0.0.1").build())
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .includedEvents(AsyncEventDispatchConfig.ALERT_ONLY_EVENTS)
                        .build())
                .build();

        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(config)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_STARTED, "e-1"));
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "e-2"));
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_RECOVERED, "e-3"));

            assertThat(alertReceived.await(5, TimeUnit.SECONDS)).isTrue();
            awaitCondition(() -> sink.stats().deliveredCount() == 1L);
            assertThat(hits.get()).isEqualTo(1);
            assertThat(sink.stats().droppedFilteredCount()).isEqualTo(2L);
        }
    }

    @Test
    void blocksLoopbackPrivateAndCloudMetadataAndValidates307RedirectsAndStripsCrossOriginSecrets() throws Exception {
        AtomicInteger serverHits = new AtomicInteger(0);
        server.createContext("/blocked", exchange -> {
            serverHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        // 1. 默认严格策略阻断 127.0.0.1
        WebhookEventConfig loopbackConfig = WebhookEventConfig.builder(baseUrl + "/blocked")
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .maxRetries(3)
                        .retryInitialBackoff(Duration.ofSeconds(1))
                        .errorLogInterval(Duration.ZERO)
                        .build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(loopbackConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "ssrf-loopback"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(sink.stats().retryCount()).isZero();
            assertThat(serverHits.get()).isZero();
        }

        // 2. 默认严格策略阻断 RFC 1918 私网地址 10.0.0.8
        DnsResolver privateDns = host -> List.of(InetAddress.getByName("10.0.0.8"));
        WebhookEventConfig privateConfig = WebhookEventConfig.builder("http://private.internal.example/event")
                .dnsResolver(privateDns)
                .dispatchConfig(AsyncEventDispatchConfig.builder().maxRetries(2).errorLogInterval(Duration.ZERO).build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(privateConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "ssrf-rfc1918"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(sink.stats().retryCount()).isZero();
        }

        // 3. 即使显式放行宽泛 169.254.0.0/16，云厂商元数据 169.254.169.254 仍默认硬拦截
        DnsResolver metadataDns = host -> List.of(InetAddress.getByName("169.254.169.254"));
        WebhookEventConfig metadataConfig = WebhookEventConfig.builder("http://hooks.internal.example/event")
                .ssrfPolicy(SsrfPolicy.builder().allowCidr("169.254.0.0/16").build())
                .dnsResolver(metadataDns)
                .dispatchConfig(AsyncEventDispatchConfig.builder().maxRetries(2).errorLogInterval(Duration.ZERO).build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(metadataConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "ssrf-imds"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(sink.stats().retryCount()).isZero();
        }

        // 4. 302 重定向即使开启 maxRedirects 仍快速拒绝（防止 POST->GET 静默丢弃 JSON 事件体）
        server.createContext("/redirect-302", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", baseUrl + "/blocked");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        WebhookEventConfig redirect302Config = WebhookEventConfig.builder(baseUrl + "/redirect-302")
                .maxRedirects(2)
                .ssrfPolicy(SsrfPolicy.builder().allowCidr("127.0.0.0/8").build())
                .dispatchConfig(AsyncEventDispatchConfig.builder().maxRetries(2).errorLogInterval(Duration.ZERO).build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(redirect302Config)) {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "reject-302"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(sink.stats().retryCount()).isZero();
            assertThat(serverHits.get()).isZero();
        }

        // 5. 307 重定向至云元数据会在第二跳建连前被防 SSRF 护栏硬阻断
        server.createContext("/redirect-307-imds", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });
        WebhookEventConfig redirectImdsConfig = WebhookEventConfig.builder(baseUrl + "/redirect-307-imds")
                .maxRedirects(2)
                .ssrfPolicy(SsrfPolicy.builder().allowCidr("127.0.0.0/8").build())
                .dispatchConfig(AsyncEventDispatchConfig.builder().maxRetries(2).errorLogInterval(Duration.ZERO).build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(redirectImdsConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.ALERT_TRIGGERED, "ssrf-307-imds"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(sink.stats().retryCount()).isZero();
        }

        // 6. 307 跨域重定向保留 POST 与 JSON 载荷，同时自动剥离 Authorization 与签名头防凭据外泄
        HttpServer secondServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<CapturedRequest> crossOriginCaptured = new CopyOnWriteArrayList<>();
        CountDownLatch crossOriginHit = new CountDownLatch(1);
        secondServer.createContext("/target", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Headers h = exchange.getRequestHeaders();
            crossOriginCaptured.add(new CapturedRequest(
                    exchange.getRequestMethod(),
                    h.getFirst("Content-Type"),
                    h.getFirst("X-Non-Sensitive"),
                    h.getFirst("Authorization"),
                    h.getFirst(WebhookExecutionEventSink.EVENT_TYPE_HEADER),
                    h.getFirst(WebhookExecutionEventSink.EXECUTION_ID_HEADER),
                    h.getFirst(WebhookSignatureSigner.DEFAULT_SIGNATURE_HEADER),
                    body
            ));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            crossOriginHit.countDown();
        });
        secondServer.start();
        try {
            String targetUrl = "http://127.0.0.1:" + secondServer.getAddress().getPort() + "/target";
            server.createContext("/redirect-307-cross", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Location", targetUrl);
                exchange.sendResponseHeaders(307, -1);
                exchange.close();
            });
            WebhookEventConfig crossConfig = WebhookEventConfig.builder(baseUrl + "/redirect-307-cross")
                    .header("Authorization", "Bearer SECRET_SHOULD_BE_STRIPPED")
                    .header("X-Non-Sensitive", "keep-me")
                    .signingSecret("redirect-secret")
                    .maxRedirects(1)
                    .ssrfPolicy(SsrfPolicy.builder().allowCidr("127.0.0.0/8").build())
                    .build();
            try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(crossConfig)) {
                sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_SUCCEEDED, "cross-307"));
                assertThat(crossOriginHit.await(5, TimeUnit.SECONDS)).isTrue();
                awaitCondition(() -> sink.stats().deliveredCount() == 1L);

                CapturedRequest req = crossOriginCaptured.get(0);
                assertThat(req.method()).isEqualTo("POST");
                assertThat(req.customHeader()).isEqualTo("keep-me");
                assertThat(req.authorizationHeader()).isNull();
                assertThat(req.signatureHeader()).isNull();
                assertThat(new String(req.body(), StandardCharsets.UTF_8)).contains("\"executionId\":\"cross-307\"");
            }
        } finally {
            secondServer.stop(0);
        }
    }

    @Test
    void retriesOn5xxAnd429FailsFastOn400AndDegradesWithoutBlockingOnSlowDownstream() throws Exception {
        AtomicInteger flakyCalls = new AtomicInteger(0);
        server.createContext("/flaky", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int count = flakyCalls.incrementAndGet();
            int status = count == 1 ? 429 : (count == 2 ? 503 : 200);
            byte[] resp = ("status-" + status).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        AtomicInteger badRequestCalls = new AtomicInteger(0);
        server.createContext("/bad", exchange -> {
            exchange.getRequestBody().readAllBytes();
            badRequestCalls.incrementAndGet();
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch slowRelease = new CountDownLatch(1);
        server.createContext("/slow-body", exchange -> {
            exchange.getRequestBody().readAllBytes();
            slowEntered.countDown();
            // 先发送响应头再故意挂住响应体，验证有界 BodySubscriber 受 requestTimeout 管控不永久挂死
            exchange.sendResponseHeaders(200, 1024);
            try {
                slowRelease.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });

        SsrfPolicy localAllow = SsrfPolicy.builder().allowCidr("127.0.0.0/8").build();

        WebhookEventConfig flakyConfig = WebhookEventConfig.builder(baseUrl + "/flaky")
                .ssrfPolicy(localAllow)
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .maxRetries(3)
                        .retryInitialBackoff(Duration.ofMillis(20))
                        .retryMaxBackoff(Duration.ofMillis(100))
                        .build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(flakyConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "flaky-1"));
            awaitCondition(() -> sink.stats().deliveredCount() == 1L);
            assertThat(flakyCalls.get()).isEqualTo(3);
            assertThat(sink.stats().retryCount()).isEqualTo(2L);
        }

        WebhookEventConfig badConfig = WebhookEventConfig.builder(baseUrl + "/bad")
                .ssrfPolicy(localAllow)
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .maxRetries(3)
                        .retryInitialBackoff(Duration.ofMillis(20))
                        .errorLogInterval(Duration.ZERO)
                        .build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(badConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "bad-1"));
            awaitCondition(() -> sink.stats().failedCount() == 1L);
            assertThat(badRequestCalls.get()).isEqualTo(1);
            assertThat(sink.stats().retryCount()).isZero();
        }

        // 慢下游队列打满非阻塞降级 + 慢响应体超时退出
        WebhookEventConfig slowConfig = WebhookEventConfig.builder(baseUrl + "/slow-body")
                .requestTimeout(Duration.ofMillis(250))
                .ssrfPolicy(localAllow)
                .dispatchConfig(AsyncEventDispatchConfig.builder()
                        .queueCapacity(2)
                        .maxRetries(0)
                        .shutdownTimeout(Duration.ofMillis(500))
                        .errorLogInterval(Duration.ofSeconds(10))
                        .build())
                .build();
        try (WebhookExecutionEventSink sink = new WebhookExecutionEventSink(slowConfig)) {
            sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "slow-0"));
            assertThat(slowEntered.await(5, TimeUnit.SECONDS)).isTrue();

            long startNanos = System.nanoTime();
            for (int i = 1; i <= 50; i++) {
                sink.onEvent(sampleEvent(ExecutionEventType.EXECUTION_FAILED, "slow-" + i));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertThat(elapsedMs).isLessThan(300L);
            assertThat(sink.stats().droppedQueueFullCount()).isGreaterThanOrEqualTo(45L);
            // 慢响应体触发 requestTimeout(250ms) 快速超时记入失败，绝不挂等到服务端 5s 关闭连接
            long timeoutWaitStart = System.nanoTime();
            awaitCondition(() -> sink.stats().failedCount() >= 1L);
            long timeoutWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timeoutWaitStart);
            assertThat(timeoutWaitMs).isLessThan(3_000L);
        } finally {
            slowRelease.countDown();
        }
    }

    private static ExecutionEvent sampleEvent(ExecutionEventType type, String executionId) {
        return new ExecutionEvent(
                type, executionId, "default", "order-sync", "default", "orderSyncHandler",
                1, 1735459200000L, "summary", null, null
        );
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(15L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private record CapturedRequest(
            String method,
            String contentType,
            String customHeader,
            String authorizationHeader,
            String eventHeader,
            String executionIdHeader,
            String signatureHeader,
            byte[] body
    ) {
    }
}
