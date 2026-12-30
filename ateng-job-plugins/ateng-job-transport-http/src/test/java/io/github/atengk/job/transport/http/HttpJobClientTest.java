package io.github.atengk.job.transport.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerErrorResponse;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientDefinitionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link HttpJobClient} 纯单元测试：通过本地可控 {@link HttpServer} 验证全量远程协议、
 * 领域异常精准还原、HMAC 签名共享、双中心故障切流及显式非同事务语义提示。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class HttpJobClientTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    record OrderPayload(String orderNo, int qty) {
    }

    @Test
    void executesRemoteClientOperationsWithHmacSigningAndSharedRouter() throws Exception {
        String secret = "YOUR_UNIT_TEST_HMAC_SECRET_123456";
        Map<String, String> recordedBodies = new ConcurrentHashMap<>();
        AtomicReference<String> lastVerifiedPath = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext(WorkerProtocolPaths.CLIENT_BASE_PATH, exchange -> {
                String path = exchange.getRequestURI().getPath();
                byte[] body = exchange.getRequestBody().readAllBytes();
                String ts = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.TIMESTAMP);
                String nonce = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.NONCE);
                String group = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.WORKER_GROUP);
                String sig = exchange.getRequestHeaders().getFirst(WorkerAuthHeaders.SIGNATURE);
                boolean verified = ts != null && nonce != null && "orders".equals(group)
                        && WorkerHmacSigner.verify(secret, "POST", path, Long.parseLong(ts), nonce, group, body, sig);
                if (!verified) {
                    writeJson(exchange, 401, new WorkerErrorResponse(401, "AUTH_INVALID_SIGNATURE", "bad sig", path));
                    return;
                }
                lastVerifiedPath.set(path);
                recordedBodies.put(path, new String(body, StandardCharsets.UTF_8));

                if (WorkerProtocolPaths.CLIENT_ENQUEUE.equals(path)) {
                    writeJson(exchange, 200, new ClientExecutionProtocol.EnqueueResponse("exec-100"));
                } else if (WorkerProtocolPaths.CLIENT_CANCEL_BY_BIZ_KEY.equals(path)) {
                    writeJson(exchange, 200, new ClientExecutionProtocol.CancelResponse(CancelResult.CANCELLED_IMMEDIATELY));
                } else if (WorkerProtocolPaths.CLIENT_CANCEL_BY_ID.equals(path)) {
                    writeJson(exchange, 200, new ClientExecutionProtocol.CancelResponse(CancelResult.CANCEL_REQUESTED));
                } else if (WorkerProtocolPaths.CLIENT_EXECUTION_GET.equals(path)) {
                    writeJson(exchange, 200, new ClientExecutionProtocol.ExecutionLookupResponse(true, sampleExecution("exec-100")));
                } else if (WorkerProtocolPaths.CLIENT_EXECUTION_ACTIVE.equals(path)) {
                    writeJson(exchange, 200, new ClientExecutionProtocol.ExecutionActiveResponse(true));
                } else if (WorkerProtocolPaths.CLIENT_EXECUTION_LOGS.equals(path)) {
                    ExecutionLogEntry logEntry = new ExecutionLogEntry(
                            "exec-100", 1, 1L, "default", LogLevel.INFO, 1_767_000_000_000L, "hello");
                    writeJson(exchange, 200, new ClientExecutionProtocol.QueryLogsResponse(List.of(logEntry)));
                } else if (WorkerProtocolPaths.CLIENT_DEFINITION_CREATE.equals(path)
                        || WorkerProtocolPaths.CLIENT_DEFINITION_UPDATE.equals(path)
                        || WorkerProtocolPaths.CLIENT_DEFINITION_SAVE_OR_UPDATE.equals(path)
                        || WorkerProtocolPaths.CLIENT_DEFINITION_SET_ENABLED.equals(path)) {
                    writeJson(exchange, 200, sampleDefinition("order-sync", true));
                } else if (WorkerProtocolPaths.CLIENT_DEFINITION_GET.equals(path)) {
                    writeJson(exchange, 200, new ClientDefinitionProtocol.DefinitionLookupResponse(true, sampleDefinition("order-sync", true)));
                } else if (WorkerProtocolPaths.CLIENT_DEFINITION_DELETE.equals(path)) {
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                } else if (WorkerProtocolPaths.CLIENT_DEFINITION_TRIGGER.equals(path)
                        || WorkerProtocolPaths.CLIENT_EXECUTION_RERUN.equals(path)
                        || WorkerProtocolPaths.CLIENT_EXECUTION_SHARDS_RESUME.equals(path)) {
                    writeJson(exchange, 200, sampleExecution("exec-101"));
                } else if (WorkerProtocolPaths.CLIENT_EXECUTION_SHARDS_QUERY.equals(path)) {
                    writeJson(exchange, 200, new ClientExecutionProtocol.QueryShardsResponse(
                            "exec-100", JobExecutionStatus.FAILED, null,
                            new ShardSummaryStats(4, 0, 0, 3, 1, 0, 0), 100.0, 1, 20, 1L,
                            List.of(sampleExecution("shard-1"))));
                } else if (WorkerProtocolPaths.CLIENT_CRON_PREVIEW.equals(path)) {
                    writeJson(exchange, 200, new CronPreviewResult(
                            "0 */5 * * * *", "Asia/Shanghai",
                            List.of(new CronPreviewResult.FireTime("2026-12-30T00:05:00+08:00", 1_767_024_300_000L)),
                            null, false));
                } else {
                    writeJson(exchange, 404, new WorkerErrorResponse(404, "NOT_FOUND", "unknown", path));
                }
            });
            server.start();

            HttpPullTransportConfig config = HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + server.getAddress().getPort())
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", secret))
                    .build();

            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                HttpJobClient client = HttpJobClient.sharingTransport(
                        transport, () -> "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
                assertThat(client.httpClient()).isSameAs(transport.httpClient());
                assertThat(client.router()).isSameAs(transport.router());

                String execId = client.enqueue(EnqueueRequest.builder("order-sync")
                        .params(new OrderPayload("ORD-1", 3))
                        .delay(Duration.ofSeconds(15))
                        .bizKey("biz-ord-1")
                        .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                        .build());
                assertThat(execId).isEqualTo("exec-100");
                ClientExecutionProtocol.EnqueuePayload sentEnqueue = JSON.fromJson(
                        recordedBodies.get(WorkerProtocolPaths.CLIENT_ENQUEUE),
                        ClientExecutionProtocol.EnqueuePayload.class);
                assertThat(sentEnqueue.delayMs()).isEqualTo(15_000L);
                assertThat(sentEnqueue.paramsJson()).contains("ORD-1").contains("3");
                assertThat(sentEnqueue.traceParent()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");

                assertThat(client.cancelByBizKey("order-sync", "biz-ord-1"))
                        .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
                assertThat(client.cancelById("exec-100")).isEqualTo(CancelResult.CANCEL_REQUESTED);
                assertThat(client.findExecution("exec-100")).isPresent();
                assertThat(client.isExecutionActive("exec-100")).isTrue();
                assertThat(client.queryLogs("exec-100", 1, 0L, 50)).hasSize(1);

                assertThat(client.createDefinition(CreateJobDefinitionRequest.builder("order-sync", "order-sync")
                        .workerGroup("orders").build()).definitionKey()).isEqualTo("order-sync");
                assertThat(client.updateDefinition(UpdateJobDefinitionRequest.builder("order-sync", 1L).build())
                        .definitionKey()).isEqualTo("order-sync");
                assertThat(client.saveOrUpdateDefinition(CreateJobDefinitionRequest.builder("order-sync", "order-sync")
                        .workerGroup("orders").build()).definitionKey()).isEqualTo("order-sync");
                assertThat(client.findDefinition("order-sync")).isPresent();
                assertThat(client.enableDefinition("order-sync").enabled()).isTrue();
                assertThat(client.disableDefinition("order-sync").enabled()).isTrue();
                client.deleteDefinition("order-sync");
                assertThat(client.triggerDefinition(TriggerJobRequest.builder("order-sync").build()).id())
                        .isEqualTo("exec-101");
                assertThat(client.rerunExecution(RerunJobRequest.builder("exec-100").build()).id())
                        .isEqualTo("exec-101");
                ShardExecutionPage shardPage = client.findShardExecutions(
                        ShardExecutionQuery.of("exec-100", JobExecutionStatus.FAILED, 1, 20));
                assertThat(shardPage.summary().total()).isEqualTo(4);
                assertThat(shardPage.summary().failed()).isEqualTo(1);
                assertThat(shardPage.items()).hasSize(1);
                assertThat(client.resumeShardingExecution(ResumeShardingRequest.builder("exec-100").build()).id())
                        .isEqualTo("exec-101");
                assertThat(client.previewCron("0 */5 * * * *", ZoneId.of("Asia/Shanghai"), 1, null).nextTimes())
                        .hasSize(1);
                assertThat(lastVerifiedPath.get()).isEqualTo(WorkerProtocolPaths.CLIENT_CRON_PREVIEW);

                assertThatThrownBy(() -> client.tailLogs("exec-100", 1, 0L, null))
                        .isInstanceOf(UnsupportedOperationException.class)
                        .hasMessageContaining("SSE");
                // 平台/租户级排除日历读写均显式抛 UnsupportedOperationException，严禁静默返空
                assertThatThrownBy(() -> client.findCalendar("cn-holidays"))
                        .isInstanceOf(UnsupportedOperationException.class)
                        .hasMessageContaining("ExclusionCalendar");
                assertThatThrownBy(() -> client.resolveCalendar("default", "cn-holidays"))
                        .isInstanceOf(UnsupportedOperationException.class);
                assertThatThrownBy(() -> client.listCalendars("default", true))
                        .isInstanceOf(UnsupportedOperationException.class);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesUrlSecretSanitizationEmptyRawJsonMultiGroupHmacAndNoDoubleWriteOnReadTimeout() throws Exception {
        // 1. 含内嵌凭据的非法 URL 不泄露明文且不附带 URI 原始异常 cause
        assertThatThrownBy(() -> HttpPullTransportConfig.parseServerUrls("http://admin:TOP_SECRET_PW@bad host:8080"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasCause(null)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("TOP_SECRET_PW"));

        // 2. 多组 HMAC（未锁定 fixedWorkerGroup）对目标定义工作组动态签发，并保留空 RawJson("") 显式清空语义
        String ordersSecret = "YOUR_ORDERS_MULTI_SECRET_123456";
        String billingSecret = "YOUR_BILLING_MULTI_SECRET_654321";
        AtomicReference<String> billingSignedGroup = new AtomicReference<>();
        AtomicReference<ClientExecutionProtocol.EnqueuePayload> emptyRawPayload = new AtomicReference<>();
        AtomicInteger hub2Hits = new AtomicInteger(0);

        HttpServer slowHub1 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowHub1.setExecutor(Executors.newCachedThreadPool());
        HttpServer hub2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            slowHub1.createContext(WorkerProtocolPaths.CLIENT_DEFINITION_CREATE, ex -> {
                byte[] raw = ex.getRequestBody().readAllBytes();
                String group = ex.getRequestHeaders().getFirst(WorkerAuthHeaders.WORKER_GROUP);
                long ts = Long.parseLong(ex.getRequestHeaders().getFirst(WorkerAuthHeaders.TIMESTAMP));
                String nonce = ex.getRequestHeaders().getFirst(WorkerAuthHeaders.NONCE);
                String sig = ex.getRequestHeaders().getFirst(WorkerAuthHeaders.SIGNATURE);
                if (!"billing".equals(group) || !WorkerHmacSigner.verify(
                        billingSecret, "POST", WorkerProtocolPaths.CLIENT_DEFINITION_CREATE,
                        ts, nonce, group, raw, sig)) {
                    writeJson(ex, 403, new WorkerErrorResponse(403, "WORKER_GROUP_FORBIDDEN", "bad group",
                            WorkerProtocolPaths.CLIENT_DEFINITION_CREATE));
                    return;
                }
                billingSignedGroup.set(group);
                writeJson(ex, 200, sampleDefinition("billing-job", true));
            });
            slowHub1.createContext(WorkerProtocolPaths.CLIENT_ENQUEUE, ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ClientExecutionProtocol.EnqueuePayload parsed = JSON.fromJson(
                        body, ClientExecutionProtocol.EnqueuePayload.class);
                if ("slow-timeout-job".equals(parsed.definitionKey())) {
                    try {
                        Thread.sleep(600L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    writeJson(ex, 200, new ClientExecutionProtocol.EnqueueResponse("late-id"));
                    return;
                }
                emptyRawPayload.set(parsed);
                writeJson(ex, 200, new ClientExecutionProtocol.EnqueueResponse("exec-empty-raw"));
            });
            slowHub1.createContext(WorkerProtocolPaths.CLIENT_DEFINITION_TRIGGER, ex -> {
                ex.getRequestBody().readAllBytes();
                writeJson(ex, 502, new WorkerErrorResponse(502, "BAD_GATEWAY", "gateway error",
                        WorkerProtocolPaths.CLIENT_DEFINITION_TRIGGER));
            });
            slowHub1.createContext(WorkerProtocolPaths.CLIENT_EXECUTION_RERUN, ex -> {
                ex.getRequestBody().readAllBytes();
                writeJson(ex, 504, new WorkerErrorResponse(504, "GATEWAY_TIMEOUT", "timeout",
                        WorkerProtocolPaths.CLIENT_EXECUTION_RERUN));
            });
            hub2.createContext(WorkerProtocolPaths.CLIENT_BASE_PATH, ex -> {
                hub2Hits.incrementAndGet();
                ex.getRequestBody().readAllBytes();
                writeJson(ex, 200, new ClientExecutionProtocol.EnqueueResponse("should-not-hit-hub2"));
            });
            slowHub1.start();
            hub2.start();

            HttpJobClient multiGroupClient = new HttpJobClient(HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + slowHub1.getAddress().getPort())
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256(null, Map.of(
                            "orders", ordersSecret,
                            "billing", billingSecret)))
                    .build());
            assertThat(multiGroupClient.createDefinition(
                    CreateJobDefinitionRequest.builder("billing-job", "billing-job")
                            .workerGroup("billing").build()).definitionKey()).isEqualTo("billing-job");
            assertThat(billingSignedGroup.get()).isEqualTo("billing");

            // 空白 RawJson("") 须与 DefaultJobClient 一致立即抛 JobValidationException；RawJson("null") 显式传 JSON null
            assertThatThrownBy(() -> multiGroupClient.enqueue(
                    EnqueueRequest.builder("empty-params-job").params(new RawJson("")).build()))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_PARAMS_JSON);
            multiGroupClient.enqueue(EnqueueRequest.builder("empty-params-job").params(new RawJson("null")).build());
            assertThat(emptyRawPayload.get().paramsSpecified()).isTrue();
            assertThat(emptyRawPayload.get().paramsJson()).isEqualTo("null");

            // 读超时或 502/504 属于发包后故障：非幂等写操作绝不静默切流至 hub2 防双写，且附带非同事务指引
            String twoHubUrls = "http://127.0.0.1:" + slowHub1.getAddress().getPort()
                    + ",http://127.0.0.1:" + hub2.getAddress().getPort();
            HttpJobClient timeoutClient = new HttpJobClient(HttpPullTransportConfig.builder(twoHubUrls)
                    .defaultWorkerGroup("orders")
                    .requestTimeout(Duration.ofMillis(180))
                    .circuitBreakerFailureThreshold(10)
                    .build());
            assertThatThrownBy(() -> timeoutClient.enqueue(EnqueueRequest.immediate("slow-timeout-job", null)))
                    .isInstanceOf(HttpTransportException.class)
                    .hasMessageContaining("非同事务")
                    .hasMessageContaining("bizKey");
            assertThat(hub2Hits.get()).isZero();

            HttpJobClient trigger502Client = new HttpJobClient(HttpPullTransportConfig.builder(twoHubUrls)
                    .defaultWorkerGroup("orders")
                    .build());
            assertThatThrownBy(() -> trigger502Client.triggerDefinition("any-job"))
                    .isInstanceOf(HttpTransportException.class)
                    .hasMessageContaining("非同事务");
            assertThat(hub2Hits.get()).isZero();

            HttpJobClient rerun504Client = new HttpJobClient(HttpPullTransportConfig.builder(twoHubUrls)
                    .defaultWorkerGroup("orders")
                    .build());
            assertThatThrownBy(() -> rerun504Client.rerunExecution("exec-1"))
                    .isInstanceOf(HttpTransportException.class)
                    .hasMessageContaining("非同事务");
            assertThat(hub2Hits.get()).isZero();
        } finally {
            slowHub1.stop(0);
            hub2.stop(0);
        }
    }

    @Test
    void translatesServerErrorStatusIntoCoreDomainExceptionsAndPreservesAuthErrors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext(WorkerProtocolPaths.CLIENT_DEFINITION_CREATE, ex ->
                    writeJson(ex, 409, new WorkerErrorResponse(409, JobConflictException.CODE_DEFINITION_ALREADY_EXISTS,
                            "定义已存在", WorkerProtocolPaths.CLIENT_DEFINITION_CREATE)));
            server.createContext(WorkerProtocolPaths.CLIENT_DEFINITION_DELETE, ex ->
                    writeJson(ex, 404, new WorkerErrorResponse(404, "NOT_FOUND",
                            "未找到目标定义", WorkerProtocolPaths.CLIENT_DEFINITION_DELETE)));
            server.createContext(WorkerProtocolPaths.CLIENT_CRON_PREVIEW, ex ->
                    writeJson(ex, 400, new WorkerErrorResponse(400, JobValidationException.CODE_INVALID_CRON,
                            "非法 Cron 表达式", WorkerProtocolPaths.CLIENT_CRON_PREVIEW)));
            server.createContext(WorkerProtocolPaths.CLIENT_ENQUEUE, ex ->
                    writeJson(ex, 403, new WorkerErrorResponse(403, "WORKER_GROUP_FORBIDDEN",
                            "禁止越权访问其他工作组", WorkerProtocolPaths.CLIENT_ENQUEUE)));
            server.start();

            HttpJobClient client = new HttpJobClient(HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + server.getAddress().getPort())
                    .defaultWorkerGroup("orders")
                    .build());

            assertThatThrownBy(() -> client.createDefinition(
                    CreateJobDefinitionRequest.builder("dup", "dup").workerGroup("orders").build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_DEFINITION_ALREADY_EXISTS);

            assertThatThrownBy(() -> client.deleteDefinition("missing"))
                    .isInstanceOf(JobResourceNotFoundException.class)
                    .hasMessageContaining("未找到目标定义");

            assertThatThrownBy(() -> client.previewCron("bad cron", 3))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_CRON);

            assertThatThrownBy(() -> client.enqueue(EnqueueRequest.immediate("other-group-job", null)))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(ex -> {
                        HttpTransportException httpEx = (HttpTransportException) ex;
                        assertThat(httpEx.httpStatus()).isEqualTo(403);
                        assertThat(httpEx.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsOverToSurvivingHubAndSurfacesNonTransactionalEnqueueGuidanceOnTotalOutage() throws Exception {
        HttpServer hub1 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer hub2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port1 = hub1.getAddress().getPort();
        int port2 = hub2.getAddress().getPort();
        try {
            hub2.createContext(WorkerProtocolPaths.CLIENT_ENQUEUE, ex ->
                    writeJson(ex, 200, new ClientExecutionProtocol.EnqueueResponse("exec-from-hub2")));
            hub1.start();
            hub2.start();
            // 关闭 hub1 模拟主中心故障
            hub1.stop(0);

            HttpJobClient client = new HttpJobClient(HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + port1 + ",http://127.0.0.1:" + port2)
                    .defaultWorkerGroup("orders")
                    .connectTimeout(Duration.ofSeconds(1))
                    .requestTimeout(Duration.ofSeconds(2))
                    .circuitBreakerFailureThreshold(1)
                    .build());

            String execId = client.enqueue(EnqueueRequest.immediate("order-sync", null));
            assertThat(execId).isEqualTo("exec-from-hub2");

            // 全部中心不可达时，enqueue 失败异常明确提示非同事务与 bizKey 幂等补偿语义
            hub2.stop(0);
            assertThatThrownBy(() -> client.enqueue(EnqueueRequest.builder("order-sync").bizKey("biz-9").build()))
                    .isInstanceOf(HttpTransportException.class)
                    .hasMessageContaining("非同事务")
                    .hasMessageContaining("bizKey");
        } finally {
            hub1.stop(0);
            hub2.stop(0);
        }
    }

    private static void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static JobExecution sampleExecution(String id) {
        return new JobExecution(
                id, "default", "def-1", "order-sync", "orders", "order-sync",
                TriggerSource.MANUAL, "ops", JobExecutionStatus.PENDING,
                1_767_000_000_000L, null, null, 1, 0, 0, null, false, null,
                null, null, null, null, null, null, null, null, null,
                1_767_000_000_000L, 1_767_000_000_000L, ExecutionKind.STANDARD);
    }

    private static JobDefinition sampleDefinition(String key, boolean enabled) {
        return new JobDefinition(
                "def-1", "default", key, "orders", key, key, null,
                TriggerType.MANUAL, "{}", null, null, OverlappingPolicy.SKIP,
                MisfirePolicy.IGNORE, 60_000L, 0, 0, 0, 0, 5_000L, 1, 0L,
                enabled, null, null, 0, 1, 300_000L, null, 0, null,
                DefinitionSource.API, "ops", 1L, 1_767_000_000_000L, 1_767_000_000_000L,
                ExecutionMode.CLUSTER);
    }
}
