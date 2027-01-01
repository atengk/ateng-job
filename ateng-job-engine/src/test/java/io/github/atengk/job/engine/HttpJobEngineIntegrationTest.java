package io.github.atengk.job.engine;

import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.http.HttpJobConfig;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.http.HttpJobParams;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.http.JsonPathAssertion;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.security.SsrfBlockedException;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.core.security.SsrfPolicy;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRunStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 1 {@code HttpJob}（{@code ateng.http}）完整引擎与 H2 数据库集成测试：
 * 覆盖无脏定义自动写入、{@code ${ENV_VAR}} 落库快照与日志零泄露、业务失败自动退避重试、
 * SSRF 短路零重试、协作式取消中止在途 HTTP 请求以及独立出口 {@code WorkerGroup} 物理隔离。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class HttpJobEngineIntegrationTest {

    private final List<HttpServer> startedServers = new ArrayList<>();

    @AfterEach
    void cleanupServers() {
        for (HttpServer server : startedServers) {
            server.stop(0);
        }
        startedServers.clear();
    }

    @Test
    void executesHttpJobWithRetryZeroSecretLeakAndSkipsAutoDummyDefinition() throws Exception {
        String bearerSecret = "ENGINE_SECRET_TOKEN_9941";
        String apiKeySecret = "ENGINE_API_KEY_4412";
        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<String> receivedAuth = new AtomicReference<>();

        HttpServer server = startServer(exchange -> {
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            int attempt = callCount.incrementAndGet();
            if (attempt == 1) {
                writeResponse(exchange, 503, "application/json", "{\"status\":\"BUSY\"}");
            } else {
                writeResponse(exchange, 200, "application/json",
                        "{\"code\":0,\"status\":\"OK\",\"items\":[{\"id\":\"o-1\"},{\"id\":\"o-2\"}]}");
            }
        });

        JdbcDataSource ds = newH2DataSource();
        HttpJobHandler httpJob = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .envLookup(Map.of(
                        "ATENG_JOB_HTTP_SECRET_BEARER", bearerSecret,
                        "ATENG_JOB_HTTP_SECRET_API_KEY", apiKeySecret
                )::get)
                .build());

        try (JobEngine engine = buildEngine(ds, "node-http-1", "default", true, httpJob)) {
            engine.start();

            // 1. 内置模板处理器启动期不自动写入空白 ateng.http 脏定义
            assertThat(engine.definitionStore().findByKey(TenantScope.DEFAULT_ID, HttpJobHandler.HANDLER_NAME))
                    .isEmpty();

            // 2. 通过 JobClient 动态创建具名 HttpJob 定义并触发（验证第 1 次 503 退避重试，第 2 次 200+断言通过）
            HttpJobParams params = HttpJobParams.builder(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/sync")
                    .method("POST")
                    .headers(Map.of(
                            "Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_BEARER}",
                            "X-Api-Key", "${ATENG_JOB_HTTP_SECRET_API_KEY}",
                            "X-App", "orders"
                    ))
                    .queryParams(Map.of("token", "${ATENG_JOB_HTTP_SECRET_API_KEY}", "batch", "2026"))
                    .body("{\"mode\":\"delta\"}")
                    .assertions(List.of(
                            JsonPathAssertion.of("$.code", "==", 0),
                            JsonPathAssertion.of("$.status", "==", "OK"),
                            JsonPathAssertion.of("$.items.length()", "==", 2)
                    ))
                    .build();

            JobClient client = engine.client();
            JobJsonCodec codec = new DefaultJobJsonCodec();
            JobDefinition created = client.createDefinition(
                    CreateJobDefinitionRequest.builder("orders-http-sync", HttpJobHandler.HANDLER_NAME)
                            .workerGroup("default")
                            .triggerType(TriggerType.MANUAL)
                            .defaultParams(codec.toJson(params))
                            .maxRetries(2)
                            .retryBackoffMs(100L)
                            .build()
            );

            JobExecution triggered = client.triggerDefinition(TriggerJobRequest.builder("orders-http-sync").build());
            JobExecution terminal = awaitTerminal(engine, triggered.id(), Duration.ofSeconds(10));

            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.attempt()).isEqualTo(2);
            assertThat(callCount.get()).isEqualTo(2);
            assertThat(receivedAuth.get()).isEqualTo("Bearer " + bearerSecret);

            // 3. 核验持久化定义、执行快照与全量结构化日志（attempt 1 + attempt 2）均不含任何明文凭证且敏感头脱敏为 ***
            JobDefinition persistedDef = engine.definitionStore()
                    .findByKey(TenantScope.DEFAULT_ID, created.definitionKey()).orElseThrow();
            assertThat(persistedDef.defaultParams())
                    .contains("${ATENG_JOB_HTTP_SECRET_BEARER}")
                    .contains("${ATENG_JOB_HTTP_SECRET_API_KEY}")
                    .doesNotContain(bearerSecret)
                    .doesNotContain(apiKeySecret);
            assertThat(terminal.paramsSnapshot())
                    .contains("${ATENG_JOB_HTTP_SECRET_BEARER}")
                    .doesNotContain(bearerSecret)
                    .doesNotContain(apiKeySecret);

            List<ExecutionLogEntry> logs = new ArrayList<>();
            logs.addAll(engine.logStore().query(terminal.id(), 1, 0L, 500));
            logs.addAll(engine.logStore().query(terminal.id(), 2, 0L, 500));
            assertThat(logs).isNotEmpty();
            String allLogs = logs.stream().map(ExecutionLogEntry::message)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(allLogs)
                    .doesNotContain(bearerSecret)
                    .doesNotContain(apiKeySecret)
                    .contains("Authorization=***")
                    .contains("X-Api-Key=***")
                    .contains("token=***");
        }
    }

    @Test
    void ssrfBlockedFailsFastWithoutBurningRetriesAndCooperativeCancelStopsInFlightHttpCall() throws Exception {
        CountDownLatch slowArrived = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        HttpServer slowServer = startServer(exchange -> {
            slowArrived.countDown();
            try {
                releaseSlow.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            writeResponse(exchange, 200, "application/json", "{\"ok\":true}");
        });

        JdbcDataSource ds = newH2DataSource();
        // 仅放行 127.0.0.1（用于测试取消），保持云元数据与 10.0.0.0/8 严格阻断
        HttpJobHandler httpJob = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .defaultReadTimeout(Duration.ofSeconds(15))
                .build());

        try (JobEngine engine = buildEngine(ds, "node-http-2", "default", true, httpJob)) {
            engine.start();
            JobClient client = engine.client();
            JobJsonCodec codec = new DefaultJobJsonCodec();

            // 1. SSRF 阻断云元数据（即便配置了 maxRetries=3 也必须短路，仅执行 1 次即 FAILED）
            client.createDefinition(CreateJobDefinitionRequest.builder("ssrf-meta-attack", HttpJobHandler.HANDLER_NAME)
                    .workerGroup("default")
                    .triggerType(TriggerType.MANUAL)
                    .defaultParams(codec.toJson(HttpJobParams.get("http://169.254.169.254/latest/meta-data/")))
                    .maxRetries(3)
                    .retryBackoffMs(50L)
                    .build());
            JobExecution ssrfTriggered = client.triggerDefinition(TriggerJobRequest.builder("ssrf-meta-attack").build());
            JobExecution ssrfExec = awaitTerminal(engine, ssrfTriggered.id(), Duration.ofSeconds(8));

            assertThat(ssrfExec.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(ssrfExec.attempt()).isEqualTo(1);
            assertThat(ssrfExec.errorCode()).isEqualTo(SsrfBlockedException.ERROR_CODE);

            // 2. 在途慢请求收到协作式取消后快速中止并转入 CANCELLED
            client.createDefinition(CreateJobDefinitionRequest.builder("slow-http-cancel", HttpJobHandler.HANDLER_NAME)
                    .workerGroup("default")
                    .triggerType(TriggerType.MANUAL)
                    .defaultParams(codec.toJson(HttpJobParams.get(
                            "http://127.0.0.1:" + slowServer.getAddress().getPort() + "/slow")))
                    .build());
            JobExecution cancelTriggered = client.triggerDefinition(TriggerJobRequest.builder("slow-http-cancel").build());
            assertThat(slowArrived.await(5, TimeUnit.SECONDS)).isTrue();

            client.cancelById(cancelTriggered.id());
            JobExecution cancelledExec = awaitTerminal(engine, cancelTriggered.id(), Duration.ofSeconds(8));
            assertThat(cancelledExec.status()).isEqualTo(JobExecutionStatus.CANCELLED);
        } finally {
            releaseSlow.countDown();
        }
    }

    @Test
    void isolatesHttpJobExecutionToDedicatedEgressWorkerGroup() throws Exception {
        AtomicInteger serverHits = new AtomicInteger();
        HttpServer server = startServer(exchange -> {
            serverHits.incrementAndGet();
            writeResponse(exchange, 200, "application/json", "{\"egress\":\"ok\"}");
        });

        JdbcDataSource ds = newH2DataSource();
        HttpJobHandler egressHandler = new HttpJobHandler(HttpJobConfig.builder()
                .workerGroup("http-egress")
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .build());

        // 普通业务节点不注册 HttpJob；独立出口节点仅负责 http-egress 工作组
        try (JobEngine appNode = buildEngine(ds, "app-node-1", "default", true, null);
             JobEngine egressNode = buildEngine(ds, "egress-node-1", "http-egress", false, egressHandler)) {
            appNode.start();
            egressNode.start();

            JobClient client = appNode.client();
            JobJsonCodec codec = new DefaultJobJsonCodec();
            client.createDefinition(CreateJobDefinitionRequest.builder("egress-webhook", HttpJobHandler.HANDLER_NAME)
                    .workerGroup("http-egress")
                    .triggerType(TriggerType.MANUAL)
                    .defaultParams(codec.toJson(HttpJobParams.builder(
                                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook")
                            .assertions(List.of(JsonPathAssertion.of("$.egress", "==", "ok")))
                            .build()))
                    .build());

            JobExecution triggered = client.triggerDefinition(TriggerJobRequest.builder("egress-webhook").build());
            JobExecution terminal = awaitTerminal(appNode, triggered.id(), Duration.ofSeconds(8));

            assertThat(terminal.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(terminal.workerGroup()).isEqualTo("http-egress");
            assertThat(terminal.leaseOwner()).isEqualTo("egress-node-1");
            assertThat(serverHits.get()).isEqualTo(1);
        }
    }

    @Test
    void blocksNonAllowlistedEnvVarWithoutRetriesAndBlocksWorkflowSecondOrderPlaceholderInjection() throws Exception {
        AtomicInteger serverHits = new AtomicInteger();
        AtomicReference<String> lastQuery = new AtomicReference<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        HttpServer server = startServer(exchange -> {
            serverHits.incrementAndGet();
            lastQuery.set(exchange.getRequestURI().getRawQuery());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            writeResponse(exchange, 200, "application/json", "{\"ok\":true}");
        });

        JdbcDataSource ds = newH2DataSource();
        HttpJobHandler httpJob = new HttpJobHandler(HttpJobConfig.builder()
                .ssrfGuard(new SsrfGuard(SsrfPolicy.builder().allowHost("127.0.0.1").build()))
                .envLookup(Map.of(
                        "ATENG_JOB_HTTP_SECRET_ERP", "SECRET_ERP_TOKEN_2027",
                        "SPRING_DATASOURCE_PASSWORD", "SUPER_SECRET_DB_PWD"
                )::get)
                .build());

        try (JobEngine engine = buildEngine(ds, "node-http-sec", "default", true, httpJob)) {
            engine.start();
            JobClient client = engine.client();
            WorkflowClient wfClient = engine.workflowClient();
            JobJsonCodec codec = new DefaultJobJsonCodec();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";

            // 1. 非白名单环境变量占位符短路失败（配置 maxRetries=3 也仅执行 1 次，且不触达远端）
            client.createDefinition(CreateJobDefinitionRequest.builder("http-blocked-env", HttpJobHandler.HANDLER_NAME)
                    .workerGroup("default")
                    .triggerType(TriggerType.MANUAL)
                    .defaultParams(codec.toJson(HttpJobParams.builder(baseUrl)
                            .queryParams(Map.of("pw", "${SPRING_DATASOURCE_PASSWORD}"))
                            .build()))
                    .maxRetries(3)
                    .retryBackoffMs(50L)
                    .build());
            JobExecution blockedTrig = client.triggerDefinition(TriggerJobRequest.builder("http-blocked-env").build());
            JobExecution blockedTerminal = awaitTerminal(engine, blockedTrig.id(), Duration.ofSeconds(8));
            assertThat(blockedTerminal.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(blockedTerminal.attempt()).isEqualTo(1);
            assertThat(blockedTerminal.errorCode()).isEqualTo(HttpSecretProtector.ENV_VAR_NOT_ALLOWED_ERROR_CODE);
            assertThat(serverHits.get()).isZero();

            // 2. 创建合法 HttpJob 定义（带默认白名单占位符）
            client.createDefinition(CreateJobDefinitionRequest.builder("http-erp-callback", HttpJobHandler.HANDLER_NAME)
                    .workerGroup("default")
                    .triggerType(TriggerType.MANUAL)
                    .defaultParams(codec.toJson(HttpJobParams.builder(baseUrl)
                            .headers(Map.of("Authorization", "Bearer ${ATENG_JOB_HTTP_SECRET_ERP}"))
                            .build()))
                    .build());

            // 3. 工作流 TASK 节点带 paramsTemplate：注入形如 "${ATENG_JOB_HTTP_SECRET_ERP}" 时在派发前即硬阻断
            String tpl = "{\"url\":\"" + baseUrl + "\",\"queryParams\":{\"tag\":\"${workflow.input.tag}\"}}";
            WorkflowDag templatedDag = new WorkflowDag(
                    List.of(WorkflowDagNode.taskBuilder("call_http", "http-erp-callback").paramsTemplate(tpl).build()),
                    List.of()
            );
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-http-templated")
                    .dag(templatedDag)
                    .triggerType(TriggerType.MANUAL)
                    .build());

            String injectedRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-http-templated")
                    .input(Map.of("tag", "${ATENG_JOB_HTTP_SECRET_ERP}"))
                    .build());
            WorkflowRunDetail injectedDetail = awaitWorkflowTerminal(wfClient, injectedRunId, Duration.ofSeconds(8));
            assertThat(injectedDetail.run().status()).isEqualTo(WorkflowRunStatus.FAILED);
            WorkflowNodeRun failedNode = injectedDetail.nodes().get(0);
            assertThat(failedNode.status()).isEqualTo(WorkflowNodeRunStatus.FAILED);
            assertThat(failedNode.errorCode()).isEqualTo(JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR);
            assertThat(failedNode.executionId()).isNull();
            assertThat(serverHits.get()).isZero();

            // 4. 同一工作流传入普通业务参数（不含 ${ENV_VAR}）正常执行成功
            String normalRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-http-templated")
                    .input(Map.of("tag", "batch-2027"))
                    .build());
            WorkflowRunDetail normalDetail = awaitWorkflowTerminal(wfClient, normalRunId, Duration.ofSeconds(8));
            assertThat(normalDetail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            assertThat(serverHits.get()).isEqualTo(1);
            assertThat(lastQuery.get()).isEqualTo("tag=batch-2027");

            // 5. 未声明 paramsTemplate 的工作流 HttpJob 节点安全继承 JobDefinition.defaultParams 中的受控密钥
            WorkflowDag inheritDag = new WorkflowDag(
                    List.of(WorkflowDagNode.task("call_default", "http-erp-callback")),
                    List.of()
            );
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-http-inherit")
                    .dag(inheritDag)
                    .triggerType(TriggerType.MANUAL)
                    .build());
            String inheritRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-http-inherit").build());
            WorkflowRunDetail inheritDetail = awaitWorkflowTerminal(wfClient, inheritRunId, Duration.ofSeconds(8));
            assertThat(inheritDetail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            assertThat(serverHits.get()).isEqualTo(2);
            assertThat(lastAuth.get()).isEqualTo("Bearer SECRET_ERP_TOKEN_2027");
        }
    }

    private JobEngine buildEngine(JdbcDataSource ds,
                                  String nodeId,
                                  String workerGroup,
                                  boolean schedulerEnabled,
                                  HttpJobHandler httpJobHandler) {
        ConnectionProvider cp = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(cp);
        Clock clock = Clock.systemUTC();
        new JdbcSchemaMigrator(cp, dialect, clock).migrate();

        JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(cp, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(cp, dialect, jsonCodec);
        JdbcJobLogStore logStore = new JdbcJobLogStore(cp, dialect);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(cp, jsonCodec);
        JdbcRetentionStore retentionStore = new JdbcRetentionStore(cp, dialect);
        JdbcWorkflowDefinitionStore wfDefStore = new JdbcWorkflowDefinitionStore(cp, dialect, jsonCodec);
        JdbcWorkflowRevisionStore wfRevStore = new JdbcWorkflowRevisionStore(cp, dialect);
        JdbcWorkflowRunStore wfRunStore = new JdbcWorkflowRunStore(cp, dialect, jsonCodec, clock);
        DirectJdbcTransport transport = new DirectJdbcTransport(cp, dialect, logStore, jsonCodec);
        ScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();

        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId(nodeId)
                .workerGroup(workerGroup)
                .schedulerEnabled(schedulerEnabled)
                .workerEnabled(true)
                .retentionEnabled(false)
                .schedulerScanInterval(Duration.ofMillis(50))
                .pollMinBackoff(Duration.ofMillis(50))
                .pollMaxBackoff(Duration.ofMillis(150))
                .heartbeatInterval(Duration.ofMillis(150))
                .logFlushInterval(Duration.ofMillis(50))
                .build();

        JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(cfg)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(nodeStore)
                .retentionStore(retentionStore)
                .workflowDefinitionStore(wfDefStore)
                .workflowRevisionStore(wfRevStore)
                .workflowRunStore(wfRunStore)
                .executionTransport(transport)
                .wakeupNotifier(wakeup)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .build();
        if (httpJobHandler != null) {
            engine.registerHandler(httpJobHandler);
        }
        return engine;
    }

    private static JobExecution awaitTerminal(JobEngine engine, String executionId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution exec = engine.executionStore().findById(executionId).orElseThrow();
            if (exec.status().isTerminal()) {
                return exec;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("等待执行进入终态超时: executionId=" + executionId);
    }

    private static WorkflowRunDetail awaitWorkflowTerminal(WorkflowClient client, String runId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            WorkflowRunDetail detail = client.findWorkflowRunDetail(runId).orElseThrow();
            if (detail.run().status().isTerminal()) {
                return detail;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("等待工作流进入终态超时: runId=" + runId);
    }

    private static JdbcDataSource newH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:httpjob_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private HttpServer startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        startedServers.add(server);
        return server;
    }

    private static void writeResponse(com.sun.net.httpserver.HttpExchange exchange,
                                      int status,
                                      String contentType,
                                      String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
