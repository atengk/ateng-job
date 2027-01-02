package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpTransportException;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import io.github.atengk.job.transport.http.protocol.ClaimBatchPayload;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionPayload;
import io.github.atengk.job.transport.http.protocol.CompleteExecutionResponse;
import io.github.atengk.job.transport.http.protocol.RetryExecutionPayload;
import io.github.atengk.job.transport.http.protocol.RetryExecutionResponse;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 真实 Web 容器端到端集成测试：纯 Java 零数据库远程 {@link JobEngine} 通过
 * {@link HttpPullTransport} 对接真实 {@link AtengJobServerApplication}。
 *
 * <p>完整覆盖：</p>
 * <ol>
 *   <li>远程 {@code JobHandler} 与 DTO Schema DB-Wins 上报、非阻塞长轮询即时唤醒、批量心跳与协作取消、
 *       gzip 日志归口中心后经控制台 SSE 实时尾看、以及优雅停机主动注销（{@code transport_mode = HTTP_PULL}）；</li>
 *   <li>独立三态机器鉴权安全矩阵（{@code NONE} 启动告警、{@code STATIC_TOKEN} 与人机控制台令牌双向隔离、
 *       {@code HMAC_SHA256} 放行/篡改拒签/过期时间戳/Nonce 重放/跨 {@code WorkerGroup} 403 越权拦截）；</li>
 *   <li>断网重发 {@code complete}/{@code retry} 幂等成功与防重复告警、真失权拒写以及远程节点大幅时钟偏移下
 *       Server {@code DatabaseSyncedClock} 单一时钟主权；</li>
 *   <li>双 {@code ateng-job-server} 实例共享数据库，停掉主中心节点后远程执行节点自动短熔断切流至健康中心继续运转。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ExtendWith(OutputCaptureExtension.class)
class WorkerHttpPullIntegrationTest {

    private static final HttpClient RAW_HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    record OrderSyncParams(String orderNo, int quantity) {
    }

    @TestConfiguration
    static class RecordingEventSinkConfig {

        static final CopyOnWriteArrayList<ExecutionEvent> EVENTS = new CopyOnWriteArrayList<>();

        @Bean
        ExecutionEventSink recordingTestEventSink() {
            return EVENTS::add;
        }
    }

    @Test
    void fullRemoteWorkerLifecycleOverHttpPullWithLongPollCancelSseAndGracefulDeregister() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String consoleToken = "YOUR_CONSOLE_HUMAN_TOKEN_123456";
        String ordersSecret = "YOUR_ORDERS_HMAC_SECRET_1234567890";

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.tail-poll-interval=30ms",
                "--ateng.job.server.auth.mode=STATIC_TOKEN",
                "--ateng.job.server.auth.static-token=" + consoleToken,
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + ordersSecret
        )) {
            int port = localPort(serverCtx);
            JobClient serverClient = serverCtx.getBean(JobClient.class);
            JobDefinitionStore definitionStore = serverCtx.getBean(JobDefinitionStore.class);
            WorkerNodeStore workerNodeStore = serverCtx.getBean(WorkerNodeStore.class);
            WorkerLongPollClaimService longPollService = serverCtx.getBean(WorkerLongPollClaimService.class);

            CountDownLatch syncEntered = new CountDownLatch(1);
            CountDownLatch syncRelease = new CountDownLatch(1);
            CountDownLatch cancelEntered = new CountDownLatch(1);
            CountDownLatch cancelObserved = new CountDownLatch(1);

            JobHandler<OrderSyncParams> orderSyncHandler = new JobHandler<>() {
                @Override
                public String name() {
                    return "remote-order-sync";
                }

                @Override
                public String displayName() {
                    return "初始代码名称";
                }

                @Override
                public String workerGroup() {
                    return "orders";
                }

                @Override
                public Class<OrderSyncParams> parameterType() {
                    return OrderSyncParams.class;
                }

                @Override
                public TriggerType triggerType() {
                    return TriggerType.CRON;
                }

                @Override
                public String triggerConfig() {
                    return "{\"cron\":\"0 */10 * * * *\",\"zoneId\":\"Asia/Shanghai\"}";
                }

                @Override
                public JobResult execute(JobContext context, OrderSyncParams params) throws Exception {
                    syncEntered.countDown();
                    context.logInfo("STEP-1 order=" + params.orderNo() + " qty=" + params.quantity()
                            + " pad=" + "x".repeat(120));
                    syncRelease.await(10, TimeUnit.SECONDS);
                    context.logInfo("STEP-2 finished order=" + params.orderNo());
                    return JobResult.ok("synced:" + params.orderNo() + ":" + params.quantity());
                }
            };

            SimpleJobHandler cancellableHandler = new SimpleJobHandler() {
                @Override
                public String name() {
                    return "remote-cancellable-job";
                }

                @Override
                public String workerGroup() {
                    return "orders";
                }

                @Override
                public JobResult execute(JobContext context) throws Exception {
                    cancelEntered.countDown();
                    long deadline = System.currentTimeMillis() + 10_000L;
                    while (System.currentTimeMillis() < deadline) {
                        if (context.isCancelled()) {
                            cancelObserved.countDown();
                            return JobResult.ok("cancelled-gracefully");
                        }
                        Thread.sleep(20);
                    }
                    return JobResult.failed("NO_CANCEL", "未收到取消信号");
                }
            };

            HttpPullTransportConfig transportConfig = HttpPullTransportConfig.builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", ordersSecret))
                    .gzipLogsEnabled(true)
                    .gzipMinBytes(64)
                    .build();

            JobEngineConfig workerConfig = JobEngineConfig.builder()
                    .nodeId("remote-worker-e2e")
                    .workerGroup("orders")
                    .schedulerEnabled(false)
                    .workerEnabled(true)
                    .consoleEnabled(false)
                    .claimLongPollWait(Duration.ofSeconds(15))
                    .pollMinBackoff(Duration.ofMillis(30))
                    .pollMaxBackoff(Duration.ofMillis(100))
                    .heartbeatInterval(Duration.ofMillis(120))
                    .logBatchSize(1)
                    .logFlushInterval(Duration.ofMillis(40))
                    .shutdownTimeout(Duration.ofSeconds(5))
                    .build();

            long closeElapsedMs;
            try (HttpPullTransport transport = new HttpPullTransport(transportConfig);
                 JobEngine remoteWorker = JobEngine.builder()
                         .config(workerConfig)
                         .executionTransport(transport)
                         .jsonCodec(new DefaultJobJsonCodec())
                         .registerHandler(orderSyncHandler)
                         .registerHandler(cancellableHandler)
                         .build()) {
                assertThat(remoteWorker.isPureRemoteWorkerMode()).isTrue();
                remoteWorker.start();

                // 1. 远程处理器自动上报 DB-Wins 建档 + DTO JSON Schema 落库
                JobDefinition registered = definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-order-sync")
                        .orElseThrow();
                assertThat(registered.workerGroup()).isEqualTo("orders");
                assertThat(registered.displayName()).isEqualTo("初始代码名称");
                assertThat(registered.paramsSchema()).contains("orderNo").contains("quantity");

                // 运维修改定义后重复上报，验证 DB-Wins 绝不被覆盖
                serverClient.updateDefinition(UpdateJobDefinitionRequest
                        .builder("remote-order-sync", registered.version())
                        .displayName("运维自定义名称")
                        .updatedBy("ops-user")
                        .build());
                // 再次调用 registerHandlers 验证跳过覆盖
                transport.registerHandlers("remote-worker-e2e", "orders", List.of(
                        new io.github.atengk.job.core.model.HandlerRegistration(
                                TenantScope.DEFAULT_ID, "remote-order-sync", "orders", "代码再次覆盖尝试", null,
                                TriggerType.CRON, registered.triggerConfig(), null, registered.paramsSchema(),
                                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L, 0, 0, 0, 5_000L, 1, 0L,
                                true, 1, 300_000L)));
                assertThat(definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-order-sync").orElseThrow().displayName())
                        .isEqualTo("运维自定义名称");

                // 2. 等待远程 Worker 挂起在非阻塞长轮询，随后入队并验证亚秒级即时唤醒 + 日志经 SSE 实时尾看
                assertEventually(() -> longPollService.activeLongPollCount() >= 1, 5_000L);
                long enqueueStartNanos = System.nanoTime();
                String execId = serverClient.enqueue(EnqueueRequest.immediate(
                        "remote-order-sync", new OrderSyncParams("ORD-9001", 7)));
                assertThat(syncEntered.await(5, TimeUnit.SECONDS)).isTrue();
                long wakeupLatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enqueueStartNanos);
                assertThat(wakeupLatencyMs).isLessThan(3_000L);

                // 开启控制台人机鉴权 SSE 流实时订阅远端上报日志
                ExecutorService sseReader = Executors.newSingleThreadExecutor();
                try {
                    Future<List<String>> sseFuture = sseReader.submit(
                            () -> readSseUntilEnd(port, consoleToken, execId));
                    assertEventually(
                            () -> !serverClient.queryLogs(execId, 1, 0L, 10).isEmpty(),
                            5_000L);
                    syncRelease.countDown();

                    List<String> sseLines = sseFuture.get(10, TimeUnit.SECONDS);
                    String joinedSse = String.join("\n", sseLines);
                    assertThat(joinedSse)
                            .contains("STEP-1 order=ORD-9001 qty=7")
                            .contains("STEP-2 finished order=ORD-9001")
                            .contains("event: end")
                            .contains("SUCCEEDED");
                } finally {
                    syncRelease.countDown();
                    sseReader.shutdownNow();
                }

                assertEventually(() -> serverClient.findExecution(execId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 5_000L);
                assertThat(serverClient.findExecution(execId).orElseThrow().resultSummary())
                        .isEqualTo("synced:ORD-9001:7");

                // 3. 批量心跳续期与协作式取消闭环
                String cancelExecId = serverClient.enqueue(EnqueueRequest.builder("remote-cancellable-job")
                        .bizKey("cancel-biz-1")
                        .build());
                assertThat(cancelEntered.await(5, TimeUnit.SECONDS)).isTrue();
                serverClient.cancelByBizKey(TenantScope.DEFAULT_ID, "remote-cancellable-job", "cancel-biz-1");
                assertThat(cancelObserved.await(5, TimeUnit.SECONDS)).isTrue();
                assertEventually(() -> serverClient.findExecution(cancelExecId)
                        .map(e -> e.status() == JobExecutionStatus.CANCELLED)
                        .orElse(false), 5_000L);

                // 4. 在线节点登记为 transport_mode = HTTP_PULL
                assertEventually(() -> workerNodeStore.findByNodeId("remote-worker-e2e")
                        .map(n -> n.status() == WorkerNodeStatus.ONLINE
                                && n.transportMode() == WorkerTransportMode.HTTP_PULL)
                        .orElse(false), 5_000L);

                // 5. 优雅停机：立刻中断长轮询并主动注销节点为 OFFLINE（远小于 15s 长轮询窗口）
                long closeStart = System.nanoTime();
                remoteWorker.close();
                closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
            }

            assertThat(closeElapsedMs).isLessThan(4_000L);
            WorkerNodeInfo offlineNode = workerNodeStore.findByNodeId("remote-worker-e2e").orElseThrow();
            assertThat(offlineNode.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
            assertThat(offlineNode.activeCount()).isZero();
            assertThat(offlineNode.transportMode()).isEqualTo(WorkerTransportMode.HTTP_PULL);
        }
    }

    @Test
    void machineAuthSecurityMatrixAndIsolationFromConsoleAuth(CapturedOutput output) throws Exception {
        // 1. NONE 模式启动输出显著机器接口安全告警
        String dbNone = "jdbc:h2:mem:worker_sec_none_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbNone,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=NONE"
        )) {
            assertThat(output.getAll())
                    .contains("[SECURITY WARNING]")
                    .contains("/internal/worker/*");
        }

        // 2. STATIC_TOKEN 空令牌快速失败；非空时与控制台人机令牌彻底双向隔离
        String dbStatic = "jdbc:h2:mem:worker_sec_tok_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        assertThatThrownBy(() -> new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbStatic,
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=STATIC_TOKEN",
                "--ateng.job.server.worker-auth.static-token="
        )).hasRootCauseInstanceOf(IllegalStateException.class);

        String consoleTok = "YOUR_CONSOLE_ONLY_TOKEN_123456";
        String machineTok = "YOUR_MACHINE_ONLY_TOKEN_654321";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbStatic,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=STATIC_TOKEN",
                "--ateng.job.server.auth.static-token=" + consoleTok,
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=STATIC_TOKEN",
                "--ateng.job.server.worker-auth.static-token=" + machineTok
        )) {
            int port = localPort(ctx);
            String claimJson = JSON.toJson(new ClaimBatchPayload("w1", "orders", List.of("j1"), 1, 30_000L, 0L));

            // 人机令牌访问机器接口 -> 401
            assertThat(postRaw(port, WorkerProtocolPaths.CLAIM, claimJson, "Authorization", "Bearer " + consoleTok)
                    .statusCode()).isEqualTo(401);
            // 机器令牌访问人机控制台 -> 401
            assertThat(getRaw(port, "/ateng-job/api/v1/bootstrap", "Authorization", "Bearer " + machineTok)
                    .statusCode()).isEqualTo(401);
            // 各自正确令牌放行 -> 200
            assertThat(postRaw(port, WorkerProtocolPaths.CLAIM, claimJson, "Authorization", "Bearer " + machineTok)
                    .statusCode()).isEqualTo(200);
            assertThat(getRaw(port, "/ateng-job/api/v1/bootstrap", "Authorization", "Bearer " + consoleTok)
                    .statusCode()).isEqualTo(200);
        }

        // 3. HMAC_SHA256 全安全边界：放行、篡改、过期重放、Nonce 重放、A 组密钥越权操作 B 组返回 403
        String dbHmac = "jdbc:h2:mem:worker_sec_hmac_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secretA = "YOUR_GROUP_A_HMAC_SECRET_123456";
        String secretB = "YOUR_GROUP_B_HMAC_SECRET_654321";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbHmac,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.max-clock-skew=30s",
                "--ateng.job.server.worker-auth.hmac.group-secrets.group-a=" + secretA,
                "--ateng.job.server.worker-auth.hmac.group-secrets.group-b=" + secretB
        )) {
            int port = localPort(ctx);
            JobClient serverClient = ctx.getBean(JobClient.class);
            serverClient.createDefinition(CreateJobDefinitionRequest.builder("job-b", "job-b")
                    .workerGroup("group-b")
                    .build());
            String execB = serverClient.enqueue(EnqueueRequest.immediate("job-b", null));

            // 3a. A 组密钥合法访问 group-a 放行
            try (HttpPullTransport transportA = new HttpPullTransport(HttpPullTransportConfig
                    .builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("group-a")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("group-a", secretA))
                    .build())) {
                assertThat(transportA.claimBatch("w-a", "group-a", List.of("job-a"), 0L, 30_000L, 1, 0L)).isEmpty();

                // 3b. A 组密钥越权认领 B 组任务 -> 403 WORKER_GROUP_FORBIDDEN
                assertThatThrownBy(() -> transportA.claimBatch("w-a", "group-b", List.of("job-b"), 0L, 30_000L, 1, 0L))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(403);
                            assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                        });

                // 3c. A 组密钥伪造载荷 workerGroup=group-a 但传入属于 B 组的 executionId -> 403 WORKER_GROUP_FORBIDDEN
                assertThatThrownBy(() -> transportA.complete(new io.github.atengk.job.core.model.ExecutionCompletion(
                        execB, "w-a", 1, JobExecutionStatus.SUCCEEDED, 1_000L, "hijack", null, null, null)))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(403);
                            assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                        });

                // 3c-2. A 组密钥尝试向不存在的 executionId 注入孤儿日志 -> 403 WORKER_GROUP_FORBIDDEN
                assertThatThrownBy(() -> transportA.appendLogs(List.of(
                        new io.github.atengk.job.core.model.ExecutionLogEntry(
                                "non-existent-exec-id", 1, 1L, TenantScope.DEFAULT_ID,
                                io.github.atengk.job.core.model.LogLevel.INFO, 1_000L, "orphan"))))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(403);
                            assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                        });

                // 3c-3. B 组先合法登记节点，随后 A 组尝试用同一 nodeId 上报心跳劫持归属组 -> 403 WORKER_GROUP_FORBIDDEN
                try (HttpPullTransport transportB = new HttpPullTransport(HttpPullTransportConfig
                        .builder("http://127.0.0.1:" + port)
                        .defaultWorkerGroup("group-b")
                        .authConfig(WorkerAuthConfig.hmacSha256ForGroup("group-b", secretB))
                        .build())) {
                    transportB.registerNodeHeartbeat(new io.github.atengk.job.core.model.WorkerNodeHeartbeat(
                            "shared-node-id-b", "group-b", "host-b", "10.0.0.2", 2, List.of("job-b"), 4, 0, 1L, 1L));
                }
                assertThatThrownBy(() -> transportA.registerNodeHeartbeat(
                        new io.github.atengk.job.core.model.WorkerNodeHeartbeat(
                                "shared-node-id-b", "group-a", "host-a", "10.0.0.9", 2, List.of("job-a"), 4, 0, 1L, 1L)))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(403);
                            assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                        });

                // 3c-4. 非法超长或含控制字符 nodeId 心跳 -> 400 INVALID_ARGUMENT（前置拦截，避免落库抛 500）
                assertThatThrownBy(() -> transportA.registerNodeHeartbeat(
                        new io.github.atengk.job.core.model.WorkerNodeHeartbeat(
                                "n".repeat(129), "group-a", "host-a", "10.0.0.9", 2, List.of("job-a"), 4, 0, 1L, 1L)))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(400);
                            assertThat(hte.errorCode()).isEqualTo("INVALID_ARGUMENT");
                        });
                assertThatThrownBy(() -> transportA.registerNodeHeartbeat(
                        new io.github.atengk.job.core.model.WorkerNodeHeartbeat(
                                "bad-node\nid", "group-a", "host-a", "10.0.0.9", 2, List.of("job-a"), 4, 0, 1L, 1L)))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> {
                            HttpTransportException hte = (HttpTransportException) ex;
                            assertThat(hte.httpStatus()).isEqualTo(400);
                            assertThat(hte.errorCode()).isEqualTo("INVALID_ARGUMENT");
                        });
            }

            // 3d. 原始报文篡改、过期时间戳重放与同 Nonce 重放均被 401 拒绝
            long nowMs = System.currentTimeMillis();
            String validBody = JSON.toJson(new ClaimBatchPayload("w-a", "group-a", List.of("job-a"), 1, 30_000L, 0L));
            byte[] validBytes = validBody.getBytes(StandardCharsets.UTF_8);
            String nonce = "fixed-nonce-" + UUID.randomUUID();
            String validSig = WorkerHmacSigner.sign(
                    secretA, "POST", WorkerProtocolPaths.CLAIM, nowMs, nonce, "group-a", validBytes);

            // 篡改请求体但复用原签名 -> 401 AUTH_INVALID_SIGNATURE
            String tamperedBody = JSON.toJson(new ClaimBatchPayload("w-evil", "group-a", List.of("job-a"), 1, 30_000L, 0L));
            HttpResponse<String> tamperedResp = postRaw(port, WorkerProtocolPaths.CLAIM, tamperedBody,
                    WorkerAuthHeaders.TIMESTAMP, String.valueOf(nowMs),
                    WorkerAuthHeaders.NONCE, nonce,
                    WorkerAuthHeaders.WORKER_GROUP, "group-a",
                    WorkerAuthHeaders.SIGNATURE, validSig);
            assertThat(tamperedResp.statusCode()).isEqualTo(401);
            assertThat(tamperedResp.body()).contains("AUTH_INVALID_SIGNATURE");

            // 首次合法请求成功 -> 200，紧接着重放同一 Nonce -> 401 AUTH_NONCE_REPLAYED
            HttpResponse<String> firstOk = postRaw(port, WorkerProtocolPaths.CLAIM, validBody,
                    WorkerAuthHeaders.TIMESTAMP, String.valueOf(nowMs),
                    WorkerAuthHeaders.NONCE, nonce,
                    WorkerAuthHeaders.WORKER_GROUP, "group-a",
                    WorkerAuthHeaders.SIGNATURE, validSig);
            assertThat(firstOk.statusCode()).isEqualTo(200);

            HttpResponse<String> replayResp = postRaw(port, WorkerProtocolPaths.CLAIM, validBody,
                    WorkerAuthHeaders.TIMESTAMP, String.valueOf(nowMs),
                    WorkerAuthHeaders.NONCE, nonce,
                    WorkerAuthHeaders.WORKER_GROUP, "group-a",
                    WorkerAuthHeaders.SIGNATURE, validSig);
            assertThat(replayResp.statusCode()).isEqualTo(401);
            assertThat(replayResp.body()).contains("AUTH_NONCE_REPLAYED");

            // 过期时间戳（早于 120s，超过 30s 窗口） -> 401 AUTH_TIMESTAMP_EXPIRED
            long expiredTs = nowMs - 120_000L;
            String expiredNonce = "expired-nonce-" + UUID.randomUUID();
            String expiredSig = WorkerHmacSigner.sign(
                    secretA, "POST", WorkerProtocolPaths.CLAIM, expiredTs, expiredNonce, "group-a", validBytes);
            HttpResponse<String> expiredResp = postRaw(port, WorkerProtocolPaths.CLAIM, validBody,
                    WorkerAuthHeaders.TIMESTAMP, String.valueOf(expiredTs),
                    WorkerAuthHeaders.NONCE, expiredNonce,
                    WorkerAuthHeaders.WORKER_GROUP, "group-a",
                    WorkerAuthHeaders.SIGNATURE, expiredSig);
            assertThat(expiredResp.statusCode()).isEqualTo(401);
            assertThat(expiredResp.body()).contains("AUTH_TIMESTAMP_EXPIRED");
        }
    }

    @Test
    void enforcesIdempotentReplayAndServerClockSovereigntyUnderSkewedWorkerClock() throws Exception {
        RecordingEventSinkConfig.EVENTS.clear();
        String dbUrl = "jdbc:h2:mem:worker_idem_clock_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext serverCtx = new SpringApplication(
                AtengJobServerApplication.class, RecordingEventSinkConfig.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=NONE"
        )) {
            int port = localPort(serverCtx);
            JobClient serverClient = serverCtx.getBean(JobClient.class);
            WorkerNodeStore workerNodeStore = serverCtx.getBean(WorkerNodeStore.class);
            Clock serverClock = serverCtx.getBean(Clock.class);

            serverClient.createDefinition(CreateJobDefinitionRequest.builder("idem-job", "idem-job")
                    .workerGroup("orders")
                    .maxRetries(2)
                    .alertFailureThreshold(1)
                    .build());

            // 1. 模拟 complete 首次落库后断网重发相同 Idempotency-Key -> 返回幂等成功且不重复发告警
            String execId1 = serverClient.enqueue(EnqueueRequest.immediate("idem-job", null));
            try (HttpPullTransport transport = new HttpPullTransport(HttpPullTransportConfig
                    .builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("orders")
                    .build())) {
                List<ClaimedExecution> claimed = transport.claimBatch(
                        "worker-idem", "orders", List.of("idem-job"), 1_000L, 61_000L, 1, 0L);
                assertThat(claimed).extracting(ClaimedExecution::id).containsExactly(execId1);

                CompleteExecutionPayload failPayload = new CompleteExecutionPayload(
                        execId1, "orders", "worker-idem", 1, JobExecutionStatus.FAILED,
                        null, "BIZ_ERR", "upstream timeout", null);
                String failJson = JSON.toJson(failPayload);
                String idemKey = "complete-replay-key-1";

                HttpResponse<String> firstComplete = postRaw(
                        port, WorkerProtocolPaths.COMPLETE, failJson, WorkerAuthHeaders.IDEMPOTENCY_KEY, idemKey);
                assertThat(firstComplete.statusCode()).isEqualTo(200);
                CompleteExecutionResponse firstResp = JSON.fromJson(firstComplete.body(), CompleteExecutionResponse.class);
                assertThat(firstResp.settled()).isTrue();
                assertThat(firstResp.idempotentReplay()).isFalse();

                long alertCountAfterFirst = RecordingEventSinkConfig.EVENTS.stream()
                        .filter(e -> e.executionId().equals(execId1) && e.type() == ExecutionEventType.ALERT_TRIGGERED)
                        .count();
                assertThat(alertCountAfterFirst).isEqualTo(1);

                // 断网重放完全相同终态请求 -> 幂等成功且绝不二次触发告警
                HttpResponse<String> replayComplete = postRaw(
                        port, WorkerProtocolPaths.COMPLETE, failJson, WorkerAuthHeaders.IDEMPOTENCY_KEY, idemKey);
                assertThat(replayComplete.statusCode()).isEqualTo(200);
                CompleteExecutionResponse replayResp = JSON.fromJson(replayComplete.body(), CompleteExecutionResponse.class);
                assertThat(replayResp.settled()).isTrue();
                assertThat(replayResp.idempotentReplay()).isTrue();
                long alertCountAfterReplay = RecordingEventSinkConfig.EVENTS.stream()
                        .filter(e -> e.executionId().equals(execId1) && e.type() == ExecutionEventType.ALERT_TRIGGERED)
                        .count();
                assertThat(alertCountAfterReplay).isEqualTo(1);

                // 失权僵尸节点以不同 leaseOwner 提交同一 executionId -> settled = false
                CompleteExecutionPayload zombiePayload = new CompleteExecutionPayload(
                        execId1, "orders", "zombie-worker", 1, JobExecutionStatus.FAILED,
                        null, "BIZ_ERR", "zombie", null);
                HttpResponse<String> zombieRespRaw = postRaw(
                        port, WorkerProtocolPaths.COMPLETE, JSON.toJson(zombiePayload),
                        WorkerAuthHeaders.IDEMPOTENCY_KEY, "zombie-key");
                CompleteExecutionResponse zombieResp = JSON.fromJson(zombieRespRaw.body(), CompleteExecutionResponse.class);
                assertThat(zombieResp.settled()).isFalse();

                // 同一节点在调度器超时回收（LEASE_EXPIRED）落定冷表后迟报业务失败（BIZ_ERR），绝不误判为幂等成功
                serverClient.createDefinition(CreateJobDefinitionRequest.builder("lease-expire-job", "lease-expire-job")
                        .workerGroup("orders")
                        .failoverMaxRetries(0)
                        .build());
                String expiredExecId = serverClient.enqueue(EnqueueRequest.immediate("lease-expire-job", null));
                List<ClaimedExecution> claimedExpired = transport.claimBatch(
                        "worker-zombie", "orders", List.of("lease-expire-job"), 1_000L, 2_000L, 1, 0L);
                assertThat(claimedExpired).extracting(ClaimedExecution::id).containsExactly(expiredExecId);
                // 服务端直接将租约扫过过期（failoverMaxRetries=0 -> FAILED/LEASE_EXPIRED，冷表保留原 lease_owner）
                serverCtx.getBean(io.github.atengk.job.core.store.JobExecutionStore.class)
                        .sweepExpiredLeases(serverClock.millis() + 10_000L, 50);
                assertThat(serverClient.findExecution(expiredExecId).orElseThrow().errorCode())
                        .isEqualTo("LEASE_EXPIRED");
                CompleteExecutionPayload lateFailedPayload = new CompleteExecutionPayload(
                        expiredExecId, "orders", "worker-zombie", 1, JobExecutionStatus.FAILED,
                        null, "BIZ_ERR", "late failure after lease expired", null);
                CompleteExecutionResponse lateResp = JSON.fromJson(
                        postRaw(port, WorkerProtocolPaths.COMPLETE, JSON.toJson(lateFailedPayload),
                                WorkerAuthHeaders.IDEMPOTENCY_KEY, "late-zombie-key").body(),
                        CompleteExecutionResponse.class);
                assertThat(lateResp.settled()).isFalse();

                // 1b. 校验带 outputJson 的完成记录同 Idempotency-Key 重放：同输出幂等成功，篡改输出拒绝重放（settled = false）
                String execIdOut = serverClient.enqueue(EnqueueRequest.immediate("idem-job", null));
                List<ClaimedExecution> claimedOut = transport.claimBatch(
                        "worker-idem", "orders", List.of("idem-job"), 1_000L, 61_000L, 1, 0L);
                assertThat(claimedOut).extracting(ClaimedExecution::id).containsExactly(execIdOut);

                String outIdemKey = "complete-output-replay-key-1";
                CompleteExecutionPayload okOutPayload = new CompleteExecutionPayload(
                        execIdOut, "orders", "worker-idem", 1, JobExecutionStatus.SUCCEEDED,
                        "ok", null, null, null, "{\"step\":1}");
                CompleteExecutionResponse outFirst = JSON.fromJson(
                        postRaw(port, WorkerProtocolPaths.COMPLETE, JSON.toJson(okOutPayload),
                                WorkerAuthHeaders.IDEMPOTENCY_KEY, outIdemKey).body(),
                        CompleteExecutionResponse.class);
                assertThat(outFirst.settled()).isTrue();
                assertThat(outFirst.idempotentReplay()).isFalse();

                CompleteExecutionResponse outSameReplay = JSON.fromJson(
                        postRaw(port, WorkerProtocolPaths.COMPLETE, JSON.toJson(okOutPayload),
                                WorkerAuthHeaders.IDEMPOTENCY_KEY, outIdemKey).body(),
                        CompleteExecutionResponse.class);
                assertThat(outSameReplay.settled()).isTrue();
                assertThat(outSameReplay.idempotentReplay()).isTrue();

                CompleteExecutionPayload tamperedOutPayload = new CompleteExecutionPayload(
                        execIdOut, "orders", "worker-idem", 1, JobExecutionStatus.SUCCEEDED,
                        "ok", null, null, null, "{\"step\":2}");
                CompleteExecutionResponse outTamperedReplay = JSON.fromJson(
                        postRaw(port, WorkerProtocolPaths.COMPLETE, JSON.toJson(tamperedOutPayload),
                                WorkerAuthHeaders.IDEMPOTENCY_KEY, outIdemKey).body(),
                        CompleteExecutionResponse.class);
                assertThat(outTamperedReplay.settled()).isFalse();
                assertThat(serverClient.findExecution(execIdOut).orElseThrow().outputJson())
                        .isEqualTo("{\"step\":1}");

                // 2. 模拟 retry 首次回拨后带相同 Idempotency-Key 断网重放 -> 幂等成功且 attempt 不重复递增
                String execId2 = serverClient.enqueue(EnqueueRequest.immediate("idem-job", null));
                List<ClaimedExecution> claimed2 = transport.claimBatch(
                        "worker-idem", "orders", List.of("idem-job"), 1_000L, 61_000L, 1, 0L);
                assertThat(claimed2).extracting(ClaimedExecution::id).containsExactly(execId2);

                RetryExecutionPayload retryPayload = new RetryExecutionPayload(
                        execId2, "orders", "worker-idem", 1, 10_000L, "TEMP", "temporary error", null);
                String retryJson = JSON.toJson(retryPayload);
                String retryIdemKey = "retry-replay-key-1";

                RetryExecutionResponse retry1 = JSON.fromJson(
                        postRaw(port, WorkerProtocolPaths.RETRY, retryJson,
                                WorkerAuthHeaders.IDEMPOTENCY_KEY, retryIdemKey).body(),
                        RetryExecutionResponse.class);
                assertThat(retry1.rescheduled()).isTrue();
                assertThat(retry1.idempotentReplay()).isFalse();

                RetryExecutionResponse retry2 = JSON.fromJson(
                        postRaw(port, WorkerProtocolPaths.RETRY, retryJson,
                                WorkerAuthHeaders.IDEMPOTENCY_KEY, retryIdemKey).body(),
                        RetryExecutionResponse.class);
                assertThat(retry2.rescheduled()).isTrue();
                assertThat(retry2.idempotentReplay()).isTrue();
                assertThat(serverClient.findExecution(execId2).orElseThrow().attempt()).isEqualTo(2);
            }

            // 3. 远程 Worker 本地时钟大幅偏移（慢 3 小时），验证 Server 写库租约、心跳与终态时间 100% 由 Server 时钟裁决
            Clock skewedWorkerClock = Clock.offset(Clock.systemUTC(), Duration.ofHours(-3));
            long beforeRunServerMs = serverClock.millis();
            String skewedExecId;

            try (HttpPullTransport skewedTransport = new HttpPullTransport(HttpPullTransportConfig
                    .builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("orders")
                    .build());
                 JobEngine skewedWorker = JobEngine.builder()
                         .clock(skewedWorkerClock)
                         .config(JobEngineConfig.builder()
                                 .nodeId("skewed-clock-worker")
                                 .workerGroup("orders")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .claimLongPollWait(Duration.ofSeconds(5))
                                 .pollMinBackoff(Duration.ofMillis(30))
                                 .pollMaxBackoff(Duration.ofMillis(80))
                                 .build())
                         .executionTransport(skewedTransport)
                         .jsonCodec(new DefaultJobJsonCodec())
                         .registerHandler(new SimpleJobHandler() {
                             @Override
                             public String name() {
                                 return "skewed-clock-job";
                             }

                             @Override
                             public String workerGroup() {
                                 return "orders";
                             }

                             @Override
                             public JobResult execute(JobContext context) {
                                 context.logInfo("running on skewed clock node");
                                 return JobResult.ok("skewed-ok");
                             }
                         })
                         .build()) {
                skewedWorker.start();
                skewedExecId = serverClient.enqueue(EnqueueRequest.immediate("skewed-clock-job", null));
                assertEventually(() -> serverClient.findExecution(skewedExecId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 5_000L);
            }

            long afterRunServerMs = serverClock.millis();
            JobExecution finished = serverClient.findExecution(skewedExecId).orElseThrow();
            assertThat(finished.startedAt()).isBetween(beforeRunServerMs - 5_000L, afterRunServerMs + 5_000L);
            assertThat(finished.finishedAt()).isBetween(beforeRunServerMs - 5_000L, afterRunServerMs + 5_000L);

            WorkerNodeInfo skewedNode = workerNodeStore.findByNodeId("skewed-clock-worker").orElseThrow();
            assertThat(skewedNode.lastHeartbeatAt()).isBetween(beforeRunServerMs - 5_000L, afterRunServerMs + 5_000L);
            assertThat(skewedNode.status()).isEqualTo(WorkerNodeStatus.OFFLINE);
        }
    }

    @Test
    void multiHubAutomaticFailoverWhenPrimaryServerStops() throws Exception {
        String sharedDbUrl = "jdbc:h2:mem:worker_dual_hub_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secret = "YOUR_DUAL_HUB_HMAC_SECRET_123456";

        ConfigurableApplicationContext hub1 = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + sharedDbUrl,
                "--ateng.job.node-id=hub-1",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.global-secret=" + secret
        );
        ConfigurableApplicationContext hub2 = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + sharedDbUrl,
                "--ateng.job.node-id=hub-2",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.global-secret=" + secret
        );
        try {
            int port1 = localPort(hub1);
            int port2 = localPort(hub2);
            JobClient hub1Client = hub1.getBean(JobClient.class);
            JobClient hub2Client = hub2.getBean(JobClient.class);
            AtomicInteger executedCount = new AtomicInteger(0);

            String multiUrls = "http://127.0.0.1:" + port1 + ",http://127.0.0.1:" + port2;
            HttpPullTransportConfig transportConfig = HttpPullTransportConfig.builder(multiUrls)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256(secret))
                    .connectTimeout(Duration.ofSeconds(2))
                    .requestTimeout(Duration.ofSeconds(5))
                    .circuitBreakerFailureThreshold(1)
                    .circuitBreakerOpenDuration(Duration.ofSeconds(30))
                    .build();

            try (HttpPullTransport transport = new HttpPullTransport(transportConfig);
                 JobEngine remoteWorker = JobEngine.builder()
                         .config(JobEngineConfig.builder()
                                 .nodeId("failover-remote-worker")
                                 .workerGroup("orders")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .claimLongPollWait(Duration.ofMillis(400))
                                 .pollMinBackoff(Duration.ofMillis(40))
                                 .pollMaxBackoff(Duration.ofMillis(120))
                                 .logBatchSize(1)
                                 .build())
                         .executionTransport(transport)
                         .jsonCodec(new DefaultJobJsonCodec())
                         .registerHandler(new SimpleJobHandler() {
                             @Override
                             public String name() {
                                 return "failover-job";
                             }

                             @Override
                             public String workerGroup() {
                                 return "orders";
                             }

                             @Override
                             public JobResult execute(JobContext context) {
                                 int seq = executedCount.incrementAndGet();
                                 context.logInfo("executed #" + seq);
                                 return JobResult.ok("run-" + seq);
                             }
                         })
                         .build()) {
                remoteWorker.start();

                // 1. 双中心均在线时跑通第一条任务
                String exec1 = hub1Client.enqueue(EnqueueRequest.immediate("failover-job", null));
                assertEventually(() -> hub2Client.findExecution(exec1)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 8_000L);

                // 2. 停掉第一台中心节点 hub1，验证远程节点自动切流至健康节点 hub2 继续拉取、上报日志与终态
                hub1.close();

                String exec2 = hub2Client.enqueue(EnqueueRequest.immediate("failover-job", null));
                String exec3 = hub2Client.enqueue(EnqueueRequest.immediate("failover-job", null));
                assertEventually(() -> hub2Client.findExecution(exec2)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 8_000L);
                assertEventually(() -> hub2Client.findExecution(exec3)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 8_000L);

                assertThat(transport.router().isCircuitOpen(URI.create("http://127.0.0.1:" + port1))).isTrue();
                assertThat(hub2Client.queryLogs(exec2, 1, 0L, 10)).isNotEmpty();
                assertThat(hub2Client.queryLogs(exec3, 1, 0L, 10)).isNotEmpty();
            }
        } finally {
            if (hub1.isActive()) {
                hub1.close();
            }
            if (hub2.isActive()) {
                hub2.close();
            }
        }
    }

    @Test
    void remoteHttpPullWorkersRegisterAndExecuteBroadcastJobEndToEnd() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_broadcast_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        Set<String> executedWorkers = ConcurrentHashMap.newKeySet();

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=NONE"
        )) {
            int port = localPort(serverCtx);
            JobClient serverClient = serverCtx.getBean(JobClient.class);
            JobDefinitionStore definitionStore = serverCtx.getBean(JobDefinitionStore.class);
            WorkerNodeStore workerNodeStore = serverCtx.getBean(WorkerNodeStore.class);

            HttpPullTransportConfig transportCfg = HttpPullTransportConfig.builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("cache")
                    .build();

            SimpleJobHandler broadcastHandler1 = new SimpleJobHandler() {
                @Override
                public String name() {
                    return "remote-cache-broadcast";
                }

                @Override
                public String workerGroup() {
                    return "cache";
                }

                @Override
                public ExecutionMode executionMode() {
                    return ExecutionMode.BROADCAST;
                }

                @Override
                public JobResult execute(JobContext context) {
                    executedWorkers.add("remote-bc-1");
                    return JobResult.ok("evicted-on-1");
                }
            };
            SimpleJobHandler broadcastHandler2 = new SimpleJobHandler() {
                @Override
                public String name() {
                    return "remote-cache-broadcast";
                }

                @Override
                public String workerGroup() {
                    return "cache";
                }

                @Override
                public ExecutionMode executionMode() {
                    return ExecutionMode.BROADCAST;
                }

                @Override
                public JobResult execute(JobContext context) {
                    executedWorkers.add("remote-bc-2");
                    return JobResult.ok("evicted-on-2");
                }
            };

            try (HttpPullTransport t1 = new HttpPullTransport(transportCfg);
                 HttpPullTransport t2 = new HttpPullTransport(transportCfg);
                 JobEngine w1 = JobEngine.builder()
                         .config(JobEngineConfig.builder()
                                 .nodeId("remote-bc-1")
                                 .workerGroup("cache")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .claimLongPollWait(Duration.ofSeconds(5))
                                 .pollMinBackoff(Duration.ofMillis(30))
                                 .pollMaxBackoff(Duration.ofMillis(80))
                                 .build())
                         .executionTransport(t1)
                         .jsonCodec(new DefaultJobJsonCodec())
                         .registerHandler(broadcastHandler1)
                         .build();
                 JobEngine w2 = JobEngine.builder()
                         .config(JobEngineConfig.builder()
                                 .nodeId("remote-bc-2")
                                 .workerGroup("cache")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .claimLongPollWait(Duration.ofSeconds(5))
                                 .pollMinBackoff(Duration.ofMillis(30))
                                 .pollMaxBackoff(Duration.ofMillis(80))
                                 .build())
                         .executionTransport(t2)
                         .jsonCodec(new DefaultJobJsonCodec())
                         .registerHandler(broadcastHandler2)
                         .build()) {
                w1.start();
                w2.start();

                // 1. 远程广播处理器通过 /internal/worker/register 自动上报为 BROADCAST 模式
                JobDefinition def = definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-cache-broadcast")
                        .orElseThrow();
                assertThat(def.executionMode()).isEqualTo(ExecutionMode.BROADCAST);

                // 等待两台纯远程 HTTP_PULL 节点全部心跳在线
                assertEventually(() -> workerNodeStore.findByNodeId("remote-bc-1")
                        .map(n -> n.status() == WorkerNodeStatus.ONLINE).orElse(false)
                        && workerNodeStore.findByNodeId("remote-bc-2")
                        .map(n -> n.status() == WorkerNodeStatus.ONLINE).orElse(false), 5_000L);

                // 2. 中心触发广播：两台远端节点分别拉取并完成各自子执行，父汇总原子收口为 SUCCEEDED
                JobExecution parent = serverClient.triggerDefinition("remote-cache-broadcast");
                assertThat(parent.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);

                assertEventually(() -> serverClient.findExecution(parent.id())
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 8_000L);

                JobExecution settledParent = serverClient.findExecution(parent.id()).orElseThrow();
                assertThat(settledParent.resultSummary()).contains("total=2", "succeeded=2", "failed=0", "cancelled=0");
                assertThat(executedWorkers).containsExactlyInAnyOrder("remote-bc-1", "remote-bc-2");
                assertThat(serverClient.findChildExecutions(parent.id()))
                        .hasSize(2)
                        .allMatch(c -> c.status() == JobExecutionStatus.SUCCEEDED);
                assertThat(definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-cache-broadcast")
                        .orElseThrow().runningCount()).isZero();
            }
        }
    }

    @Test
    void persistsRemoteStructuredOutputAndEnforcesServerSideOutputLimitOverHttpPull() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_output_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secret = "YOUR_OUTPUT_HMAC_SECRET_1234567890";

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-transport.max-output-bytes=128",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + secret
        )) {
            int port = localPort(serverCtx);
            JobClient serverClient = serverCtx.getBean(JobClient.class);

            HttpPullTransportConfig transportConfig = HttpPullTransportConfig.builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256(secret))
                    .build();

            try (HttpPullTransport remoteTransport = new HttpPullTransport(transportConfig);
                 JobEngine remoteWorker = JobEngine.builder()
                         .clock(Clock.systemUTC())
                         .config(JobEngineConfig.builder()
                                 .nodeId("remote-output-worker-1")
                                 .workerGroup("orders")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .retentionEnabled(false)
                                 // 故意在 Worker 端放宽至 1024 字节，验证中心 /internal/worker/complete 仍硬性拦截超限输出
                                 .maxOutputBytes(1024)
                                 .claimLongPollWait(Duration.ofSeconds(1))
                                 .pollMinBackoff(Duration.ofMillis(20))
                                 .pollMaxBackoff(Duration.ofMillis(60))
                                 .build())
                         .executionTransport(remoteTransport)
                         .jsonCodec(JSON)
                         .build()) {
                remoteWorker.registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "remote-output-ok";
                    }

                    @Override
                    public String workerGroup() {
                        return "orders";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok("远程导出完成", "{\"rows\":128,\"cursor\":\"p-3\"}");
                    }
                });
                remoteWorker.registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "remote-output-oversize";
                    }

                    @Override
                    public String workerGroup() {
                        return "orders";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok("超限输出", "{\"blob\":\"" + "k".repeat(200) + "\"}");
                    }
                });

                remoteWorker.start();
                assertEventually(() -> serverClient.findDefinition("remote-output-ok").isPresent()
                        && serverClient.findDefinition("remote-output-oversize").isPresent(), 5_000L);

                // 1. 合法结构化输出经 /internal/worker/complete 完整落盘并可读回
                String okExecId = serverClient.triggerDefinition("remote-output-ok").id();
                assertEventually(() -> serverClient.findExecution(okExecId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 8_000L);
                JobExecution okExec = serverClient.findExecution(okExecId).orElseThrow();
                assertThat(okExec.resultSummary()).isEqualTo("远程导出完成");
                assertThat(okExec.outputJson()).isEqualTo("{\"rows\":128,\"cursor\":\"p-3\"}");

                // 2. 超过中心 maxOutputBytes 上限时，/internal/worker/complete 返回 400 OUTPUT_LIMIT_EXCEEDED，
                //    远程 Worker 将该执行直接收口为 FAILED(OUTPUT_LIMIT_EXCEEDED) 且不写入截断残缺 JSON
                String overExecId = serverClient.triggerDefinition("remote-output-oversize").id();
                assertEventually(() -> serverClient.findExecution(overExecId)
                        .map(e -> e.status() == JobExecutionStatus.FAILED)
                        .orElse(false), 8_000L);
                JobExecution overExec = serverClient.findExecution(overExecId).orElseThrow();
                assertThat(overExec.errorCode()).isEqualTo(JobResult.ERROR_CODE_OUTPUT_LIMIT_EXCEEDED);
                assertThat(overExec.outputJson()).isNull();
                assertThat(serverClient.isExecutionActive(overExecId)).isFalse();
            }
        }
    }

    @Test
    void honorsRelaxedServerWorkerTransportMaxOutputBytesAboveDefaultSixtyFourKiB() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_output_relaxed_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secret = "YOUR_RELAXED_OUTPUT_HMAC_SECRET_1234";
        // 仅放宽中心 worker-transport.max-output-bytes 至 70000（> 默认 64 KiB），保持 ateng.job.worker.max-output-bytes 默认值
        String largeValidOutput = "{\"payload\":\"" + "a".repeat(66_000) + "\"}";

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-transport.max-output-bytes=70000",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + secret
        )) {
            int port = localPort(serverCtx);
            JobClient serverClient = serverCtx.getBean(JobClient.class);

            HttpPullTransportConfig transportConfig = HttpPullTransportConfig.builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256(secret))
                    .build();

            try (HttpPullTransport remoteTransport = new HttpPullTransport(transportConfig);
                 JobEngine remoteWorker = JobEngine.builder()
                         .clock(Clock.systemUTC())
                         .config(JobEngineConfig.builder()
                                 .nodeId("remote-output-relaxed-worker")
                                 .workerGroup("orders")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .retentionEnabled(false)
                                 .maxOutputBytes(70_000)
                                 .claimLongPollWait(Duration.ofSeconds(1))
                                 .pollMinBackoff(Duration.ofMillis(20))
                                 .pollMaxBackoff(Duration.ofMillis(60))
                                 .build())
                         .executionTransport(remoteTransport)
                         .jsonCodec(JSON)
                         .build()) {
                remoteWorker.registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "remote-output-66k";
                    }

                    @Override
                    public String workerGroup() {
                        return "orders";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok("66KB 结构化输出完成", largeValidOutput);
                    }
                });

                remoteWorker.start();
                assertEventually(() -> serverClient.findDefinition("remote-output-66k").isPresent(), 5_000L);

                String execId = serverClient.triggerDefinition("remote-output-66k").id();
                assertEventually(() -> serverClient.findExecution(execId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 8_000L);

                JobExecution finished = serverClient.findExecution(execId).orElseThrow();
                assertThat(finished.outputJson()).isEqualTo(largeValidOutput);
            }
        }
    }

    @Test
    void wakesLongPollingWorkerPromptlyWhenDelayedOneShotAndRetryBecomeDue() throws Exception {
        String dbUrl = "jdbc:h2:mem:http_pull_delayed_wake_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secret = "YOUR_DELAYED_WAKE_HMAC_SECRET_1234";

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.scheduler.scan-interval=100ms",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + secret
        )) {
            int port = localPort(serverCtx);
            JobClient serverClient = serverCtx.getBean(JobClient.class);
            WorkerLongPollClaimService longPollService = serverCtx.getBean(WorkerLongPollClaimService.class);

            CountDownLatch delayedExecuted = new CountDownLatch(1);
            AtomicInteger retryAttempts = new AtomicInteger(0);
            CountDownLatch retrySucceeded = new CountDownLatch(1);

            HttpPullTransportConfig transportConfig = HttpPullTransportConfig.builder("http://127.0.0.1:" + port)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256(secret))
                    .build();

            try (HttpPullTransport remoteTransport = new HttpPullTransport(transportConfig);
                 JobEngine remoteWorker = JobEngine.builder()
                         .clock(Clock.systemUTC())
                         .config(JobEngineConfig.builder()
                                 .nodeId("remote-delayed-wake-worker")
                                 .workerGroup("orders")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .consoleEnabled(false)
                                 .retentionEnabled(false)
                                 .claimLongPollWait(Duration.ofSeconds(15))
                                 .pollMinBackoff(Duration.ofMillis(30))
                                 .pollMaxBackoff(Duration.ofMillis(100))
                                 .heartbeatInterval(Duration.ofMillis(150))
                                 .shutdownTimeout(Duration.ofSeconds(5))
                                 .build())
                         .executionTransport(remoteTransport)
                         .jsonCodec(JSON)
                         .build()) {
                remoteWorker.registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "remote-delayed-order-close";
                    }

                    @Override
                    public String workerGroup() {
                        return "orders";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        delayedExecuted.countDown();
                        return JobResult.ok("closed");
                    }
                });
                remoteWorker.registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "remote-delayed-retry";
                    }

                    @Override
                    public String workerGroup() {
                        return "orders";
                    }

                    @Override
                    public int maxRetries() {
                        return 1;
                    }

                    @Override
                    public long retryBackoffMs() {
                        return 600L;
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        if (retryAttempts.incrementAndGet() == 1) {
                            return JobResult.failed("TRANSIENT", "首次模拟失败以触发退避重试");
                        }
                        retrySucceeded.countDown();
                        return JobResult.ok("retried-ok");
                    }
                });

                remoteWorker.start();
                assertEventually(() -> serverClient.findDefinition("remote-delayed-order-close").isPresent(), 5_000L);
                assertEventually(() -> serverClient.findDefinition("remote-delayed-retry").isPresent(), 5_000L);

                // 1. 等待远程 Worker 挂起在 15s 长轮询窗口内，再投递 800ms 延迟 ONE_SHOT（无任何 Cron 蹭醒）
                assertEventually(() -> longPollService.activeLongPollCount() >= 1, 5_000L);
                long delayMs = 800L;
                long enqueueStartMs = System.currentTimeMillis();
                String delayedExecId = serverClient.enqueue(EnqueueRequest.builder("remote-delayed-order-close")
                        .delay(Duration.ofMillis(delayMs))
                        .bizKey("delayed-ord-1")
                        .build());

                // 到期后必须在 4 秒内唤醒并完成（绝不能拖满 15s 的 long-poll-wait）
                assertThat(delayedExecuted.await(4, TimeUnit.SECONDS))
                        .as("延迟 ONE_SHOT 任务到期后应及时唤醒挂起中的 HTTP_PULL 长轮询，而非卡满 15s long-poll-wait")
                        .isTrue();
                long totalElapsedMs = System.currentTimeMillis() - enqueueStartMs;
                assertThat(totalElapsedMs).isGreaterThanOrEqualTo(delayMs - 100L).isLessThan(4_000L);
                assertEventually(() -> serverClient.findExecution(delayedExecId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED)
                        .orElse(false), 3_000L);

                // 2. 验证失败退避 RETRY 任务在退避到期后同样主动唤醒长轮询，而非卡满 15s
                assertEventually(() -> longPollService.activeLongPollCount() >= 1, 5_000L);
                String retryExecId = serverClient.enqueue(EnqueueRequest.immediate("remote-delayed-retry", null));
                assertThat(retrySucceeded.await(5, TimeUnit.SECONDS))
                        .as("失败退避 RETRY 任务到期后应及时唤醒挂起中的 HTTP_PULL 长轮询")
                        .isTrue();
                assertEventually(() -> serverClient.findExecution(retryExecId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED && e.attempt() == 2)
                        .orElse(false), 3_000L);
            }
        }
    }

    private static int localPort(ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
    }

    private static HttpResponse<String> getRaw(int port, String path, String... headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return RAW_HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> postRaw(int port, String path, String jsonBody, String... headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json; charset=UTF-8");
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return RAW_HTTP.send(
                builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static List<String> readSseUntilEnd(int port, String consoleToken, String executionId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/executions/" + executionId + "/logs/stream"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + consoleToken)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<InputStream> response = RAW_HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            boolean sawEndEvent = false;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (line.equals("event:end") || line.equals("event: end")) {
                    sawEndEvent = true;
                } else if (sawEndEvent && line.isEmpty()) {
                    break;
                }
            }
        }
        return lines;
    }

    private static void assertEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).as("未在 %dms 内达到预期条件", timeoutMs).isTrue();
    }
}
