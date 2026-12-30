package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpTransportException;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code /internal/worker/client/*} 与远程 {@link HttpJobClient} 真实 Spring Boot 容器端到端契约集成测试。
 *
 * <p>覆盖：</p>
 * <ol>
 *   <li>远程 {@link HttpJobClient} 全量编程契约（动态定义 CRUD、{@code saveOrUpdateDefinition}、启停、审计修订与回滚、
 *       {@code enqueue} 含 {@code IGNORE_EXISTING} / {@code RESCHEDULE_IF_PENDING}、{@code cancelByBizKey} / {@code cancelById}、
 *       无活跃删除保护、{@code triggerDefinition}、{@code rerunExecution}、{@code previewCron}、快照/日志/节点查询）
 *       并与嵌入式 {@link JobClient} 保持严格一致；</li>
 *   <li>{@code HMAC_SHA256} 按 {@code WorkerGroup} 强绑定隔离：跨组创建、查询、入队、取消、更新、启停、触发、重跑与删除
 *       一律返回 {@code 403 WORKER_GROUP_FORBIDDEN}，列表查询自动按授权工作组过滤；</li>
 *   <li>双 {@code ateng-job-server} 高可用共享库：关闭主中心后，{@link HttpJobClient} 与远程执行循环同步切流至存活中心继续工作。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerClientInternalIntegrationTest {

    record InvoiceParams(String invoiceNo, int amount) {
    }

    @Test
    void fullRemoteHttpJobClientContractAndWorkerGroupIsolation() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_client_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String ordersSecret = "YOUR_ORDERS_CLIENT_SECRET_12345678";
        String billingSecret = "YOUR_BILLING_CLIENT_SECRET_87654321";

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
            int port = localPort(serverCtx);
            String serverUrl = "http://127.0.0.1:" + port;

            HttpJobClient ordersClient = new HttpJobClient(HttpPullTransportConfig.builder(serverUrl)
                    .defaultWorkerGroup("orders")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", ordersSecret))
                    .build());
            HttpJobClient billingClient = new HttpJobClient(HttpPullTransportConfig.builder(serverUrl)
                    .defaultWorkerGroup("billing")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("billing", billingSecret))
                    .build());

            // 1. 动态定义 CRUD + saveOrUpdate + 乐观锁冲突 + 启停 + 审计修订 + 追加式回滚
            JobDefinition created = ordersClient.createDefinition(
                    CreateJobDefinitionRequest.builder("remote-dyn-order", "remote-invoice-handler")
                            .workerGroup("orders")
                            .displayName("远程动态订单任务")
                            .cron("0 */5 * * * *", "Asia/Shanghai")
                            .updatedBy("orders-svc")
                            .reason("initial")
                            .build());
            assertThat(created.workerGroup()).isEqualTo("orders");
            assertThat(created.enabled()).isTrue();
            assertThat(created.nextFireAt()).isNotNull();

            // 重复创建抛出 JobConflictException(DEFINITION_ALREADY_EXISTS)
            assertThatThrownBy(() -> ordersClient.createDefinition(
                    CreateJobDefinitionRequest.builder("remote-dyn-order", "remote-invoice-handler")
                            .workerGroup("orders")
                            .build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_DEFINITION_ALREADY_EXISTS);

            // 乐观锁更新与版本冲突校验
            JobDefinition updated = ordersClient.updateDefinition(
                    UpdateJobDefinitionRequest.builder("remote-dyn-order", created.version())
                            .displayName("远程动态订单任务-v2")
                            .description("updated")
                            .updatedBy("orders-svc")
                            .reason("rename")
                            .build());
            assertThat(updated.displayName()).isEqualTo("远程动态订单任务-v2");
            assertThat(updated.version()).isEqualTo(created.version() + 1);
            assertThatThrownBy(() -> ordersClient.updateDefinition(
                    UpdateJobDefinitionRequest.builder("remote-dyn-order", created.version())
                            .displayName("stale")
                            .build()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_VERSION_CONFLICT);

            // saveOrUpdateDefinition 幂等覆盖
            JobDefinition saved = ordersClient.saveOrUpdateDefinition(
                    CreateJobDefinitionRequest.builder("remote-dyn-order", "remote-invoice-handler")
                            .workerGroup("orders")
                            .displayName("远程动态订单任务-v3")
                            .cron("0 */10 * * * *", "Asia/Shanghai")
                            .updatedBy("orders-svc")
                            .reason("save-or-update")
                            .build());
            assertThat(saved.displayName()).isEqualTo("远程动态订单任务-v3");

            // 停用与启用
            JobDefinition disabled = ordersClient.disableDefinition("default", "remote-dyn-order", "ops", "pause");
            assertThat(disabled.enabled()).isFalse();
            assertThat(disabled.nextFireAt()).isNull();
            JobDefinition reEnabled = ordersClient.enableDefinition("default", "remote-dyn-order", "ops", "resume");
            assertThat(reEnabled.enabled()).isTrue();
            assertThat(reEnabled.nextFireAt()).isNotNull();

            // 审计修订分页查询与一键追加回滚
            PageResult<DefinitionRevision> revisions = ordersClient.queryDefinitionRevisions(
                    "default", "remote-dyn-order", null, 1, 10);
            assertThat(revisions.total()).isGreaterThanOrEqualTo(4L);
            assertThat(ordersClient.findDefinitionRevision("remote-dyn-order", 1L)).isPresent();
            RollbackDefinitionResult rollback = ordersClient.rollbackDefinition(
                    RollbackJobDefinitionRequest.builder("remote-dyn-order", 1L)
                            .expectedVersion(reEnabled.version())
                            .updatedBy("ops")
                            .reason("rollback to v1")
                            .build());
            assertThat(rollback.definition().displayName()).isEqualTo("远程动态订单任务");
            assertThat(rollback.revision().action()).isEqualTo(DefinitionRevisionAction.ROLLBACK);

            // 2. enqueue（IGNORE_EXISTING / RESCHEDULE_IF_PENDING）+ cancelByBizKey + 无活跃删除保护
            String firstExecId = ordersClient.enqueue(EnqueueRequest.builder("remote-dyn-order")
                    .params(new InvoiceParams("INV-100", 500))
                    .delay(Duration.ofMinutes(10))
                    .bizKey("biz-inv-100")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());
            String ignoredExecId = ordersClient.enqueue(EnqueueRequest.builder("remote-dyn-order")
                    .params(new InvoiceParams("INV-100-IGNORED", 999))
                    .delay(Duration.ofMinutes(20))
                    .bizKey("biz-inv-100")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());
            assertThat(ignoredExecId).isEqualTo(firstExecId);
            JobExecution beforeReschedule = ordersClient.findExecution(firstExecId).orElseThrow();
            assertThat(ordersClient.isExecutionActive(firstExecId)).isTrue();

            String rescheduledExecId = ordersClient.enqueue(EnqueueRequest.builder("remote-dyn-order")
                    .params(new InvoiceParams("INV-100-RESCHEDULED", 800))
                    .delay(Duration.ofMinutes(30))
                    .bizKey("biz-inv-100")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build());
            assertThat(rescheduledExecId).isEqualTo(firstExecId);
            JobExecution afterReschedule = ordersClient.findExecution(firstExecId).orElseThrow();
            assertThat(afterReschedule.scheduledAt()).isGreaterThan(beforeReschedule.scheduledAt());
            assertThat(afterReschedule.paramsSnapshot()).contains("INV-100-RESCHEDULED");

            // 存在活跃执行时禁止删除定义
            assertThatThrownBy(() -> ordersClient.deleteDefinition("remote-dyn-order"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_ACTIVE_EXECUTIONS_EXIST);

            // cancelByBizKey 立即取消 PENDING 任务
            assertThat(ordersClient.cancelByBizKey("remote-dyn-order", "biz-inv-100"))
                    .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(ordersClient.isExecutionActive(firstExecId)).isFalse();
            assertThat(ordersClient.findExecution(firstExecId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);

            // 3. triggerDefinition + rerunExecution + previewCron
            JobExecution triggered = ordersClient.triggerDefinition(
                    TriggerJobRequest.builder("remote-dyn-order")
                            .params(new InvoiceParams("INV-TRIG", 120))
                            .delay(Duration.ofMinutes(5))
                            .triggeredBy("ops-api")
                            .build());
            assertThat(triggered.triggerSource()).isEqualTo(TriggerSource.MANUAL);
            assertThat(triggered.paramsSnapshot()).contains("INV-TRIG");

            JobExecution rerun = ordersClient.rerunExecution(RerunJobRequest.builder(triggered.id())
                    .delay(Duration.ofMinutes(6))
                    .triggeredBy("ops-rerun")
                    .build());
            assertThat(rerun.id()).isNotEqualTo(triggered.id());
            assertThat(rerun.triggerSource()).isEqualTo(TriggerSource.RERUN);
            assertThat(rerun.paramsSnapshot()).isEqualTo(triggered.paramsSnapshot());
            assertThat(ordersClient.cancelById(triggered.id())).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(ordersClient.cancelById(rerun.id())).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);

            CronPreviewResult preview = ordersClient.previewCron("0 0 9 * * *", ZoneId.of("Asia/Shanghai"), 3, null);
            assertThat(preview.zoneId()).isEqualTo("Asia/Shanghai");
            assertThat(preview.nextTimes()).hasSize(3);
            assertThatThrownBy(() -> ordersClient.previewCron("not a cron", 3))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_CRON);

            // 4. WorkerGroup 强绑定越权拦截（billing 组凭证尝试越权操作 orders 组资源一律 403）
            assertForbidden(() -> billingClient.createDefinition(
                    CreateJobDefinitionRequest.builder("hijack-orders", "h").workerGroup("orders").build()));
            assertForbidden(() -> billingClient.findDefinition("remote-dyn-order"));
            assertForbidden(() -> billingClient.updateDefinition(
                    UpdateJobDefinitionRequest.builder("remote-dyn-order", rollback.definition().version())
                            .displayName("hijack").build()));
            assertForbidden(() -> billingClient.disableDefinition("remote-dyn-order"));
            assertForbidden(() -> billingClient.enqueue(EnqueueRequest.immediate("remote-dyn-order", null)));
            assertForbidden(() -> billingClient.cancelByBizKey("remote-dyn-order", "biz-inv-100"));
            assertForbidden(() -> billingClient.findExecution(firstExecId));
            assertForbidden(() -> billingClient.rerunExecution(firstExecId));
            assertForbidden(() -> billingClient.triggerDefinition("remote-dyn-order"));
            assertForbidden(() -> billingClient.deleteDefinition("remote-dyn-order"));
            assertThat(billingClient.listAllDefinitions()).isEmpty();

            // 5. 清理活跃实例后正常删除定义，再查不存在返回 empty / 404
            ordersClient.deleteDefinition("remote-dyn-order");
            assertThat(ordersClient.findDefinition("remote-dyn-order")).isEmpty();
            assertThatThrownBy(() -> ordersClient.deleteDefinition("remote-dyn-order"))
                    .isInstanceOf(JobResourceNotFoundException.class);
        }
    }

    @Test
    void dualServerHaFailsOverBothHttpJobClientAndWorkerLoopAfterPrimaryShutdown() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_client_ha_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secret = "YOUR_DUAL_HUB_HA_SECRET_1234567890";

        ConfigurableApplicationContext hub1 = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.node-id=hub-1",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.ha-group=" + secret
        );
        ConfigurableApplicationContext hub2 = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.node-id=hub-2",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.ha-group=" + secret
        );
        try {
            String dualUrls = "http://127.0.0.1:" + localPort(hub1) + ",http://127.0.0.1:" + localPort(hub2);
            HttpPullTransportConfig config = HttpPullTransportConfig.builder(dualUrls)
                    .defaultWorkerGroup("ha-group")
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("ha-group", secret))
                    .connectTimeout(Duration.ofSeconds(1))
                    .requestTimeout(Duration.ofSeconds(3))
                    .circuitBreakerFailureThreshold(1)
                    .circuitBreakerOpenDuration(Duration.ofSeconds(30))
                    .build();

            JobHandler<InvoiceParams> handler = new JobHandler<>() {
                @Override
                public String name() {
                    return "ha-invoice-job";
                }

                @Override
                public String workerGroup() {
                    return "ha-group";
                }

                @Override
                public Class<InvoiceParams> parameterType() {
                    return InvoiceParams.class;
                }

                @Override
                public JobResult execute(JobContext context, InvoiceParams params) {
                    context.logInfo("processed:" + params.invoiceNo());
                    return JobResult.ok("done:" + params.invoiceNo());
                }
            };

            try (HttpPullTransport transport = new HttpPullTransport(config)) {
                HttpJobClient client = HttpJobClient.sharingTransport(transport);
                JobEngineConfig workerConfig = JobEngineConfig.builder()
                        .nodeId("ha-worker-1")
                        .workerGroup("ha-group")
                        .schedulerEnabled(false)
                        .workerEnabled(true)
                        .consoleEnabled(false)
                        .claimLongPollWait(Duration.ofSeconds(2))
                        .pollMinBackoff(Duration.ofMillis(30))
                        .pollMaxBackoff(Duration.ofMillis(100))
                        .heartbeatInterval(Duration.ofMillis(200))
                        .logBatchSize(1)
                        .logFlushInterval(Duration.ofMillis(40))
                        .shutdownTimeout(Duration.ofSeconds(5))
                        .build();

                try (JobEngine worker = JobEngine.builder()
                        .config(workerConfig)
                        .executionTransport(transport)
                        .jobClient(client)
                        .jsonCodec(new DefaultJobJsonCodec())
                        .registerHandler(handler)
                        .build()) {
                    worker.start();

                    String exec1 = client.enqueue(EnqueueRequest.immediate(
                            "ha-invoice-job", new InvoiceParams("INV-BEFORE", 10)));
                    assertEventually(() -> client.findExecution(exec1)
                            .map(e -> e.status() == JobExecutionStatus.SUCCEEDED).orElse(false), 8_000L);

                    // 关闭主中心 hub1，验证 HttpJobClient 与远程执行循环均无缝切流至 hub2
                    hub1.close();
                    hub1 = null;

                    String exec2 = client.enqueue(EnqueueRequest.immediate(
                            "ha-invoice-job", new InvoiceParams("INV-AFTER-FAILOVER", 20)));
                    assertEventually(() -> client.findExecution(exec2)
                            .map(e -> e.status() == JobExecutionStatus.SUCCEEDED).orElse(false), 10_000L);

                    JobExecution done2 = client.findExecution(exec2).orElseThrow();
                    assertThat(done2.resultSummary()).isEqualTo("done:INV-AFTER-FAILOVER");
                    assertEventually(() -> !client.queryLogs(exec2, 1, 0L, 10).isEmpty(), 5_000L);
                    assertThat(client.queryLogs(exec2, 1, 0L, 10))
                            .anySatisfy(entry -> assertThat(entry.message()).contains("processed:INV-AFTER-FAILOVER"));
                    assertThat(client.listWorkerNodes())
                            .anySatisfy(node -> assertThat(node.nodeId()).isEqualTo("ha-worker-1"));
                }
            }
        } finally {
            if (hub1 != null) {
                hub1.close();
            }
            hub2.close();
        }
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action)
                .isInstanceOf(HttpTransportException.class)
                .satisfies(ex -> {
                    HttpTransportException httpEx = (HttpTransportException) ex;
                    assertThat(httpEx.httpStatus()).isEqualTo(403);
                    assertThat(httpEx.errorCode()).isEqualTo("WORKER_GROUP_FORBIDDEN");
                });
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
            Thread.sleep(30);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
