package io.github.atengk.job.transport.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import io.github.atengk.job.transport.http.protocol.WorkerErrorResponse;
import io.github.atengk.job.transport.http.protocol.WorkerHmacSigner;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientWorkflowProtocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link HttpWorkflowClient} 纯单元测试：通过本地可控 {@link HttpServer} 验证全部工作流远程端点、
 * 连接池与熔断器共享、HMAC 签名校验、领域异常还原（400/404/409）及非同事务超时引导提示。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class HttpWorkflowClientTest {

    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    @Test
    void executesAllRemoteWorkflowOperationsWithSharedTransportAndHmacSigning() throws Exception {
        String secret = "YOUR_WORKFLOW_CLIENT_HMAC_SECRET_1234";
        Map<String, String> recordedBodies = new ConcurrentHashMap<>();
        WorkflowDag dag = sampleDag();
        WorkflowDefinition workflow = sampleWorkflow(dag);
        WorkflowRevision revision = sampleRevision(workflow);
        WorkflowRun run = sampleRun(workflow, "run-1", null);
        WorkflowNodeRun nodeRun = sampleNodeRun("run-1");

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
                recordedBodies.put(path, new String(body, StandardCharsets.UTF_8));

                switch (path) {
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_CREATE,
                            WorkerProtocolPaths.CLIENT_WORKFLOW_UPDATE,
                            WorkerProtocolPaths.CLIENT_WORKFLOW_SAVE_OR_UPDATE,
                            WorkerProtocolPaths.CLIENT_WORKFLOW_SET_ENABLED -> writeJson(exchange, 200, workflow);
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_DELETE -> {
                        exchange.sendResponseHeaders(204, -1);
                        exchange.close();
                    }
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_GET,
                            WorkerProtocolPaths.CLIENT_WORKFLOW_GET_BY_ID ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowLookupResponse(true, workflow));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_LIST ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowListResponse(List.of(workflow)));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_QUERY ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.QueryWorkflowsResponse(
                                    List.of(workflow), 1L, 1, 20));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_VALIDATE_DAG -> writeJson(exchange, 200, dag);
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_QUERY ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.QueryWorkflowRevisionsResponse(
                                    List.of(revision), 1L, 1, 20));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_GET ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowRevisionLookupResponse(true, revision));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_LIST ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowRevisionListResponse(List.of(revision)));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_ROLLBACK ->
                            writeJson(exchange, 200, new RollbackWorkflowResult(workflow, revision));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_TRIGGER ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.TriggerWorkflowResponse("run-1"));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_GET ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowRunLookupResponse(true, run));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_DETAIL ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowRunDetailLookupResponse(
                                    true, new WorkflowRunDetail(run, List.of(nodeRun))));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_NODES ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.WorkflowNodeRunListResponse(List.of(nodeRun)));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_QUERY ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.QueryWorkflowRunsResponse(
                                    List.of(run), 1L, 1, 20));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_CANCEL ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.CancelWorkflowRunResponse(
                                    CancelResult.CANCEL_REQUESTED));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_CANCEL_BY_BIZ_KEY ->
                            writeJson(exchange, 200, new ClientWorkflowProtocol.CancelWorkflowRunResponse(
                                    CancelResult.CANCELLED_IMMEDIATELY));
                    case WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_RESUME ->
                            writeJson(exchange, 200, sampleRun(workflow, "run-2", "run-1"));
                    default -> writeJson(exchange, 404, new WorkerErrorResponse(404, "NOT_FOUND", "unknown", path));
                }
            });
            server.start();

            HttpPullTransportConfig config = HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + server.getAddress().getPort())
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", secret))
                    .build();

            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                HttpWorkflowClient client = HttpWorkflowClient.sharingTransport(transport);
                assertThat(client.httpClient()).isSameAs(transport.httpClient());
                assertThat(client.router()).isSameAs(transport.router());

                assertThat(client.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-orders")
                        .dag(dag).build()).workflowKey()).isEqualTo("wf-orders");
                assertThat(client.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("wf-orders", 0L)
                        .displayName("更新名称").build()).workflowKey()).isEqualTo("wf-orders");
                assertThat(client.saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest.builder("wf-orders")
                        .dag(dag).build()).workflowKey()).isEqualTo("wf-orders");
                assertThat(client.enableWorkflow("wf-orders").enabled()).isTrue();
                assertThat(client.disableWorkflow("wf-orders").enabled()).isTrue();
                assertThat(client.findWorkflow("wf-orders")).isPresent();
                assertThat(client.findWorkflowById("wf-id-1")).isPresent();
                assertThat(client.listWorkflows()).hasSize(1);
                assertThat(client.listAllWorkflows()).hasSize(1);
                PageResult<WorkflowDefinition> wfPage = client.queryWorkflows(
                        WorkflowDefinitionQuery.ofTenant("default", 1, 20));
                assertThat(wfPage.total()).isEqualTo(1L);
                assertThat(client.validateDag(JSON.toJson(dag)).nodes()).hasSize(1);

                assertThat(client.queryWorkflowRevisions("wf-orders", 1, 10).items()).hasSize(1);
                assertThat(client.findWorkflowRevision("wf-orders", 1L)).isPresent();
                assertThat(client.listWorkflowRevisions("wf-orders")).hasSize(1);
                assertThat(client.rollbackWorkflow(RollbackWorkflowDefinitionRequest.builder("wf-orders", 1L).build())
                        .workflow().workflowKey()).isEqualTo("wf-orders");

                String runId = client.triggerWorkflow(TriggerWorkflowRequest.builder("wf-orders")
                        .input(Map.of("orderNo", "ORD-1"))
                        .delay(Duration.ofSeconds(10))
                        .bizKey("biz-wf-1")
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build());
                assertThat(runId).isEqualTo("run-1");
                ClientWorkflowProtocol.TriggerWorkflowPayload sentTrigger = JSON.fromJson(
                        recordedBodies.get(WorkerProtocolPaths.CLIENT_WORKFLOW_TRIGGER),
                        ClientWorkflowProtocol.TriggerWorkflowPayload.class);
                assertThat(sentTrigger.inputSpecified()).isTrue();
                assertThat(sentTrigger.inputJson()).contains("ORD-1");
                assertThat(sentTrigger.delayMs()).isEqualTo(10_000L);

                assertThat(client.findWorkflowRun("run-1")).isPresent();
                assertThat(client.findWorkflowRunDetail("run-1")).isPresent()
                        .get().satisfies(d -> assertThat(d.nodes()).hasSize(1));
                assertThat(client.listWorkflowNodeRuns("run-1")).hasSize(1);
                assertThat(client.queryWorkflowRuns(WorkflowRunQuery.ofTenant("default", 1, 20)).total())
                        .isEqualTo(1L);
                assertThat(client.cancelWorkflowRun("run-1")).isEqualTo(CancelResult.CANCEL_REQUESTED);
                assertThat(client.cancelWorkflowRunByBizKey("wf-orders", "biz-wf-1"))
                        .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);

                WorkflowRun resumed = client.resumeWorkflowRun(ResumeWorkflowRequest.builder("run-1")
                        .fromNodeId("step-a")
                        .input(null)
                        .build());
                assertThat(resumed.id()).isEqualTo("run-2");
                assertThat(resumed.resumedFromRunId()).isEqualTo("run-1");
                ClientWorkflowProtocol.ResumeWorkflowPayload sentResume = JSON.fromJson(
                        recordedBodies.get(WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_RESUME),
                        ClientWorkflowProtocol.ResumeWorkflowPayload.class);
                assertThat(sentResume.fromNodeIds()).containsExactly("step-a");
                assertThat(sentResume.inputOverridden()).isTrue();
                assertThat(sentResume.inputJson()).isNull();

                client.deleteWorkflow("wf-orders");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void translatesDomainExceptionsAndAppendsNonTransactionalGuidanceOnTimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        try {
            server.createContext(WorkerProtocolPaths.CLIENT_WORKFLOW_VALIDATE_DAG, ex ->
                    writeJson(ex, 400, new WorkerErrorResponse(
                            400, "WORKFLOW_DAG_CYCLE", "检测到环路", WorkerProtocolPaths.CLIENT_WORKFLOW_VALIDATE_DAG)));
            server.createContext(WorkerProtocolPaths.CLIENT_WORKFLOW_DELETE, ex ->
                    writeJson(ex, 404, new WorkerErrorResponse(
                            404, "NOT_FOUND", "工作流不存在", WorkerProtocolPaths.CLIENT_WORKFLOW_DELETE)));
            server.createContext(WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_RESUME, ex ->
                    writeJson(ex, 409, new WorkerErrorResponse(
                            409, "WORKFLOW_NOT_RESUMABLE", "不可续跑", WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_RESUME)));
            server.createContext(WorkerProtocolPaths.CLIENT_WORKFLOW_GET, ex ->
                    writeJson(ex, 403, new WorkerErrorResponse(
                            403, "WORKER_GROUP_FORBIDDEN", "跨组越权", WorkerProtocolPaths.CLIENT_WORKFLOW_GET)));
            server.createContext(WorkerProtocolPaths.CLIENT_WORKFLOW_TRIGGER, ex -> {
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                writeJson(ex, 200, new ClientWorkflowProtocol.TriggerWorkflowResponse("slow-run"));
            });
            server.start();

            HttpWorkflowClient client = new HttpWorkflowClient(HttpPullTransportConfig.builder(
                            "http://127.0.0.1:" + server.getAddress().getPort())
                    .defaultWorkerGroup("orders")
                    .requestTimeout(Duration.ofMillis(150))
                    .maxRetries(0)
                    .build());

            assertThatThrownBy(() -> client.validateDag("{}"))
                    .isInstanceOf(JobValidationException.class)
                    .satisfies(e -> assertThat(((JobValidationException) e).errorCode()).isEqualTo("WORKFLOW_DAG_CYCLE"));
            assertThatThrownBy(() -> client.deleteWorkflow("missing"))
                    .isInstanceOf(JobResourceNotFoundException.class);
            assertThatThrownBy(() -> client.resumeWorkflowRun("run-ok"))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(e -> assertThat(((JobConflictException) e).errorCode()).isEqualTo("WORKFLOW_NOT_RESUMABLE"));
            assertThatThrownBy(() -> client.findWorkflow("cross-wf"))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> {
                        HttpTransportException hte = (HttpTransportException) e;
                        assertThat(hte.httpStatus()).isEqualTo(403);
                        assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                    });
            assertThatThrownBy(() -> client.triggerWorkflow("wf-slow"))
                    .isInstanceOf(HttpTransportException.class)
                    .hasMessageContaining("非同事务");
        } finally {
            server.stop(0);
        }
    }

    private static WorkflowDag sampleDag() {
        return WorkflowDag.builder()
                .addNode(WorkflowDagNode.task("step-a", "order-sync"))
                .build();
    }

    private static WorkflowDefinition sampleWorkflow(WorkflowDag dag) {
        return new WorkflowDefinition(
                "wf-id-1", "default", "wf-orders", "订单流", "desc",
                JSON.toJson(dag), TriggerType.MANUAL, "{}", null,
                OverlappingPolicy.SKIP, MisfirePolicy.IGNORE, 60_000L,
                WorkflowFailurePolicy.FAIL_FAST, 1, 0, 0, true, null, null,
                0, 1, 300_000L, null, 0, null, DefinitionSource.API, "ops",
                1L, 1_767_000_000_000L, 1_767_000_000_000L);
    }

    private static WorkflowRevision sampleRevision(WorkflowDefinition wf) {
        return new WorkflowRevision(
                "rev-1", wf.tenantId(), wf.id(), wf.workflowKey(), 1L,
                WorkflowRevisionAction.CREATE, null, "init", "ops",
                "{}", null, 1_767_000_000_000L);
    }

    private static WorkflowRun sampleRun(WorkflowDefinition wf, String runId, String resumedFrom) {
        return new WorkflowRun(
                runId, wf.tenantId(), wf.id(), wf.workflowKey(),
                resumedFrom == null ? TriggerSource.MANUAL : TriggerSource.RERUN,
                "ops", WorkflowRunStatus.RUNNING, WorkflowFailurePolicy.FAIL_FAST,
                1_767_000_000_000L, 1_767_000_000_100L, null, false,
                "biz-wf-1", "{\"orderNo\":\"ORD-1\"}", wf.dagJson(),
                resumedFrom, null, null, null, 1L, 1_767_000_000_000L, 1_767_000_000_100L);
    }

    private static WorkflowNodeRun sampleNodeRun(String runId) {
        return new WorkflowNodeRun(
                "node-run-1", runId, "default", "step-a", WorkflowNodeType.TASK,
                WorkflowNodeRunStatus.SUCCEEDED, "order-sync", "exec-1", null, null,
                "{\"ok\":true}", null, null, 1_767_000_000_100L, 1_767_000_000_200L,
                1L, 1_767_000_000_000L, 1_767_000_000_200L);
    }

    private static void writeJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = JSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
