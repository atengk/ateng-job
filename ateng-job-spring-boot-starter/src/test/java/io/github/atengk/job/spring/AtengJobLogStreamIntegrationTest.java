package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.admin.sse.ExecutionLogStreamService;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.spring.autoconfigure.AtengJobProperties;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 真实 Spring Boot 3.5 WebMVC 日志游标分页与原生鉴权 SSE 实时流集成测试。
 *
 * <p>覆盖 {@code ateng-job:log:read} 鉴权、{@link TenantScope} 与 {@code allowedWorkerGroups} 隔离、
 * 实时追尾、跨 {@code attempt} 连续推送、心跳接收、{@code Last-Event-ID} 断点续传、
 * 终态 {@code end} 自动收口、超限截断标记与客户端主动断连即时资源释放。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
class AtengJobLogStreamIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    record SseEvent(String id, String event, String data) {
    }

    /**
     * 可观测 {@link JobLogStore} 包装器，精确追踪 {@code tail} 订阅开启与关闭数量。
     */
    static final class TrackingJobLogStore implements JobLogStore {

        private final JobLogStore delegate;
        private final AtomicInteger openTailCount = new AtomicInteger(0);
        private final AtomicInteger activeTailCount = new AtomicInteger(0);

        TrackingJobLogStore(JobLogStore delegate) {
            this.delegate = delegate;
        }

        int openTailCount() {
            return openTailCount.get();
        }

        int activeTailCount() {
            return activeTailCount.get();
        }

        @Override
        public void appendBatch(List<ExecutionLogEntry> entries) {
            delegate.appendBatch(entries);
        }

        @Override
        public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
            return delegate.query(executionId, attempt, afterSeq, limit);
        }

        @Override
        public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
            openTailCount.incrementAndGet();
            activeTailCount.incrementAndGet();
            AutoCloseable sub = delegate.tail(executionId, lastAttempt, lastSeq, listener);
            AtomicBoolean closed = new AtomicBoolean(false);
            return () -> {
                if (closed.compareAndSet(false, true)) {
                    activeTailCount.decrementAndGet();
                    sub.close();
                }
            };
        }
    }

    @SpringBootApplication
    static class LogStreamHostApp {

        @Bean
        TrackingJobLogStore trackingJobLogStore(ConnectionProvider connectionProvider,
                                                SqlDialect sqlDialect,
                                                AtengJobProperties properties) {
            Duration pollInterval = properties.getLog().getTailPollInterval() != null
                    ? properties.getLog().getTailPollInterval()
                    : JdbcJobLogStore.DEFAULT_TAIL_POLL_INTERVAL;
            JdbcJobLogStore delegate = JdbcJobLogStore.builder(connectionProvider)
                    .dialect(sqlDialect)
                    .maxLinesPerExecution(properties.getLog().getMaxLinesPerExecution())
                    .tailPollInterval(pollInterval)
                    .build();
            return new TrackingJobLogStore(delegate);
        }

        @Bean
        StreamJobs streamJobs() {
            return new StreamJobs();
        }

        @Bean
        AtengJobAuthProvider customAuthProvider() {
            return request -> {
                String auth = request.getHeader("Authorization");
                if (auth == null || !auth.startsWith("Bearer ")) {
                    return Optional.empty();
                }
                String token = auth.substring("Bearer ".length()).trim();
                return switch (token) {
                    case "token-super" -> Optional.of(new JobPrincipal(
                            "super-1", "平台超管", JobPermission.all(), Set.of()));
                    case "token-reader-only" -> Optional.of(new JobPrincipal(
                            "reader-1", "仅基础只读", Set.of(JobPermission.READ), Set.of()));
                    case "token-log-reader" -> Optional.of(new JobPrincipal(
                            "log-reader", "日志只读",
                            Set.of(JobPermission.READ, JobPermission.LOG_READ), Set.of()));
                    case "token-orders-log" -> Optional.of(new JobPrincipal(
                            "orders-log", "订单日志运维",
                            Set.of(JobPermission.READ, JobPermission.LOG_READ, JobPermission.EXECUTION_TRIGGER),
                            Set.of("orders")));
                    default -> Optional.empty();
                };
            };
        }

        @Bean
        TenantScopeResolver customTenantResolver() {
            return new TenantScopeResolver() {
                @Override
                public TenantScope resolve(HttpServletRequest request, JobPrincipal principal) {
                    return TenantScope.of("tenant-a");
                }

                @Override
                public Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
                    return Set.of("tenant-a", "tenant-b");
                }
            };
        }
    }

    static class StreamJobs {

        volatile CountDownLatch attempt1Release = new CountDownLatch(1);
        volatile CountDownLatch blockingRelease = new CountDownLatch(1);
        volatile CountDownLatch silentRelease = new CountDownLatch(1);
        volatile CountDownLatch midStreamRelease = new CountDownLatch(1);

        @AtengJob(
                name = "stream-retry-job",
                tenantId = "tenant-a",
                workerGroup = "orders",
                maxRetries = 1,
                retryBackoffMs = 50,
                description = "跨 attempt 重试实时日志任务"
        )
        public JobResult retryStream(JobContext ctx) throws InterruptedException {
            if (ctx.attempt() == 1) {
                ctx.log().info("attempt1-line1");
                ctx.log().warn("attempt1-line2");
                attempt1Release.await(15, TimeUnit.SECONDS);
                throw new RuntimeException("simulated transient failure");
            }
            ctx.log().info("attempt2-line1");
            ctx.log().error("attempt2-line2");
            return JobResult.ok("done");
        }

        @AtengJob(
                name = "blocking-log-job",
                tenantId = "tenant-a",
                workerGroup = "orders",
                description = "用于测试主动断连资源释放的阻塞任务"
        )
        public JobResult blockingLog(JobContext ctx) throws InterruptedException {
            ctx.log().info("block-line1");
            blockingRelease.await(15, TimeUnit.SECONDS);
            return JobResult.ok("released");
        }

        @AtengJob(
                name = "live-reconnect-job",
                tenantId = "tenant-a",
                workerGroup = "orders",
                description = "用于验证运行中实时断线并按 Last-Event-ID 重连续推的任务"
        )
        public JobResult liveReconnect(JobContext ctx) throws InterruptedException {
            ctx.log().info("mid-line1");
            midStreamRelease.await(15, TimeUnit.SECONDS);
            ctx.log().info("mid-line2");
            return JobResult.ok("mid-done");
        }

        @AtengJob(
                name = "silent-running-job",
                tenantId = "tenant-a",
                workerGroup = "orders",
                description = "用于验证零日志静默期立即提交 HTTP 200 SSE 响应头"
        )
        public JobResult silentRunning(JobContext ctx) throws InterruptedException {
            silentRelease.await(15, TimeUnit.SECONDS);
            return JobResult.ok("silent-done");
        }

        @AtengJob(
                name = "truncated-job",
                tenantId = "tenant-a",
                workerGroup = "orders",
                description = "触发 5 行软上限截断的任务"
        )
        public JobResult truncatedJob(JobContext ctx) {
            for (int i = 1; i <= 7; i++) {
                ctx.log().info("trunc-line-{}", i);
            }
            return JobResult.ok("truncated");
        }

        @AtengJob(
                name = "billing-secret-job",
                tenantId = "tenant-a",
                workerGroup = "billing",
                description = "账单组受保护任务"
        )
        public JobResult billingSecret(JobContext ctx) {
            ctx.log().info("billing-secret-line");
            return JobResult.ok("secret");
        }
    }

    @Test
    void verifiesAuthPaginationLiveSseResumeHeartbeatTerminalEndAndDisconnectCleanup() throws Exception {
        String dbUrl = "jdbc:h2:mem:log_stream_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try (ConfigurableApplicationContext ctx = new SpringApplication(LogStreamHostApp.class).run(
                "--server.port=0",
                "--server.servlet.context-path=/biz-app",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.max-concurrency=4",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=50ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.flush-interval=20ms",
                "--ateng.job.log.tail-poll-interval=30ms",
                "--ateng.job.log.max-lines-per-execution=5",
                "--ateng.job.console.enabled=true",
                "--ateng.job.console.base-path=/ops-job",
                "--ateng.job.console.sse-heartbeat-interval=150ms",
                "--ateng.job.console.frame-ancestors[0]='self'"
        )) {
            StreamJobs jobs = ctx.getBean(StreamJobs.class);
            TrackingJobLogStore trackingStore = ctx.getBean(TrackingJobLogStore.class);
            ExecutionLogStreamService streamService = ctx.getBean(ExecutionLogStreamService.class);
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/biz-app/ops-job/api/v1";

            try {
                // 1. 触发 billing 受保护任务与 truncated 超限任务
                String billingExecId = trigger(http, base, "billing-secret-job", "token-super");
                awaitStatus(http, base, billingExecId, "SUCCEEDED");
                String truncExecId = trigger(http, base, "truncated-job", "token-super");
                awaitStatus(http, base, truncExecId, "SUCCEEDED");

                // 2. 双端点鉴权、租户隔离、工作组隔离与参数校验（SSE 携带 Accept: text/event-stream 防 406）
                HttpResponse<String> unauthLogs = send(http, base + "/executions/" + billingExecId + "/logs", Map.of());
                assertThat(unauthLogs.statusCode()).isEqualTo(401);
                assertThat(unauthLogs.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");

                HttpResponse<String> unauthStream = send(http, base + "/executions/" + billingExecId + "/logs/stream",
                        Map.of("Accept", "text/event-stream"));
                assertThat(unauthStream.statusCode()).isEqualTo(401);
                assertThat(unauthStream.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");

                HttpResponse<String> deniedLogs = send(http, base + "/executions/" + billingExecId + "/logs",
                        Map.of("Authorization", "Bearer token-reader-only"));
                assertThat(deniedLogs.statusCode()).isEqualTo(403);
                assertThat(MAPPER.readTree(deniedLogs.body()).path("requiredPermission").asText())
                        .isEqualTo("ateng-job:log:read");

                HttpResponse<String> deniedStream = send(http, base + "/executions/" + billingExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-reader-only", "Accept", "text/event-stream"));
                assertThat(deniedStream.statusCode()).isEqualTo(403);
                assertThat(deniedStream.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
                assertThat(MAPPER.readTree(deniedStream.body()).path("requiredPermission").asText())
                        .isEqualTo("ateng-job:log:read");

                HttpResponse<String> deniedTenantSwitch = send(http, base + "/executions/" + billingExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-log-reader", "X-Tenant-Id", "tenant-b",
                                "Accept", "text/event-stream"));
                assertThat(deniedTenantSwitch.statusCode()).isEqualTo(403);
                assertThat(MAPPER.readTree(deniedTenantSwitch.body()).path("requiredPermission").asText())
                        .isEqualTo("ateng-job:tenant:admin");

                HttpResponse<String> crossTenantNotFound = send(http, base + "/executions/" + billingExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "tenant-b",
                                "Accept", "text/event-stream"));
                assertThat(crossTenantNotFound.statusCode()).isEqualTo(404);

                HttpResponse<String> forbiddenGroupLogs = send(http, base + "/executions/" + billingExecId + "/logs",
                        Map.of("Authorization", "Bearer token-orders-log"));
                assertThat(forbiddenGroupLogs.statusCode()).isEqualTo(403);
                assertThat(MAPPER.readTree(forbiddenGroupLogs.body()).path("code").asText())
                        .isEqualTo("WORKER_GROUP_FORBIDDEN");

                HttpResponse<String> forbiddenGroupStream = send(http, base + "/executions/" + billingExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log", "Accept", "text/event-stream"));
                assertThat(forbiddenGroupStream.statusCode()).isEqualTo(403);
                assertThat(MAPPER.readTree(forbiddenGroupStream.body()).path("code").asText())
                        .isEqualTo("WORKER_GROUP_FORBIDDEN");

                HttpResponse<String> unknownExec = send(http, base + "/executions/missing-id/logs/stream",
                        Map.of("Authorization", "Bearer token-super", "Accept", "text/event-stream"));
                assertThat(unknownExec.statusCode()).isEqualTo(404);

                for (String badCursor : List.of("0:1", "bad", "1:-1")) {
                    HttpResponse<String> badCursorResp = send(http, base + "/executions/" + billingExecId + "/logs/stream",
                            Map.of("Authorization", "Bearer token-super",
                                    "Accept", "text/event-stream",
                                    "Last-Event-ID", badCursor));
                    assertThat(badCursorResp.statusCode()).isEqualTo(400);
                    assertThat(MAPPER.readTree(badCursorResp.body()).path("code").asText())
                            .isEqualTo("INVALID_LAST_EVENT_ID");
                }

                assertThat(send(http, base + "/executions/" + billingExecId + "/logs?attempt=0",
                        Map.of("Authorization", "Bearer token-super")).statusCode()).isEqualTo(400);
                assertThat(send(http, base + "/executions/" + billingExecId + "/logs?afterSeq=-1",
                        Map.of("Authorization", "Bearer token-super")).statusCode()).isEqualTo(400);
                assertThat(send(http, base + "/executions/" + billingExecId + "/logs?limit=0",
                        Map.of("Authorization", "Bearer token-super")).statusCode()).isEqualTo(400);

                // 3. 验证超限截断标志与 SYSTEM 行
                HttpResponse<String> truncResp = send(http,
                        base + "/executions/" + truncExecId + "/logs?attempt=1&afterSeq=0&limit=20",
                        Map.of("Authorization", "Bearer token-orders-log"));
                assertThat(truncResp.statusCode()).isEqualTo(200);
                JsonNode truncJson = MAPPER.readTree(truncResp.body());
                assertThat(truncJson.path("truncated").asBoolean()).isTrue();
                assertThat(truncJson.path("hasMore").asBoolean()).isFalse();
                assertThat(truncJson.path("items")).hasSize(6);
                assertThat(truncJson.path("items").get(5).path("level").asText()).isEqualTo(LogLevel.SYSTEM.name());

                // 4. 实时 SSE 追尾 + 心跳 + 跨 attempt 连续推送 + 终态 end 自动收口
                String retryExecId = trigger(http, base, "stream-retry-job", "token-orders-log");
                HttpResponse<InputStream> liveResp = openSse(http,
                        base + "/executions/" + retryExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log"));
                List<SseEvent> liveEvents = new ArrayList<>();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(liveResp.body(), StandardCharsets.UTF_8))) {
                    assertThat(liveResp.statusCode()).isEqualTo(200);
                    assertThat(liveResp.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");
                    assertThat(liveResp.headers().firstValue("Cache-Control").orElse(""))
                            .contains("no-cache").contains("no-store").contains("no-transform");
                    assertThat(liveResp.headers().firstValue("X-Accel-Buffering").orElse("")).isEqualTo("no");
                    assertThat(liveResp.headers().firstValue("Content-Security-Policy").orElse(""))
                            .contains("frame-ancestors 'self'");

                    boolean sawA1Line2 = false;
                    boolean sawHeartbeat = false;
                    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                    while (System.nanoTime() < deadline) {
                        SseEvent ev = readNextEvent(reader);
                        if (ev == null) {
                            break;
                        }
                        liveEvents.add(ev);
                        if ("log".equals(ev.event()) && "1:2".equals(ev.id())) {
                            sawA1Line2 = true;
                        }
                        if ("heartbeat".equals(ev.event())) {
                            sawHeartbeat = true;
                            assertThat(ev.id()).isNull();
                            assertThat(MAPPER.readTree(ev.data()).path("ts").asLong()).isGreaterThan(0L);
                        }
                        if (sawA1Line2 && sawHeartbeat && jobs.attempt1Release.getCount() > 0) {
                            jobs.attempt1Release.countDown();
                        }
                        if ("end".equals(ev.event())) {
                            break;
                        }
                    }
                    // 确认 end 之后服务端自然关闭流（EOF）
                    assertThat(readNextEvent(reader)).isNull();
                }

                assertThat(liveEvents)
                        .extracting(SseEvent::event)
                        .allMatch(type -> Set.of("log", "heartbeat", "end").contains(type));
                List<SseEvent> liveLogs = liveEvents.stream().filter(e -> "log".equals(e.event())).toList();
                assertThat(liveLogs).extracting(SseEvent::id).containsExactly("1:1", "1:2", "2:1", "2:2");
                assertThat(liveLogs)
                        .extracting(e -> MAPPER.readTree(e.data()).path("message").asText())
                        .containsExactly("attempt1-line1", "attempt1-line2", "attempt2-line1", "attempt2-line2");
                assertThat(liveEvents.stream().filter(e -> "heartbeat".equals(e.event())).count())
                        .isGreaterThanOrEqualTo(1L);
                SseEvent endEvent = liveEvents.get(liveEvents.size() - 1);
                assertThat(endEvent.event()).isEqualTo("end");
                assertThat(endEvent.id()).isNull();
                JsonNode endJson = MAPPER.readTree(endEvent.data());
                assertThat(endJson.path("executionId").asText()).isEqualTo(retryExecId);
                assertThat(endJson.path("status").asText()).isEqualTo("SUCCEEDED");
                assertThat(endJson.path("lastAttempt").asInt()).isEqualTo(2);
                assertThat(endJson.path("lastSeq").asLong()).isEqualTo(2L);

                // 5. 游标分页端点验证（逐页推进与默认 latestAttempt）
                JsonNode page1 = MAPPER.readTree(send(http,
                        base + "/executions/" + retryExecId + "/logs?attempt=1&afterSeq=0&limit=1",
                        Map.of("Authorization", "Bearer token-orders-log")).body());
                assertThat(page1.path("hasMore").asBoolean()).isTrue();
                assertThat(page1.path("nextAfterSeq").asLong()).isEqualTo(1L);
                assertThat(page1.path("items").get(0).path("message").asText()).isEqualTo("attempt1-line1");

                JsonNode page2 = MAPPER.readTree(send(http,
                        base + "/executions/" + retryExecId + "/logs?attempt=1&afterSeq=1&limit=1",
                        Map.of("Authorization", "Bearer token-orders-log")).body());
                assertThat(page2.path("hasMore").asBoolean()).isFalse();
                assertThat(page2.path("nextAfterSeq").asLong()).isEqualTo(2L);
                assertThat(page2.path("items").get(0).path("message").asText()).isEqualTo("attempt1-line2");

                JsonNode latestPage = MAPPER.readTree(send(http,
                        base + "/executions/" + retryExecId + "/logs",
                        Map.of("Authorization", "Bearer token-orders-log")).body());
                assertThat(latestPage.path("attempt").asInt()).isEqualTo(2);
                assertThat(latestPage.path("latestAttempt").asInt()).isEqualTo(2);
                assertThat(latestPage.path("executionStatus").asText()).isEqualTo("SUCCEEDED");
                assertThat(latestPage.path("items")).hasSize(2);

                // 6. Last-Event-ID 断点续传验证（同 attempt、跨 attempt、已达末尾）
                List<SseEvent> resumeFrom11 = readAllSseEvents(http,
                        base + "/executions/" + retryExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log", "Last-Event-ID", "1:1"));
                assertThat(resumeFrom11.stream().filter(e -> "log".equals(e.event())).toList())
                        .extracting(SseEvent::id)
                        .containsExactly("1:2", "2:1", "2:2");
                assertThat(resumeFrom11.get(resumeFrom11.size() - 1).event()).isEqualTo("end");

                List<SseEvent> resumeFrom12 = readAllSseEvents(http,
                        base + "/executions/" + retryExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log", "Last-Event-ID", "1:2"));
                assertThat(resumeFrom12.stream().filter(e -> "log".equals(e.event())).toList())
                        .extracting(SseEvent::id)
                        .containsExactly("2:1", "2:2");
                assertThat(resumeFrom12.get(resumeFrom12.size() - 1).event()).isEqualTo("end");

                List<SseEvent> resumeFromEnd = readAllSseEvents(http,
                        base + "/executions/" + retryExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log", "Last-Event-ID", "2:2"));
                assertThat(resumeFromEnd.stream().filter(e -> "log".equals(e.event())).toList()).isEmpty();
                assertThat(resumeFromEnd.get(resumeFromEnd.size() - 1).event()).isEqualTo("end");

                // 7. 零日志静默期任务验证：无需等待日志产生即刻提交 HTTP 200 text/event-stream 响应头
                String silentExecId = trigger(http, base, "silent-running-job", "token-orders-log");
                awaitStatus(http, base, silentExecId, "RUNNING");
                long openStartNs = System.nanoTime();
                HttpResponse<InputStream> silentResp = openSse(http,
                        base + "/executions/" + silentExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log"));
                long openElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openStartNs);
                assertThat(silentResp.statusCode()).isEqualTo(200);
                assertThat(openElapsedMs).isLessThan(1500L);
                silentResp.body().close();
                jobs.silentRelease.countDown();
                awaitStatus(http, base, silentExecId, "SUCCEEDED");
                awaitCondition(() -> streamService.activeStreamCount() == 0 && trackingStore.activeTailCount() == 0,
                        Duration.ofSeconds(5),
                        "静默 SSE 断开后会话与 JobLogStore.tail 订阅未及时释放");

                // 8. 客户端主动断开连接后的即时资源释放（不释放 blocking-log-job）
                String blockingExecId = trigger(http, base, "blocking-log-job", "token-orders-log");
                HttpResponse<InputStream> blockResp = openSse(http,
                        base + "/executions/" + blockingExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log"));
                try (BufferedReader blockReader = new BufferedReader(
                        new InputStreamReader(blockResp.body(), StandardCharsets.UTF_8))) {
                    assertThat(blockResp.statusCode()).isEqualTo(200);
                    SseEvent firstBlockEvent = readNextEvent(blockReader);
                    assertThat(firstBlockEvent).isNotNull();
                    assertThat(firstBlockEvent.event()).isEqualTo("log");
                    assertThat(firstBlockEvent.id()).isEqualTo("1:1");
                    assertThat(streamService.activeStreamCount()).isEqualTo(1);
                    assertThat(trackingStore.activeTailCount()).isEqualTo(1);
                }
                // 模拟客户端主动断开（不释放 blocking-log-job）
                awaitCondition(() -> streamService.activeStreamCount() == 0 && trackingStore.activeTailCount() == 0,
                        Duration.ofSeconds(5),
                        "客户端主动断开后 SSE 会话与 JobLogStore.tail 订阅未及时释放");
                assertThat(trackingStore.openTailCount()).isGreaterThanOrEqualTo(5);

                // 9. 运行中实时断线并携 Last-Event-ID 重连续推至终态 end（不重复、不漏行）
                String liveReconnectExecId = trigger(http, base, "live-reconnect-job", "token-orders-log");
                String lastSeenId;
                HttpResponse<InputStream> firstLeg = openSse(http,
                        base + "/executions/" + liveReconnectExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log"));
                try (BufferedReader reader1 = new BufferedReader(
                        new InputStreamReader(firstLeg.body(), StandardCharsets.UTF_8))) {
                    assertThat(firstLeg.statusCode()).isEqualTo(200);
                    SseEvent ev1 = readNextLogEvent(reader1);
                    assertThat(ev1).isNotNull();
                    assertThat(ev1.id()).isEqualTo("1:1");
                    lastSeenId = ev1.id();
                }
                awaitCondition(() -> streamService.activeStreamCount() == 0 && trackingStore.activeTailCount() == 0,
                        Duration.ofSeconds(5),
                        "首段运行中流断开后资源未及时释放");

                HttpResponse<InputStream> secondLeg = openSse(http,
                        base + "/executions/" + liveReconnectExecId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log", "Last-Event-ID", lastSeenId));
                List<SseEvent> secondEvents = new ArrayList<>();
                try (BufferedReader reader2 = new BufferedReader(
                        new InputStreamReader(secondLeg.body(), StandardCharsets.UTF_8))) {
                    assertThat(secondLeg.statusCode()).isEqualTo(200);
                    // 重连建链后放行任务产生后续日志并收口
                    jobs.midStreamRelease.countDown();
                    SseEvent ev;
                    while ((ev = readNextEvent(reader2)) != null) {
                        secondEvents.add(ev);
                    }
                }
                List<SseEvent> secondLogs = secondEvents.stream().filter(e -> "log".equals(e.event())).toList();
                assertThat(secondLogs).extracting(SseEvent::id).containsExactly("1:2");
                assertThat(secondLogs)
                        .extracting(e -> MAPPER.readTree(e.data()).path("message").asText())
                        .containsExactly("mid-line2");
                assertThat(secondEvents.get(secondEvents.size() - 1).event()).isEqualTo("end");
            } finally {
                jobs.attempt1Release.countDown();
                jobs.silentRelease.countDown();
                jobs.blockingRelease.countDown();
                jobs.midStreamRelease.countDown();
            }
        }
    }

    @Test
    void rejectsExcessSseStreamsWith503AndRecoversCapacityAfterDisconnect() throws Exception {
        String dbUrl = "jdbc:h2:mem:log_stream_cap_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try (ConfigurableApplicationContext ctx = new SpringApplication(LogStreamHostApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.max-concurrency=2",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=50ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.flush-interval=20ms",
                "--ateng.job.log.tail-poll-interval=30ms",
                "--ateng.job.console.enabled=true",
                "--ateng.job.console.sse-heartbeat-interval=150ms",
                "--ateng.job.console.sse-max-active-streams=1"
        )) {
            StreamJobs jobs = ctx.getBean(StreamJobs.class);
            ExecutionLogStreamService streamService = ctx.getBean(ExecutionLogStreamService.class);
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            try {
                String execId = trigger(http, base, "blocking-log-job", "token-orders-log");
                HttpResponse<InputStream> firstStream = openSse(http,
                        base + "/executions/" + execId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log"));
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(firstStream.body(), StandardCharsets.UTF_8))) {
                    assertThat(firstStream.statusCode()).isEqualTo(200);
                    SseEvent firstEvent = readNextLogEvent(reader);
                    assertThat(firstEvent).isNotNull();
                    assertThat(streamService.activeStreamCount()).isEqualTo(1);

                    // 并发第 2 条连接超限 -> 503 RFC 9457 SSE_CAPACITY_EXCEEDED
                    HttpResponse<String> rejected = send(http,
                            base + "/executions/" + execId + "/logs/stream",
                            Map.of("Authorization", "Bearer token-orders-log", "Accept", "text/event-stream"));
                    assertThat(rejected.statusCode()).isEqualTo(503);
                    assertThat(rejected.headers().firstValue("Content-Type").orElse(""))
                            .contains("application/problem+json");
                    JsonNode problem = MAPPER.readTree(rejected.body());
                    assertThat(problem.path("code").asText()).isEqualTo("SSE_CAPACITY_EXCEEDED");
                    assertThat(problem.path("maxActiveStreams").asInt()).isEqualTo(1);
                }

                // 首个客户端断开后自动回收配额，后续建连恢复 200
                awaitCondition(() -> streamService.activeStreamCount() == 0,
                        Duration.ofSeconds(5),
                        "首个 SSE 断连后未及时释放并发上限配额");

                HttpResponse<InputStream> recoveredStream = openSse(http,
                        base + "/executions/" + execId + "/logs/stream",
                        Map.of("Authorization", "Bearer token-orders-log"));
                assertThat(recoveredStream.statusCode()).isEqualTo(200);
                recoveredStream.body().close();
            } finally {
                jobs.blockingRelease.countDown();
            }
        }
    }

    private static List<SseEvent> readAllSseEvents(HttpClient http,
                                                   String url,
                                                   Map<String, String> headers) throws Exception {
        HttpResponse<InputStream> resp = openSse(http, url, headers);
        assertThat(resp.statusCode()).isEqualTo(200);
        List<SseEvent> events = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            SseEvent ev;
            while ((ev = readNextEvent(reader)) != null) {
                events.add(ev);
            }
        }
        return events;
    }

    private static SseEvent readNextLogEvent(BufferedReader reader) throws Exception {
        SseEvent ev;
        while ((ev = readNextEvent(reader)) != null) {
            if ("log".equals(ev.event())) {
                return ev;
            }
        }
        return null;
    }

    private static SseEvent readNextEvent(BufferedReader reader) throws Exception {
        String id = null;
        String event = null;
        StringBuilder data = new StringBuilder();
        boolean hasField = false;

        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (hasField) {
                    return new SseEvent(id, event, data.toString());
                }
                continue;
            }
            if (line.startsWith(":")) {
                // 忽略标准 SSE 注释保活行
                continue;
            }
            hasField = true;
            if (line.startsWith("id:")) {
                id = stripOptionalSingleSpace(line.substring(3));
            } else if (line.startsWith("event:")) {
                event = stripOptionalSingleSpace(line.substring(6));
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(stripOptionalSingleSpace(line.substring(5)));
            }
        }
        return hasField ? new SseEvent(id, event, data.toString()) : null;
    }

    private static String stripOptionalSingleSpace(String value) {
        return value.startsWith(" ") ? value.substring(1) : value;
    }

    private static String trigger(HttpClient http, String base, String definitionKey, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(base + "/definitions/" + definitionKey + "/trigger"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(201);
        return MAPPER.readTree(resp.body()).path("id").asText();
    }

    private static void awaitStatus(HttpClient http, String base, String executionId, String targetStatus)
            throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = send(http, base + "/executions/" + executionId,
                    Map.of("Authorization", "Bearer token-super"));
            if (resp.statusCode() == 200
                    && targetStatus.equals(MAPPER.readTree(resp.body()).path("status").asText())) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("等待执行进入状态超时: id=" + executionId + ", target=" + targetStatus);
    }

    private static void awaitCondition(BooleanSupplier condition,
                                       Duration timeout,
                                       String message) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError(message);
    }

    private static HttpResponse<InputStream> openSse(HttpClient http,
                                                     String url,
                                                     Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "text/event-stream")
                .GET();
        headers.forEach(builder::header);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private static HttpResponse<String> send(HttpClient http, String url, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET();
        headers.forEach(builder::header);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
