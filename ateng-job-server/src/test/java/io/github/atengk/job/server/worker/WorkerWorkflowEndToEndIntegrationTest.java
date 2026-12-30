package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpTransportException;
import io.github.atengk.job.transport.http.HttpWorkflowClient;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLogbackMdcAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerTracingAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 真实跨库多微服务远程 {@link HttpWorkflowClient} 端到端集成测试。
 *
 * <p>同时拉起 1 个真实 {@link AtengJobServerApplication} 调度中心与 2 个完全零 {@link DataSource} 的独立
 * Spring Boot 远程 Worker 微服务（分别隶属 {@code orders} 与 {@code billing} 两个不同 {@code WorkerGroup}），
 * 完整验收工单 #125 远程工作流核心闭环：</p>
 * <ol>
 *   <li>通过 {@link HttpWorkflowClient} 创建横跨 {@code orders} 与 {@code billing} 的条件 DAG（含 {@code RULE_TREE}
 *       分支路由、未命中分支剪枝及模拟首轮失败后恢复的跨组节点）；</li>
 *   <li>远程触发首轮运行：{@code orders} 节点成功产出 {@code output_json} → 条件节点命中高额分支并剪枝低额节点
 *       → {@code billing} 节点首轮模拟失败 → 工作流收敛为 {@code FAILED}；</li>
 *   <li>修复 {@code billing} 节点后通过远程 {@link HttpWorkflowClient#resumeWorkflowRun} 发起不可变「断点续跑」：
 *       已成功的 {@code orders} 节点零重跑（执行计数严格为 1 且记录 {@code reusedFromExecutionId}），
 *       仅 {@code billing} 与下游汇总节点继续执行并收口 {@code SUCCEEDED}，原 Run 100% 保持不可变；</li>
 *   <li>验证 {@code HMAC_SHA256} 单组强绑定模式下的跨组全包含数据域拦截（仅绑定 {@code orders} 凭证操作跨组工作流
 *       返回 {@code 403 WORKER_GROUP_FORBIDDEN}，操作纯 {@code orders} 工作流畅通无阻）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkerWorkflowEndToEndIntegrationTest {

    record ChargeParams(String orderNo, int amount) {
    }

    record AuditParams(String orderNo, String receiptId) {
    }

    static class OrdersRemoteHandlers {

        static final AtomicInteger ORDER_PREPARE_RUNS = new AtomicInteger(0);
        static final AtomicInteger LOW_NOTIFY_RUNS = new AtomicInteger(0);
        static final AtomicInteger AUDIT_FINISH_RUNS = new AtomicInteger(0);
        static volatile String lastAuditParams = "";

        @AtengJob(name = "remote-order-prepare", displayName = "远程订单准备")
        public JobResult prepareOrder(JobContext context) {
            int seq = ORDER_PREPARE_RUNS.incrementAndGet();
            context.logInfo("orders 微服务准备订单 seq=" + seq);
            return JobResult.ok("prepared#" + seq, "{\"orderNo\":\"ORD-900\",\"amount\":1280,\"seq\":" + seq + "}");
        }

        @AtengJob(name = "remote-low-notify", displayName = "低额通知（应被条件剪枝）")
        public JobResult notifyLow(JobContext context) {
            LOW_NOTIFY_RUNS.incrementAndGet();
            return JobResult.ok("low-notified", "{\"notified\":true}");
        }

        @AtengJob(name = "remote-order-audit", displayName = "远程订单审计收口")
        public JobResult auditOrder(JobContext context, AuditParams params) {
            int seq = AUDIT_FINISH_RUNS.incrementAndGet();
            lastAuditParams = params == null ? "" : (params.orderNo() + ":" + params.receiptId());
            context.logInfo("orders 微服务完成审计 params=" + lastAuditParams);
            return JobResult.ok("audited#" + seq, "{\"audited\":true,\"seq\":" + seq + "}");
        }
    }

    static class BillingRemoteHandlers {

        static final AtomicInteger BILLING_CHARGE_RUNS = new AtomicInteger(0);
        static final AtomicBoolean SIMULATE_OUTAGE = new AtomicBoolean(true);
        static volatile String lastChargeParams = "";

        @AtengJob(name = "remote-billing-charge", displayName = "远程账单扣款")
        public JobResult charge(JobContext context, ChargeParams params) {
            int seq = BILLING_CHARGE_RUNS.incrementAndGet();
            lastChargeParams = params == null ? "" : (params.orderNo() + ":" + params.amount());
            if (SIMULATE_OUTAGE.get()) {
                context.logWarn("billing 微服务首轮模拟通道不可用 seq=" + seq);
                return JobResult.failed("GATEWAY_503", "首轮支付通道维护");
            }
            context.logInfo("billing 微服务扣款成功 seq=" + seq);
            return JobResult.ok("charged#" + seq, "{\"receiptId\":\"RCP-7788\",\"attemptSeq\":" + seq + "}");
        }
    }

    @Configuration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class,
            AtengJobWorkerMicrometerAutoConfiguration.class,
            AtengJobWorkerMicrometerTracingAutoConfiguration.class,
            AtengJobWorkerLogbackMdcAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    })
    static class OrdersWorkerAppConfig {
        @Bean
        OrdersRemoteHandlers ordersRemoteHandlers() {
            return new OrdersRemoteHandlers();
        }
    }

    @Configuration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class,
            AtengJobWorkerMicrometerAutoConfiguration.class,
            AtengJobWorkerMicrometerTracingAutoConfiguration.class,
            AtengJobWorkerLogbackMdcAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    })
    static class BillingWorkerAppConfig {
        @Bean
        BillingRemoteHandlers billingRemoteHandlers() {
            return new BillingRemoteHandlers();
        }
    }

    @Test
    void runsCrossGroupConditionalDagAndResumesWithZeroRerunOfSucceededMicroservice() throws Exception {
        OrdersRemoteHandlers.ORDER_PREPARE_RUNS.set(0);
        OrdersRemoteHandlers.LOW_NOTIFY_RUNS.set(0);
        OrdersRemoteHandlers.AUDIT_FINISH_RUNS.set(0);
        OrdersRemoteHandlers.lastAuditParams = "";
        BillingRemoteHandlers.BILLING_CHARGE_RUNS.set(0);
        BillingRemoteHandlers.SIMULATE_OUTAGE.set(true);
        BillingRemoteHandlers.lastChargeParams = "";

        String dbUrl = "jdbc:h2:mem:worker_wf_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String machineToken = "YOUR_WORKFLOW_MACHINE_STATIC_TOKEN_1234";

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.scheduler.scan-interval=40ms",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=STATIC_TOKEN",
                "--ateng.job.server.worker-auth.static-token=" + machineToken
        )) {
            String serverUrl = "http://127.0.0.1:" + localPort(serverCtx);
            JobDefinitionStore definitionStore = serverCtx.getBean(JobDefinitionStore.class);

            SpringApplication ordersApp = new SpringApplication(OrdersWorkerAppConfig.class);
            ordersApp.setWebApplicationType(WebApplicationType.NONE);
            SpringApplication billingApp = new SpringApplication(BillingWorkerAppConfig.class);
            billingApp.setWebApplicationType(WebApplicationType.NONE);

            try (ConfigurableApplicationContext ordersCtx = ordersApp.run(
                    "--spring.config.name=worker-wf-orders-isolated",
                    "--ateng.job.node-id=orders-wf-worker-1",
                    "--ateng.job.worker-group=orders",
                    "--ateng.job.remote.server-urls=" + serverUrl,
                    "--ateng.job.remote.long-poll-wait=5s",
                    "--ateng.job.remote.auth.mode=STATIC_TOKEN",
                    "--ateng.job.remote.auth.static-token=" + machineToken,
                    "--ateng.job.worker.poll-min-backoff=20ms",
                    "--ateng.job.worker.poll-max-backoff=60ms"
            );
                 ConfigurableApplicationContext billingCtx = billingApp.run(
                         "--spring.config.name=worker-wf-billing-isolated",
                         "--ateng.job.node-id=billing-wf-worker-1",
                         "--ateng.job.worker-group=billing",
                         "--ateng.job.remote.server-urls=" + serverUrl,
                         "--ateng.job.remote.long-poll-wait=5s",
                         "--ateng.job.remote.auth.mode=STATIC_TOKEN",
                         "--ateng.job.remote.auth.static-token=" + machineToken,
                         "--ateng.job.worker.poll-min-backoff=20ms",
                         "--ateng.job.worker.poll-max-backoff=60ms"
                 )) {
                // 1. 核验两个远程微服务完全零 DataSource 且均自动装配 HttpWorkflowClient
                assertThat(ordersCtx.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(billingCtx.getBeansOfType(DataSource.class)).isEmpty();
                WorkflowClient remoteWfClient = ordersCtx.getBean(WorkflowClient.class);
                assertThat(remoteWfClient).isInstanceOf(HttpWorkflowClient.class);
                assertThat(billingCtx.getBean(WorkflowClient.class)).isInstanceOf(HttpWorkflowClient.class);

                // 等待跨组处理器均完成自动建档
                assertEventually(() -> definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-order-prepare").isPresent()
                        && definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-billing-charge").isPresent()
                        && definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-order-audit").isPresent(), 5_000L);

                // 2. 通过 HttpWorkflowClient 创建横跨 orders 与 billing 的条件 DAG
                String highAmountRule = """
                        {"all":[{"path":"$.nodes.prepare.output.amount","op":">=","value":1000}]}
                        """;
                WorkflowDag dag = WorkflowDag.builder()
                        .addNode(WorkflowDagNode.task("prepare", "remote-order-prepare"))
                        .addNode(WorkflowDagNode.conditionBuilder("route")
                                .matchMode(ConditionMatchMode.FIRST_MATCH)
                                .addBranch(WorkflowConditionBranch.ruleTree("high-amount", highAmountRule, "charge"))
                                .defaultTargetNodeId("low_notify")
                                .build())
                        .addNode(WorkflowDagNode.taskBuilder("charge", "remote-billing-charge")
                                .paramsTemplate("{\"orderNo\":\"${nodes.prepare.output.orderNo}\",\"amount\":\"${nodes.prepare.output.amount}\"}")
                                .build())
                        .addNode(WorkflowDagNode.task("low_notify", "remote-low-notify"))
                        .addNode(WorkflowDagNode.taskBuilder("audit", "remote-order-audit")
                                .paramsTemplate("{\"orderNo\":\"${nodes.prepare.output.orderNo}\",\"receiptId\":\"${nodes.charge.output.receiptId}\"}")
                                .build())
                        .addEdge("prepare", "route")
                        .addEdge("route", "charge")
                        .addEdge("route", "low_notify")
                        .addEdge("charge", "audit")
                        .build();

                WorkflowDefinition created = remoteWfClient.createWorkflow(
                        CreateWorkflowDefinitionRequest.builder("wf-remote-cross-group")
                                .displayName("跨微服务条件结算流")
                                .dag(dag)
                                .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                                .updatedBy("remote-orchestrator")
                                .reason("初始创建跨组工作流")
                                .build());
                assertThat(created.workflowKey()).isEqualTo("wf-remote-cross-group");
                assertThat(remoteWfClient.findWorkflow("wf-remote-cross-group")).isPresent();

                // 顺带验证远程更新、修订查询与追加式回滚闭环
                WorkflowDefinition updated = remoteWfClient.updateWorkflow(
                        UpdateWorkflowDefinitionRequest.builder("wf-remote-cross-group", created.version())
                                .displayName("跨微服务条件结算流 V2")
                                .updatedBy("remote-orchestrator")
                                .reason("调整展示名")
                                .build());
                assertThat(updated.displayName()).isEqualTo("跨微服务条件结算流 V2");
                assertThat(remoteWfClient.listWorkflowRevisions("wf-remote-cross-group")).hasSize(2);
                RollbackWorkflowResult rolled = remoteWfClient.rollbackWorkflow(
                        RollbackWorkflowDefinitionRequest.builder("wf-remote-cross-group", 1L)
                                .expectedVersion(updated.version())
                                .updatedBy("remote-orchestrator")
                                .reason("回退至 V1")
                                .build());
                assertThat(rolled.workflow().displayName()).isEqualTo("跨微服务条件结算流");
                assertThat(rolled.revision().revisionNo()).isEqualTo(3L);

                // 3. 首轮远程触发：orders.prepare 成功 -> route 命中 charge 且剪枝 low_notify -> billing.charge 首轮失败 -> Run FAILED
                String firstRunId = remoteWfClient.triggerWorkflow(
                        TriggerWorkflowRequest.builder("wf-remote-cross-group")
                                .input(Map.of("channel", "APP"))
                                .bizKey("biz-remote-wf-1")
                                .triggeredBy("remote-orchestrator")
                                .build());
                assertEventually(() -> remoteWfClient.findWorkflowRun(firstRunId)
                        .map(r -> r.status() == WorkflowRunStatus.FAILED).orElse(false), 12_000L);

                WorkflowRunDetail firstDetail = remoteWfClient.findWorkflowRunDetail(firstRunId).orElseThrow();
                assertThat(firstDetail.findNode("prepare").orElseThrow().status())
                        .isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
                assertThat(firstDetail.findNode("route").orElseThrow().status())
                        .isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
                assertThat(firstDetail.findNode("low_notify").orElseThrow().status())
                        .isEqualTo(WorkflowNodeRunStatus.SKIPPED);
                assertThat(firstDetail.findNode("charge").orElseThrow().status())
                        .isEqualTo(WorkflowNodeRunStatus.FAILED);
                assertThat(OrdersRemoteHandlers.ORDER_PREPARE_RUNS.get()).isEqualTo(1);
                assertThat(OrdersRemoteHandlers.LOW_NOTIFY_RUNS.get()).isEqualTo(0);
                assertThat(BillingRemoteHandlers.BILLING_CHARGE_RUNS.get()).isEqualTo(1);
                assertThat(BillingRemoteHandlers.lastChargeParams).contains("ORD-900").contains("1280");
                String firstPrepareExecId = firstDetail.findNode("prepare").orElseThrow().executionId();
                assertThat(firstPrepareExecId).isNotBlank();

                // 4. 修复 billing 微服务后，远程发起不可变「断点续跑」
                BillingRemoteHandlers.SIMULATE_OUTAGE.set(false);
                WorkflowRun resumed = remoteWfClient.resumeWorkflowRun(
                        ResumeWorkflowRequest.builder(firstRunId)
                                .triggeredBy("remote-orchestrator")
                                .build());
                assertThat(resumed.id()).isNotEqualTo(firstRunId);
                assertThat(resumed.resumedFromRunId()).isEqualTo(firstRunId);

                assertEventually(() -> remoteWfClient.findWorkflowRun(resumed.id())
                        .map(r -> r.status() == WorkflowRunStatus.SUCCEEDED).orElse(false), 12_000L);

                // 5. 核心不变量断言：orders.prepare 零重跑、复用快照并透传至下游 audit，原 Run 100% 不可变
                assertThat(OrdersRemoteHandlers.ORDER_PREPARE_RUNS.get()).isEqualTo(1);
                assertThat(OrdersRemoteHandlers.LOW_NOTIFY_RUNS.get()).isEqualTo(0);
                assertThat(BillingRemoteHandlers.BILLING_CHARGE_RUNS.get()).isEqualTo(2);
                assertThat(OrdersRemoteHandlers.AUDIT_FINISH_RUNS.get()).isEqualTo(1);
                assertThat(OrdersRemoteHandlers.lastAuditParams).contains("ORD-900").contains("RCP-7788");

                WorkflowRunDetail resumedDetail = remoteWfClient.findWorkflowRunDetail(resumed.id()).orElseThrow();
                WorkflowNodeRun reusedPrepare = resumedDetail.findNode("prepare").orElseThrow();
                assertThat(reusedPrepare.status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
                assertThat(reusedPrepare.executionId()).isNull();
                assertThat(reusedPrepare.reusedFromExecutionId()).isEqualTo(firstPrepareExecId);
                assertThat(reusedPrepare.outputJson()).contains("ORD-900");
                assertThat(resumedDetail.findNode("charge").orElseThrow().status())
                        .isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
                assertThat(resumedDetail.findNode("audit").orElseThrow().status())
                        .isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);

                // 原首轮 Run 仍保持 FAILED 不可变
                WorkflowRun originalAfter = remoteWfClient.findWorkflowRun(firstRunId).orElseThrow();
                assertThat(originalAfter.status()).isEqualTo(WorkflowRunStatus.FAILED);

                // 6. 验证延迟触发与远程取消（按 bizKey）及删除闭环
                String delayedRunId = remoteWfClient.triggerWorkflow(
                        TriggerWorkflowRequest.builder("wf-remote-cross-group")
                                .delay(Duration.ofMinutes(15))
                                .bizKey("biz-remote-cancel")
                                .build());
                assertThat(remoteWfClient.cancelWorkflowRunByBizKey("wf-remote-cross-group", "biz-remote-cancel"))
                        .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
                assertThat(remoteWfClient.findWorkflowRun(delayedRunId).orElseThrow().status())
                        .isEqualTo(WorkflowRunStatus.CANCELLED);

                remoteWfClient.deleteWorkflow("wf-remote-cross-group");
                assertThat(remoteWfClient.findWorkflow("wf-remote-cross-group")).isEmpty();
            }
        }
    }

    @Test
    void enforcesFullInclusionWorkerGroupIsolationUnderHmacBoundMode() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_wf_hmac_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String ordersSecret = "YOUR_ORDERS_HMAC_WF_SECRET_123456";
        String billingSecret = "YOUR_BILLING_HMAC_WF_SECRET_654321";

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + ordersSecret,
                "--ateng.job.server.worker-auth.hmac.group-secrets.billing=" + billingSecret
        )) {
            String serverUrl = "http://127.0.0.1:" + localPort(serverCtx);
            io.github.atengk.job.core.client.JobClient serverJobClient =
                    serverCtx.getBean(io.github.atengk.job.core.client.JobClient.class);
            WorkflowClient serverWfClient = serverCtx.getBean(WorkflowClient.class);

            serverJobClient.createDefinition(io.github.atengk.job.core.model.CreateJobDefinitionRequest
                    .builder("hmac-order-task", "hmac-order-task").workerGroup("orders").build());
            serverJobClient.createDefinition(io.github.atengk.job.core.model.CreateJobDefinitionRequest
                    .builder("hmac-billing-task", "hmac-billing-task").workerGroup("billing").build());

            WorkflowDag crossDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("n1", "hmac-order-task"))
                    .addNode(WorkflowDagNode.task("n2", "hmac-billing-task"))
                    .addEdge("n1", "n2")
                    .build();
            serverWfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-hmac-cross")
                    .dag(crossDag).build());
            String crossRunId = serverWfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-hmac-cross")
                    .delay(Duration.ofMinutes(10)).build());

            HttpWorkflowClient ordersClient = new HttpWorkflowClient(HttpPullTransportConfig.builder(serverUrl)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", ordersSecret))
                    .build());

            // 1. 纯 orders 工作流可正常创建、查询、列表与触发
            WorkflowDag ordersOnlyDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("only", "hmac-order-task"))
                    .build();
            assertThat(ordersClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-hmac-orders")
                    .dag(ordersOnlyDag).build()).workflowKey()).isEqualTo("wf-hmac-orders");
            assertThat(ordersClient.listWorkflows()).extracting(WorkflowDefinition::workflowKey)
                    .containsExactly("wf-hmac-orders");

            // 2. 仅绑定 orders 凭证访问跨 [orders, billing] 工作流及 Run 均被强制拦截为 403 WORKER_GROUP_FORBIDDEN
            assertThatThrownBy(() -> ordersClient.findWorkflow("wf-hmac-cross"))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> {
                        HttpTransportException hte = (HttpTransportException) e;
                        assertThat(hte.httpStatus()).isEqualTo(403);
                        assertThat(hte.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                    });
            assertThatThrownBy(() -> ordersClient.triggerWorkflow("wf-hmac-cross"))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));
            assertThatThrownBy(() -> ordersClient.findWorkflowRunDetail(crossRunId))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));
            assertThatThrownBy(() -> ordersClient.cancelWorkflowRun(crossRunId))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));
            assertThatThrownBy(() -> ordersClient.resumeWorkflowRun(crossRunId))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));
            assertThatThrownBy(() -> ordersClient.rollbackWorkflow(
                    RollbackWorkflowDefinitionRequest.builder("wf-hmac-cross", 1L).build()))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));
            assertThatThrownBy(() -> ordersClient.createWorkflow(CreateWorkflowDefinitionRequest
                    .builder("wf-hmac-illegal").dag(crossDag).build()))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));

            // 3. 缩编工作流为纯 orders 后：修订列表/分页不得泄露 Rev 1 跨组快照，且 Rev 2 Diff 已遮蔽跨组前序拓扑，
            //    同时对在途跨组活跃 bizKey 触发仍强制返 403
            String crossBizRunId = serverWfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-hmac-cross")
                    .delay(Duration.ofMinutes(10))
                    .bizKey("biz-hmac-cross-active")
                    .build());
            WorkflowDefinition latestCross = serverWfClient.findWorkflow("wf-hmac-cross").orElseThrow();
            serverWfClient.updateWorkflow(UpdateWorkflowDefinitionRequest
                    .builder("wf-hmac-cross", latestCross.version())
                    .dag(ordersOnlyDag)
                    .reason("缩编为纯 orders")
                    .build());

            var visibleRevs = ordersClient.listWorkflowRevisions("wf-hmac-cross");
            assertThat(visibleRevs).hasSize(1);
            assertThat(visibleRevs.get(0).revisionNo()).isEqualTo(2L);
            assertThat(visibleRevs.get(0).diffSummary()).doesNotContain("hmac-billing-task");
            assertThat(visibleRevs.get(0).diffSummary()).contains("REDACTED");
            assertThat(ordersClient.queryWorkflowRevisions("wf-hmac-cross", 1, 10).total()).isEqualTo(1L);
            assertThatThrownBy(() -> ordersClient.findWorkflowRevision("wf-hmac-cross", 1L))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));
            assertThatThrownBy(() -> ordersClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-hmac-cross")
                    .bizKey("biz-hmac-cross-active")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .delay(Duration.ofSeconds(5))
                    .build()))
                    .isInstanceOf(HttpTransportException.class)
                    .satisfies(e -> assertThat(((HttpTransportException) e).httpStatus()).isEqualTo(403));

            // 4. 验证 RUNNING 态同 bizKey RESCHEDULE_IF_PENDING 经远程端点精确还原为 409 EXECUTION_ALREADY_RUNNING（非 500）
            serverWfClient.cancelWorkflowRun(crossRunId);
            serverWfClient.cancelWorkflowRun(crossBizRunId);
            String runningOrdersId = ordersClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-hmac-orders")
                    .bizKey("biz-hmac-running-conflict")
                    .build());
            assertEventually(() -> serverWfClient.findWorkflowRun(runningOrdersId)
                    .map(r -> r.status() == WorkflowRunStatus.RUNNING).orElse(false), 5_000L);
            assertThatThrownBy(() -> ordersClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-hmac-orders")
                    .bizKey("biz-hmac-running-conflict")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .delay(Duration.ofMinutes(2))
                    .build()))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(e -> assertThat(((JobConflictException) e).errorCode())
                            .isEqualTo("EXECUTION_ALREADY_RUNNING"));
        }
    }

    private static int localPort(ConfigurableApplicationContext ctx) {
        Environment env = ctx.getEnvironment();
        return Integer.parseInt(env.getRequiredProperty("local.server.port"));
    }

    private static void assertEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
