package io.github.atengk.job.server.worker;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpTransportException;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLogbackMdcAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerTracingAutoConfiguration;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 真实双应用上下文端到端集成测试：独立 {@link AtengJobServerApplication} 与完全无
 * {@link DataSource} 的纯 Spring Boot 业务微服务（仅启用 {@code ateng-job-worker-spring-boot-starter}）
 * 通过真实 HTTP 协同运转。
 *
 * <p>完整验收工单 #88 全部核心场景：</p>
 * <ol>
 *   <li>零 {@link DataSource} 启动、{@code @AtengJob} + 带校验注解 DTO Schema（Draft 2020-12）自动上报
 *       DB-Wins 建档、长轮询拉取执行、{@code ctx.log()} 与 Logback MDC 桥接日志归口控制台 SSE 实时尾看、
 *       以及优雅停机主动注销 {@code WorkerNode}（{@code HTTP_PULL}）；</li>
 *   <li>微服务自动装配注入的远程 {@link HttpJobClient}（{@link JobClient}）全量契约验收与
 *       {@code WorkerGroup} 级 {@code HMAC_SHA256} 越权拦截；</li>
 *   <li>双 {@code ateng-job-server} 高可用共享库：关闭主中心后，零 DB 微服务的 {@link HttpJobClient}
 *       与远程执行循环均自动切流至存活中心继续运转。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerStarterEndToEndIntegrationTest {

    private static final HttpClient RAW_HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    record OrderDispatchParams(
            @NotBlank @JsonPropertyDescription("业务订单编号") String orderNo,
            @Min(1) @JsonPropertyDescription("商品数量") int quantity
    ) {
    }

    static class OrderDispatchWorkerService {

        private static final Logger log = LoggerFactory.getLogger(OrderDispatchWorkerService.class);

        static volatile CountDownLatch enteredLatch = new CountDownLatch(1);
        static volatile CountDownLatch releaseLatch = new CountDownLatch(1);

        @AtengJob(
                name = "starter-order-dispatch",
                displayName = "代码初始展示名",
                description = "跨库零 DB 微服务订单派发任务",
                cron = "0 */15 * * * *",
                zoneId = "Asia/Shanghai"
        )
        public JobResult dispatchOrder(JobContext context, OrderDispatchParams params) throws Exception {
            enteredLatch.countDown();
            context.logInfo("CTX-STEP-1 order=" + params.orderNo() + " qty=" + params.quantity());
            // 验证 Logback MDC 桥接将业务普通 SLF4J 日志透明归口上报至中心
            log.info("SLF4J-BRIDGE-LOG processing order={}", params.orderNo());
            releaseLatch.await(10, TimeUnit.SECONDS);
            context.logInfo("CTX-STEP-2 done order=" + params.orderNo());
            return JobResult.ok("dispatched:" + params.orderNo() + ":" + params.quantity());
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
    static class ZeroDbOrderMicroserviceConfig {

        @Bean
        OrderDispatchWorkerService orderDispatchWorkerService() {
            return new OrderDispatchWorkerService();
        }

        @Bean
        JobHandler<Void> orderCleanupJobHandlerBean() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "starter-order-cleanup-bean";
                }

                @Override
                public String workerGroup() {
                    return "orders";
                }

                @Override
                public String displayName() {
                    return "JobHandler Bean 自动扫描任务";
                }

                @Override
                public JobResult execute(JobContext context) {
                    context.logInfo("bean-handler-executed");
                    return JobResult.ok("bean-cleaned");
                }
            };
        }
    }

    @Test
    void zeroDbMicroserviceRegistersSchemaRunsJobStreamsSseLogsAndDeregistersGracefully() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_starter_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String consoleToken = "YOUR_CONSOLE_SSE_TOKEN_1234567890";
        String ordersSecret = "YOUR_ORDERS_STARTER_SECRET_123456";
        String financeSecret = "YOUR_FINANCE_STARTER_SECRET_654321";

        OrderDispatchWorkerService.enteredLatch = new CountDownLatch(1);
        OrderDispatchWorkerService.releaseLatch = new CountDownLatch(1);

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
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + ordersSecret,
                "--ateng.job.server.worker-auth.hmac.group-secrets.finance=" + financeSecret
        )) {
            int serverPort = localPort(serverCtx);
            String serverUrl = "http://127.0.0.1:" + serverPort;
            JobDefinitionStore definitionStore = serverCtx.getBean(JobDefinitionStore.class);
            WorkerNodeStore workerNodeStore = serverCtx.getBean(WorkerNodeStore.class);
            JobClient serverClient = serverCtx.getBean(JobClient.class);

            SpringApplication workerApp = new SpringApplication(ZeroDbOrderMicroserviceConfig.class);
            workerApp.setWebApplicationType(WebApplicationType.NONE);

            try (ConfigurableApplicationContext workerCtx = workerApp.run(
                    "--spring.config.name=worker-e2e-isolated",
                    "--ateng.job.node-id=orders-ms-1",
                    "--ateng.job.worker-group=orders",
                    "--ateng.job.remote.server-urls=" + serverUrl,
                    "--ateng.job.remote.long-poll-wait=15s",
                    "--ateng.job.remote.auth.mode=HMAC_SHA256",
                    "--ateng.job.remote.auth.hmac.secret=" + ordersSecret,
                    "--ateng.job.remote.auth.hmac.fixed-worker-group=orders",
                    "--ateng.job.worker.heartbeat-interval=150ms",
                    "--ateng.job.worker.poll-min-backoff=30ms",
                    "--ateng.job.worker.poll-max-backoff=100ms",
                    "--ateng.job.log.batch-size=1",
                    "--ateng.job.log.flush-interval=40ms",
                    "--ateng.job.log.mdc-bridge-enabled=true"
            )) {
                // 1. 校验零 DataSource 启动，且自动装配的 JobClient 为 HttpJobClient
                assertThat(workerCtx.getBeansOfType(DataSource.class)).isEmpty();
                JobClient remoteClient = workerCtx.getBean(JobClient.class);
                assertThat(remoteClient).isInstanceOf(HttpJobClient.class);

                // 2. @AtengJob + victools DTO JSON Schema 与 JobHandler Bean 均自动上报建档
                JobDefinition registered = definitionStore.findByKey(TenantScope.DEFAULT_ID, "starter-order-dispatch")
                        .orElseThrow();
                assertThat(registered.workerGroup()).isEqualTo("orders");
                assertThat(registered.displayName()).isEqualTo("代码初始展示名");
                assertThat(registered.paramsSchema())
                        .contains("2020-12")
                        .contains("orderNo")
                        .contains("quantity")
                        .contains("业务订单编号")
                        .contains("\"required\"");
                JobDefinition beanRegistered = definitionStore
                        .findByKey(TenantScope.DEFAULT_ID, "starter-order-cleanup-bean")
                        .orElseThrow();
                assertThat(beanRegistered.displayName()).isEqualTo("JobHandler Bean 自动扫描任务");
                String beanExecId = remoteClient.enqueue(EnqueueRequest.immediate("starter-order-cleanup-bean", null));
                assertEventually(() -> remoteClient.findExecution(beanExecId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED).orElse(false), 8_000L);
                assertThat(remoteClient.findExecution(beanExecId).orElseThrow().resultSummary())
                        .isEqualTo("bean-cleaned");

                // 校验在线节点登记为 HTTP_PULL
                assertEventually(() -> workerNodeStore.findByNodeId("orders-ms-1")
                        .map(n -> n.status() == WorkerNodeStatus.ONLINE
                                && n.transportMode() == WorkerTransportMode.HTTP_PULL)
                        .orElse(false), 5_000L);

                // 3. 远程 HttpJobClient 触发入队 -> 零 DB 微服务长轮询执行 -> 控制台 SSE 实时流查看双通道日志
                String execId = remoteClient.enqueue(EnqueueRequest.immediate(
                        "starter-order-dispatch", new OrderDispatchParams("ORD-8801", 5)));
                assertThat(OrderDispatchWorkerService.enteredLatch.await(8, TimeUnit.SECONDS)).isTrue();

                ExecutorService sseExecutor = Executors.newSingleThreadExecutor();
                try {
                    Future<List<String>> sseFuture = sseExecutor.submit(
                            () -> readSseUntilEnd(serverPort, consoleToken, execId));
                    assertEventually(() -> !remoteClient.queryLogs(execId, 1, 0L, 20).isEmpty(), 5_000L);
                    OrderDispatchWorkerService.releaseLatch.countDown();

                    List<String> sseLines = sseFuture.get(10, TimeUnit.SECONDS);
                    String joinedSse = String.join("\n", sseLines);
                    assertThat(joinedSse)
                            .contains("CTX-STEP-1 order=ORD-8801 qty=5")
                            .contains("SLF4J-BRIDGE-LOG processing order=ORD-8801")
                            .contains("CTX-STEP-2 done order=ORD-8801")
                            .contains("event: end")
                            .contains("\"status\":\"SUCCEEDED\"");
                } finally {
                    sseExecutor.shutdownNow();
                }

                assertEventually(() -> remoteClient.findExecution(execId)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED).orElse(false), 5_000L);
                assertThat(remoteClient.findExecution(execId).orElseThrow().resultSummary())
                        .isEqualTo("dispatched:ORD-8801:5");

                // 4. 通过微服务自动装配的 HttpJobClient 验收动态定义与 bizKey 契约 + 跨组越权拦截
                JobDefinition dyn = remoteClient.createDefinition(
                        CreateJobDefinitionRequest.builder("orders-dyn-job", "starter-order-dispatch")
                                .workerGroup("orders")
                                .displayName("动态创建定义")
                                .defaultParams("{\"orderNo\":\"DEFAULT-ORD\",\"quantity\":1}")
                                .cron("0 0 * * * *", "Asia/Shanghai")
                                .build());
                JobDefinition updated = remoteClient.saveOrUpdateDefinition(
                        CreateJobDefinitionRequest.builder("orders-dyn-job", "starter-order-dispatch")
                                .workerGroup("orders")
                                .displayName("动态幂等更新定义")
                                .defaultParams("{\"orderNo\":\"DEFAULT-ORD\",\"quantity\":1}")
                                .cron("0 30 * * * *", "Asia/Shanghai")
                                .build());
                assertThat(updated.version()).isGreaterThan(dyn.version());
                assertThat(remoteClient.disableDefinition("orders-dyn-job").enabled()).isFalse();
                assertThat(remoteClient.enableDefinition("orders-dyn-job").enabled()).isTrue();

                // 空白 RawJson("") 与 DefaultJobClient 一致抛出校验异常；RawJson("null") 显式覆盖而不误继承 defaultParams
                assertThatThrownBy(() -> remoteClient.enqueue(EnqueueRequest.builder("orders-dyn-job")
                        .params(new RawJson(""))
                        .delay(Duration.ofMinutes(20))
                        .build()))
                        .isInstanceOf(io.github.atengk.job.core.exception.JobValidationException.class);
                String explicitNullExecId = remoteClient.enqueue(EnqueueRequest.builder("orders-dyn-job")
                        .params(new RawJson("null"))
                        .delay(Duration.ofMinutes(20))
                        .build());
                assertThat(remoteClient.findExecution(explicitNullExecId).orElseThrow().paramsSnapshot())
                        .isEqualTo("null");
                assertThat(remoteClient.cancelById(explicitNullExecId)).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);

                String bizExecId = remoteClient.enqueue(EnqueueRequest.builder("orders-dyn-job")
                        .params(new OrderDispatchParams("ORD-DELAY", 2))
                        .delay(Duration.ofMinutes(10))
                        .bizKey("biz-ord-delay")
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build());
                assertThat(remoteClient.enqueue(EnqueueRequest.builder("orders-dyn-job")
                        .delay(Duration.ofMinutes(12))
                        .bizKey("biz-ord-delay")
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build())).isEqualTo(bizExecId);
                long beforeAt = remoteClient.findExecution(bizExecId).orElseThrow().scheduledAt();
                assertThat(remoteClient.enqueue(EnqueueRequest.builder("orders-dyn-job")
                        .delay(Duration.ofMinutes(25))
                        .bizKey("biz-ord-delay")
                        .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                        .build())).isEqualTo(bizExecId);
                assertThat(remoteClient.findExecution(bizExecId).orElseThrow().scheduledAt()).isGreaterThan(beforeAt);
                assertThat(remoteClient.cancelByBizKey("orders-dyn-job", "biz-ord-delay"))
                        .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);

                JobExecution triggered = remoteClient.triggerDefinition(
                        TriggerJobRequest.builder("orders-dyn-job")
                                .params(new OrderDispatchParams("ORD-TRIG", 1))
                                .delay(Duration.ofMinutes(15))
                                .build());
                assertThat(triggered.triggerSource()).isEqualTo(TriggerSource.MANUAL);
                JobExecution rerun = remoteClient.rerunExecution(RerunJobRequest.builder(triggered.id())
                        .delay(Duration.ofMinutes(16))
                        .build());
                assertThat(rerun.triggerSource()).isEqualTo(TriggerSource.RERUN);
                assertThat(remoteClient.cancelById(triggered.id())).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
                assertThat(remoteClient.cancelById(rerun.id())).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);

                CronPreviewResult cronPreview = remoteClient.previewCron(
                        "0 0 8 * * *", ZoneId.of("Asia/Shanghai"), 2, null);
                assertThat(cronPreview.nextTimes()).hasSize(2);

                // 服务端建立排除日历后，远程 previewCron(..., calendarKey) 自动跳过排除日期
                serverClient.createCalendar(CreateExclusionCalendarRequest.builder("new-year-skip")
                        .displayName("元旦排除")
                        .zoneId("Asia/Shanghai")
                        .rules(new ExclusionCalendarRules(List.of("2027-01-01"), List.of(), List.of(), List.of()))
                        .build());
                long fromDec31Ms = java.time.ZonedDateTime.of(2026, 12, 31, 9, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
                        .toInstant().toEpochMilli();
                CronPreviewResult calendarPreview = remoteClient.previewCron(
                        TenantScope.DEFAULT_ID, "0 0 8 * * *", "Asia/Shanghai", 2, fromDec31Ms, "new-year-skip");
                assertThat(calendarPreview.calendarKey()).isEqualTo("new-year-skip");
                long expectedJan2Ms = java.time.ZonedDateTime.of(2027, 1, 2, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
                        .toInstant().toEpochMilli();
                assertThat(calendarPreview.nextTimes().get(0).epochMs()).isEqualTo(expectedJan2Ms);
                assertThat(calendarPreview.nextTimes().get(0).isoTime()).startsWith("2027-01-02T08:00");

                // 跨工作组越权拦截验证（finance 组凭证尝试操作 orders 组定义一律 403）
                HttpJobClient financeClient = new HttpJobClient(HttpPullTransportConfig.builder(serverUrl)
                        .defaultWorkerGroup("finance")
                        .authConfig(WorkerAuthConfig.hmacSha256ForGroup("finance", financeSecret))
                        .build());
                assertThatThrownBy(() -> financeClient.enqueue(EnqueueRequest.immediate("orders-dyn-job", null)))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> assertThat(((HttpTransportException) ex).httpStatus()).isEqualTo(403));

                remoteClient.deleteDefinition("orders-dyn-job");
                assertThatThrownBy(() -> remoteClient.deleteDefinition("orders-dyn-job"))
                        .isInstanceOf(JobResourceNotFoundException.class);
            }

            // 5. 微服务关闭后验证优雅停机主动注销节点（OFFLINE）
            assertEventually(() -> workerNodeStore.findByNodeId("orders-ms-1")
                    .map(n -> n.status() == WorkerNodeStatus.OFFLINE && n.activeCount() == 0)
                    .orElse(false), 5_000L);

            // 6. 验证 DB-Wins：运维修改展示名后，零 DB 微服务重启重新上报绝不覆盖数据库配置
            JobDefinition beforeOps = definitionStore.findByKey(TenantScope.DEFAULT_ID, "starter-order-dispatch")
                    .orElseThrow();
            serverClient.updateDefinition(UpdateJobDefinitionRequest.builder("starter-order-dispatch", beforeOps.version())
                    .displayName("运维控制台修改后名称")
                    .updatedBy("ops-admin")
                    .build());

            try (ConfigurableApplicationContext restartedWorker = workerApp.run(
                    "--spring.config.name=worker-e2e-isolated",
                    "--ateng.job.node-id=orders-ms-1",
                    "--ateng.job.worker-group=orders",
                    "--ateng.job.remote.server-urls=" + serverUrl,
                    "--ateng.job.remote.long-poll-wait=1s",
                    "--ateng.job.remote.auth.mode=HMAC_SHA256",
                    "--ateng.job.remote.auth.hmac.secret=" + ordersSecret,
                    "--ateng.job.remote.auth.hmac.fixed-worker-group=orders"
            )) {
                JobDefinition afterRestart = definitionStore.findByKey(TenantScope.DEFAULT_ID, "starter-order-dispatch")
                        .orElseThrow();
                assertThat(afterRestart.displayName()).isEqualTo("运维控制台修改后名称");
            }
        }
    }

    @Test
    void zeroDbMicroserviceFailsOverToSecondaryServerWhenPrimaryHubStops() throws Exception {
        String dbUrl = "jdbc:h2:mem:worker_starter_ha_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String secret = "YOUR_STARTER_DUAL_HUB_SECRET_1234";

        OrderDispatchWorkerService.enteredLatch = new CountDownLatch(1);
        OrderDispatchWorkerService.releaseLatch = new CountDownLatch(0);

        ConfigurableApplicationContext hub1 = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.node-id=starter-hub-1",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + secret
        );
        ConfigurableApplicationContext hub2 = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.node-id=starter-hub-2",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + secret
        );
        try {
            String dualUrls = "http://127.0.0.1:" + localPort(hub1) + ",http://127.0.0.1:" + localPort(hub2);
            SpringApplication workerApp = new SpringApplication(ZeroDbOrderMicroserviceConfig.class);
            workerApp.setWebApplicationType(WebApplicationType.NONE);

            try (ConfigurableApplicationContext workerCtx = workerApp.run(
                    "--spring.config.name=worker-e2e-isolated",
                    "--ateng.job.node-id=orders-ha-ms",
                    "--ateng.job.worker-group=orders",
                    "--ateng.job.remote.server-urls=" + dualUrls,
                    "--ateng.job.remote.long-poll-wait=2s",
                    "--ateng.job.remote.connect-timeout=1s",
                    "--ateng.job.remote.request-timeout=3s",
                    "--ateng.job.remote.circuit-breaker-failure-threshold=1",
                    "--ateng.job.remote.circuit-breaker-open-duration=30s",
                    "--ateng.job.remote.auth.mode=HMAC_SHA256",
                    "--ateng.job.remote.auth.hmac.secret=" + secret,
                    "--ateng.job.remote.auth.hmac.fixed-worker-group=orders",
                    "--ateng.job.worker.poll-min-backoff=30ms",
                    "--ateng.job.worker.poll-max-backoff=100ms",
                    "--ateng.job.log.batch-size=1",
                    "--ateng.job.log.flush-interval=40ms"
            )) {
                JobClient remoteClient = workerCtx.getBean(JobClient.class);

                String beforeFailover = remoteClient.enqueue(EnqueueRequest.immediate(
                        "starter-order-dispatch", new OrderDispatchParams("ORD-HA-1", 1)));
                assertEventually(() -> remoteClient.findExecution(beforeFailover)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED).orElse(false), 8_000L);

                // 关闭主中心 hub1，验证零 DB 微服务的 HttpJobClient 与远程执行循环同步自动切流至 hub2
                hub1.close();
                hub1 = null;

                String afterFailover = remoteClient.enqueue(EnqueueRequest.immediate(
                        "starter-order-dispatch", new OrderDispatchParams("ORD-HA-2", 9)));
                assertEventually(() -> remoteClient.findExecution(afterFailover)
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED).orElse(false), 10_000L);
                assertThat(remoteClient.findExecution(afterFailover).orElseThrow().resultSummary())
                        .isEqualTo("dispatched:ORD-HA-2:9");

                // 重复并发删除不存在定义校验错误码穿透仍正常
                assertThatThrownBy(() -> remoteClient.createDefinition(
                        CreateJobDefinitionRequest.builder("starter-order-dispatch", "starter-order-dispatch")
                                .workerGroup("orders").build()))
                        .isInstanceOf(JobConflictException.class);
                List<WorkerNodeInfo> nodes = remoteClient.listWorkerNodes();
                assertThat(nodes).anySatisfy(n -> assertThat(n.nodeId()).isEqualTo("orders-ha-ms"));
            }
        } finally {
            if (hub1 != null) {
                hub1.close();
            }
            hub2.close();
        }
    }

    private static List<String> readSseUntilEnd(int port, String consoleToken, String executionId) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/executions/"
                                + executionId + "/logs/stream"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + consoleToken)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<InputStream> response = RAW_HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (line.equals("event: end") || line.equals("event:end")) {
                    // 再读取紧随其后的 data 行以确保完整收口
                    String dataLine = reader.readLine();
                    if (dataLine != null) {
                        lines.add(dataLine);
                    }
                    break;
                }
            }
        }
        return lines;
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
