package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * 接缝 2 工作流控制面 REST API、6 项固定权限原子与跨 {@code WorkerGroup} 全包含数据域隔离集成测试。
 *
 * <p>完整验收工单 #125 控制面核心契约：</p>
 * <ol>
 *   <li>全部 17 个工作流控制面 REST 端点（定义 CRUD/预校验/启停/删除、修订分页/详情/追加式回滚、
 *       运行触发/分页/全景详情/取消/按 {@code bizKey} 取消/不可变断点续跑）完整闭环；</li>
 *   <li>严格复用既有 6 项固定 {@link JobPermission}（读={@code read}、写/回滚={@code definition:write}、
 *       触发/续跑={@code execution:trigger}、取消={@code execution:cancel}、跨租户={@code tenant:admin}）；</li>
 *   <li>跨 {@code WorkerGroup} 全包含数据域硬护栏：仅持有 {@code allowedWorkerGroups=["orders"]} 的主体
 *       无法在列表中看到横跨 {@code [orders, billing]} 的工作流与运行历史，且读写/编辑/回滚/触发/取消/续跑
 *       一律返回 {@code 403 WORKER_GROUP_FORBIDDEN}，同时允许无阻访问纯 {@code orders} 工作流。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class AtengJobWorkflowAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class WorkflowAdminWebApp {

        static final AtomicInteger ORDER_CALLS = new AtomicInteger(0);
        static final AtomicInteger BILLING_CALLS = new AtomicInteger(0);
        static final AtomicBoolean FAIL_BILLING = new AtomicBoolean(true);
        static volatile CountDownLatch slowEntered = new CountDownLatch(1);
        static volatile CountDownLatch slowRelease = new CountDownLatch(1);

        @Bean
        SimpleJobHandler ordersExtractHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "wf-orders-extract";
                }

                @Override
                public String tenantId() {
                    return "tenant-a";
                }

                @Override
                public String workerGroup() {
                    return "orders";
                }

                @Override
                public JobResult execute(JobContext context) {
                    int c = ORDER_CALLS.incrementAndGet();
                    return JobResult.ok("extracted#" + c, "{\"amount\":500,\"seq\":" + c + "}");
                }
            };
        }

        @Bean
        SimpleJobHandler billingSettleHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "wf-billing-settle";
                }

                @Override
                public String tenantId() {
                    return "tenant-a";
                }

                @Override
                public String workerGroup() {
                    return "billing";
                }

                @Override
                public JobResult execute(JobContext context) {
                    int c = BILLING_CALLS.incrementAndGet();
                    if (FAIL_BILLING.get()) {
                        return JobResult.failed("BILLING_DOWN", "账单通道首轮维护");
                    }
                    return JobResult.ok("settled#" + c, "{\"settled\":true,\"seq\":" + c + "}");
                }
            };
        }

        @Bean
        SimpleJobHandler ordersSlowHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "wf-orders-slow";
                }

                @Override
                public String tenantId() {
                    return "tenant-a";
                }

                @Override
                public String workerGroup() {
                    return "orders";
                }

                @Override
                public JobResult execute(JobContext context) throws Exception {
                    slowEntered.countDown();
                    long deadline = System.currentTimeMillis() + 8_000L;
                    while (System.currentTimeMillis() < deadline && !context.isCancelled()) {
                        if (slowRelease.await(30, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    }
                    if (context.isCancelled()) {
                        return JobResult.failed("CANCELLED", "协同取消退出");
                    }
                    return JobResult.ok("slow-done", "{\"done\":true}");
                }
            };
        }

        @Bean
        AtengJobAuthProvider authProvider() {
            return request -> {
                String auth = request.getHeader("Authorization");
                if (auth == null || !auth.startsWith("Bearer ")) {
                    return Optional.empty();
                }
                String token = auth.substring("Bearer ".length()).trim();
                return switch (token) {
                    case "token-super" -> Optional.of(new JobPrincipal(
                            "super-admin", "平台超管", JobPermission.all(), Set.of()));
                    case "token-orders-full" -> Optional.of(new JobPrincipal(
                            "orders-ops", "订单运维",
                            Set.of(JobPermission.READ, JobPermission.DEFINITION_WRITE,
                                    JobPermission.EXECUTION_TRIGGER, JobPermission.EXECUTION_CANCEL),
                            Set.of("orders")));
                    case "token-both-groups" -> Optional.of(new JobPrincipal(
                            "cross-ops", "跨组运维",
                            Set.of(JobPermission.READ, JobPermission.DEFINITION_WRITE,
                                    JobPermission.EXECUTION_TRIGGER, JobPermission.EXECUTION_CANCEL),
                            Set.of("orders", "billing")));
                    case "token-read-only" -> Optional.of(new JobPrincipal(
                            "reader-1", "只读观测员", Set.of(JobPermission.READ), Set.of()));
                    case "token-trigger-only" -> Optional.of(new JobPrincipal(
                            "trigger-1", "仅触发主体", Set.of(JobPermission.EXECUTION_TRIGGER), Set.of()));
                    case "token-cancel-only" -> Optional.of(new JobPrincipal(
                            "cancel-1", "仅取消主体", Set.of(JobPermission.EXECUTION_CANCEL), Set.of()));
                    case "token-no-perm" -> Optional.of(new JobPrincipal(
                            "guest-1", "无权访客", Set.of(), Set.of()));
                    default -> Optional.empty();
                };
            };
        }

        @Bean
        TenantScopeResolver tenantResolver() {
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

    @Test
    void verifiesWorkflowRestLifecycleFixedSixPermissionsAndFullInclusionWorkerGroupScope() throws Exception {
        WorkflowAdminWebApp.ORDER_CALLS.set(0);
        WorkflowAdminWebApp.BILLING_CALLS.set(0);
        WorkflowAdminWebApp.FAIL_BILLING.set(true);
        WorkflowAdminWebApp.slowEntered = new CountDownLatch(1);
        WorkflowAdminWebApp.slowRelease = new CountDownLatch(1);

        String dbUrl = "jdbc:h2:mem:workflow_admin_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newHttpClient();

        try (ConfigurableApplicationContext ctx = new SpringApplication(WorkflowAdminWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.scheduler.scan-interval=50ms",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker-group=orders",
                "--ateng.job.worker.heartbeat-interval=50ms",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=60ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";
            Map<String, String> superAuth = Map.of("Authorization", "Bearer token-super");
            Map<String, String> ordersOnlyAuth = Map.of("Authorization", "Bearer token-orders-full");
            Map<String, String> bothGroupsAuth = Map.of("Authorization", "Bearer token-both-groups");
            Map<String, String> readOnlyAuth = Map.of("Authorization", "Bearer token-read-only");
            Map<String, String> triggerOnlyAuth = Map.of("Authorization", "Bearer token-trigger-only");
            Map<String, String> cancelOnlyAuth = Map.of("Authorization", "Bearer token-cancel-only");
            Map<String, String> noPermAuth = Map.of("Authorization", "Bearer token-no-perm");

            // 1. POST /workflows/validate：合法拓扑返回拓扑序与涉及工作组；环路返 400；受限主体引用跨组定义返 403
            String crossGroupDagJson = """
                    {
                      "nodes": [
                        {"id": "extract", "type": "TASK", "definitionKey": "wf-orders-extract"},
                        {"id": "settle", "type": "TASK", "definitionKey": "wf-billing-settle"}
                      ],
                      "edges": [
                        {"from": "extract", "to": "settle"}
                      ]
                    }
                    """;
            String ordersOnlyDagJson = """
                    {
                      "nodes": [
                        {"id": "extract", "type": "TASK", "definitionKey": "wf-orders-extract"}
                      ],
                      "edges": []
                    }
                    """;
            String cyclicDagJson = """
                    {
                      "nodes": [
                        {"id": "n1", "type": "TASK", "definitionKey": "wf-orders-extract"},
                        {"id": "n2", "type": "TASK", "definitionKey": "wf-orders-extract"}
                      ],
                      "edges": [
                        {"from": "n1", "to": "n2"},
                        {"from": "n2", "to": "n1"}
                      ]
                    }
                    """;

            HttpResponse<String> validResp = send(http, "POST", base + "/workflows/validate",
                    "{\"dag\":" + crossGroupDagJson + "}", superAuth);
            assertThat(validResp.statusCode()).isEqualTo(200);
            JsonNode validNode = MAPPER.readTree(validResp.body());
            assertThat(validNode.path("valid").asBoolean()).isTrue();
            assertThat(validNode.path("topologicalOrder").toString()).isEqualTo("[\"extract\",\"settle\"]");
            assertThat(validNode.path("referencedWorkerGroups").toString()).isEqualTo("[\"orders\",\"billing\"]");

            HttpResponse<String> cycleResp = send(http, "POST", base + "/workflows/validate",
                    "{\"dag\":" + cyclicDagJson + "}", superAuth);
            assertThat(cycleResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(cycleResp.body()).path("code").asText()).isEqualTo("WORKFLOW_DAG_CYCLE");

            // 仅授权 orders 工作组的主体预校验跨 [orders, billing] 拓扑 -> 403 WORKER_GROUP_FORBIDDEN
            HttpResponse<String> validateForbidden = send(http, "POST", base + "/workflows/validate",
                    "{\"dag\":" + crossGroupDagJson + "}", ordersOnlyAuth);
            assertThat(validateForbidden.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(validateForbidden.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");
            assertThat(MAPPER.readTree(validateForbidden.body()).path("workerGroup").asText()).isEqualTo("billing");

            // 2. 创建跨组工作流与纯 orders 工作流，校验新建权限、直接建环 400、跨租户 403 与全包含拦截
            String createCyclicBody = """
                    {
                      "workflowKey": "wf-cyclic-bad",
                      "displayName": "非法环路工作流",
                      "dag": %s,
                      "triggerType": "MANUAL"
                    }
                    """.formatted(cyclicDagJson);
            HttpResponse<String> createCycleResp = send(http, "POST", base + "/workflows", createCyclicBody, superAuth);
            assertThat(createCycleResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(createCycleResp.body()).path("code").asText()).isEqualTo("WORKFLOW_DAG_CYCLE");

            // 非 TENANT_ADMIN 主体跨租户切换访问工作流端点返 403 PERMISSION_DENIED
            HttpResponse<String> crossTenantForbidden = send(http, "GET", base + "/workflows", null,
                    Map.of("Authorization", "Bearer token-orders-full", "X-Tenant-Id", "tenant-b"));
            assertThat(crossTenantForbidden.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(crossTenantForbidden.body()).path("code").asText())
                    .isEqualTo("PERMISSION_DENIED");

            String createCrossBody = """
                    {
                      "workflowKey": "wf-cross-order-billing",
                      "displayName": "跨组订单结算流",
                      "dag": %s,
                      "triggerType": "MANUAL",
                      "failurePolicy": "FAIL_FAST",
                      "reason": "初始化跨组工作流"
                    }
                    """.formatted(crossGroupDagJson);
            assertThat(send(http, "POST", base + "/workflows", createCrossBody, readOnlyAuth).statusCode())
                    .isEqualTo(403);
            HttpResponse<String> ordersCreateCross = send(http, "POST", base + "/workflows", createCrossBody, ordersOnlyAuth);
            assertThat(ordersCreateCross.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(ordersCreateCross.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            HttpResponse<String> crossCreatedResp = send(http, "POST", base + "/workflows", createCrossBody, bothGroupsAuth);
            assertThat(crossCreatedResp.statusCode()).isEqualTo(201);
            JsonNode crossCreated = MAPPER.readTree(crossCreatedResp.body());
            assertThat(crossCreated.path("workflowKey").asText()).isEqualTo("wf-cross-order-billing");
            assertThat(crossCreated.path("referencedWorkerGroups").toString()).isEqualTo("[\"orders\",\"billing\"]");

            String createOrdersBody = """
                    {
                      "workflowKey": "wf-orders-only",
                      "displayName": "纯订单工作流",
                      "dag": %s,
                      "triggerType": "MANUAL"
                    }
                    """.formatted(ordersOnlyDagJson);
            assertThat(send(http, "POST", base + "/workflows", createOrdersBody, ordersOnlyAuth).statusCode())
                    .isEqualTo(201);

            // 3. GET /workflows 列表全包含过滤：ordersOnlyAuth 仅见 wf-orders-only，super/bothGroups 见 2 条
            JsonNode ordersList = MAPPER.readTree(send(http, "GET", base + "/workflows", null, ordersOnlyAuth).body());
            assertThat(ordersList.path("total").asLong()).isEqualTo(1L);
            assertThat(ordersList.path("items")).hasSize(1);
            assertThat(ordersList.path("items").get(0).path("workflowKey").asText()).isEqualTo("wf-orders-only");

            JsonNode bothList = MAPPER.readTree(send(http, "GET", base + "/workflows", null, bothGroupsAuth).body());
            assertThat(bothList.path("total").asLong()).isEqualTo(2L);

            // 受限主体直接读取跨组工作流详情 -> 403 WORKER_GROUP_FORBIDDEN
            HttpResponse<String> getCrossForbidden = send(
                    http, "GET", base + "/workflows/wf-cross-order-billing", null, ordersOnlyAuth);
            assertThat(getCrossForbidden.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(getCrossForbidden.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 跨聚合引用删除保护 409：被工作流引用的 JobDefinition 与 ExclusionCalendar 均禁止删除
            HttpResponse<String> deleteRefDefResp = send(
                    http, "DELETE", base + "/definitions/wf-orders-extract", null, superAuth);
            assertThat(deleteRefDefResp.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(deleteRefDefResp.body()).path("code").asText())
                    .isEqualTo("DEFINITION_IN_USE_BY_WORKFLOW");

            String createCalBody = """
                    {
                      "calendarKey": "cal-wf-ref-guard",
                      "displayName": "工作流引用保护日历",
                      "zoneId": "Asia/Shanghai",
                      "rules": {"excludedDates": ["2027-01-01"]}
                    }
                    """;
            assertThat(send(http, "POST", base + "/calendars", createCalBody, superAuth).statusCode()).isEqualTo(201);
            String createCalWfBody = """
                    {
                      "workflowKey": "wf-orders-cal-bound",
                      "displayName": "绑定日历的周期工作流",
                      "dag": %s,
                      "triggerType": "CRON",
                      "triggerConfig": "{\\"cron\\":\\"0 0 8 * * *\\",\\"zoneId\\":\\"Asia/Shanghai\\"}",
                      "calendarKey": "cal-wf-ref-guard"
                    }
                    """.formatted(ordersOnlyDagJson);
            assertThat(send(http, "POST", base + "/workflows", createCalWfBody, superAuth).statusCode()).isEqualTo(201);
            HttpResponse<String> deleteRefCalResp = send(
                    http, "DELETE", base + "/calendars/cal-wf-ref-guard", null, superAuth);
            assertThat(deleteRefCalResp.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(deleteRefCalResp.body()).path("code").asText()).isEqualTo("CALENDAR_IN_USE");
            assertThat(send(http, "DELETE", base + "/workflows/wf-orders-cal-bound", null, superAuth).statusCode())
                    .isEqualTo(204);
            assertThat(send(http, "DELETE", base + "/calendars/cal-wf-ref-guard", null, superAuth).statusCode())
                    .isEqualTo(204);

            assertThat(send(http, "GET", base + "/workflows", null, noPermAuth).statusCode()).isEqualTo(403);

            // 4. 更新、启停、修订查询与追加式回滚 + 跨组全包含校验
            long crossVer = crossCreated.path("version").asLong();
            String updateCrossBody = """
                    {
                      "displayName": "跨组订单结算流 V2",
                      "version": %d,
                      "reason": "更新展示名称"
                    }
                    """.formatted(crossVer);
            assertThat(send(http, "PUT", base + "/workflows/wf-cross-order-billing", updateCrossBody, ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);
            HttpResponse<String> updatedCrossResp = send(
                    http, "PUT", base + "/workflows/wf-cross-order-billing", updateCrossBody, bothGroupsAuth);
            assertThat(updatedCrossResp.statusCode()).isEqualTo(200);
            JsonNode updatedCross = MAPPER.readTree(updatedCrossResp.body());
            assertThat(updatedCross.path("displayName").asText()).isEqualTo("跨组订单结算流 V2");

            // 过期乐观锁版本更新返 409
            assertThat(send(http, "PUT", base + "/workflows/wf-cross-order-billing", updateCrossBody, bothGroupsAuth)
                    .statusCode()).isEqualTo(409);

            // 纯 orders 主体不能把 wf-orders-only 扩编为跨组工作流
            JsonNode ordersWfDetail = MAPPER.readTree(
                    send(http, "GET", base + "/workflows/wf-orders-only", null, ordersOnlyAuth).body());
            String expandToCrossBody = """
                    {
                      "dag": %s,
                      "version": %d
                    }
                    """.formatted(crossGroupDagJson, ordersWfDetail.path("version").asLong());
            HttpResponse<String> expandForbidden = send(
                    http, "PUT", base + "/workflows/wf-orders-only", expandToCrossBody, ordersOnlyAuth);
            assertThat(expandForbidden.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(expandForbidden.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 停用/启用与修订审计/回滚
            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/disable", "{\"reason\":\"演练停用\"}",
                    ordersOnlyAuth).statusCode()).isEqualTo(403);
            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/disable", "{\"reason\":\"演练停用\"}",
                    bothGroupsAuth).statusCode()).isEqualTo(200);
            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/enable", "{\"reason\":\"恢复启用\"}",
                    bothGroupsAuth).statusCode()).isEqualTo(200);

            assertThat(send(http, "GET", base + "/workflows/wf-cross-order-billing/revisions", null, ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);
            JsonNode revPage = MAPPER.readTree(
                    send(http, "GET", base + "/workflows/wf-cross-order-billing/revisions", null, bothGroupsAuth).body());
            assertThat(revPage.path("total").asLong()).isEqualTo(4L);

            assertThat(send(http, "GET", base + "/workflows/wf-cross-order-billing/revisions/1", null, ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);
            JsonNode rev1 = MAPPER.readTree(
                    send(http, "GET", base + "/workflows/wf-cross-order-billing/revisions/1", null, bothGroupsAuth).body());
            assertThat(rev1.path("snapshot").path("displayName").asText()).isEqualTo("跨组订单结算流");

            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/revisions/1/rollback",
                    "{}", readOnlyAuth).statusCode()).isEqualTo(403);
            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/revisions/1/rollback",
                    "{}", ordersOnlyAuth).statusCode()).isEqualTo(403);
            HttpResponse<String> rollbackResp = send(http, "POST",
                    base + "/workflows/wf-cross-order-billing/revisions/1/rollback",
                    "{\"reason\":\"回退至初始版本\"}", bothGroupsAuth);
            assertThat(rollbackResp.statusCode()).isEqualTo(200);
            JsonNode rollbackJson = MAPPER.readTree(rollbackResp.body());
            assertThat(rollbackJson.path("rollbackFromRevision").asLong()).isEqualTo(1L);
            assertThat(rollbackJson.path("workflow").path("displayName").asText()).isEqualTo("跨组订单结算流");
            assertThat(rollbackJson.path("revision").path("action").asText()).isEqualTo("ROLLBACK");

            // 5. 触发跨组工作流（首轮 billing 失败）与纯 orders 工作流（成功），验证权限/全包含过滤与断点续跑
            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/trigger", "{}", readOnlyAuth)
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "POST", base + "/workflows/wf-cross-order-billing/trigger", "{}", ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);
            HttpResponse<String> crossRunResp = send(http, "POST", base + "/workflows/wf-cross-order-billing/trigger",
                    "{\"input\":{\"orderNo\":\"ORD-125\"},\"bizKey\":\"biz-cross-1\"}", triggerOnlyAuth);
            assertThat(crossRunResp.statusCode()).isEqualTo(201);
            String crossRunId = MAPPER.readTree(crossRunResp.body()).path("id").asText();

            HttpResponse<String> ordersRunResp = send(http, "POST", base + "/workflows/wf-orders-only/trigger",
                    "{}", ordersOnlyAuth);
            assertThat(ordersRunResp.statusCode()).isEqualTo(201);
            String ordersRunId = MAPPER.readTree(ordersRunResp.body()).path("id").asText();

            awaitEventually(() -> "FAILED".equals(fetchRunStatus(http, base, crossRunId, superAuth)), 8_000L);
            awaitEventually(() -> "SUCCEEDED".equals(fetchRunStatus(http, base, ordersRunId, superAuth)), 8_000L);

            // GET /workflow-runs 列表与单详情的全包含隔离
            JsonNode ordersRuns = MAPPER.readTree(send(http, "GET", base + "/workflow-runs", null, ordersOnlyAuth).body());
            assertThat(ordersRuns.path("total").asLong()).isEqualTo(1L);
            assertThat(ordersRuns.path("items").get(0).path("id").asText()).isEqualTo(ordersRunId);

            JsonNode bothRuns = MAPPER.readTree(send(http, "GET", base + "/workflow-runs", null, bothGroupsAuth).body());
            assertThat(bothRuns.path("total").asLong()).isEqualTo(2L);

            HttpResponse<String> detailForbidden = send(
                    http, "GET", base + "/workflow-runs/" + crossRunId, null, ordersOnlyAuth);
            assertThat(detailForbidden.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(detailForbidden.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 跨租户探测返回 404
            assertThat(send(http, "GET", base + "/workflow-runs/" + crossRunId, null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "tenant-b")).statusCode())
                    .isEqualTo(404);

            JsonNode crossDetail = MAPPER.readTree(
                    send(http, "GET", base + "/workflow-runs/" + crossRunId, null, bothGroupsAuth).body());
            assertThat(crossDetail.path("run").path("status").asText()).isEqualTo("FAILED");
            assertThat(crossDetail.path("nodes")).hasSize(2);

            // 6. 不可变断点续跑：校验权限与全包含拦截 -> 修复 billing 后续跑 -> extract 零重跑且原 Run 不可变
            assertThat(send(http, "POST", base + "/workflow-runs/" + crossRunId + "/resume", "{}", readOnlyAuth)
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "POST", base + "/workflow-runs/" + crossRunId + "/resume", "{}", ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);

            int orderCallsBeforeResume = WorkflowAdminWebApp.ORDER_CALLS.get();
            WorkflowAdminWebApp.FAIL_BILLING.set(false);
            HttpResponse<String> resumeResp = send(
                    http, "POST", base + "/workflow-runs/" + crossRunId + "/resume", "{}", bothGroupsAuth);
            assertThat(resumeResp.statusCode()).isEqualTo(201);
            JsonNode resumeJson = MAPPER.readTree(resumeResp.body());
            assertThat(resumeJson.path("sourceRunId").asText()).isEqualTo(crossRunId);
            String resumedRunId = resumeJson.path("run").path("id").asText();
            assertThat(resumedRunId).isNotEqualTo(crossRunId);
            assertThat(resumeJson.path("run").path("resumedFromRunId").asText()).isEqualTo(crossRunId);

            awaitEventually(() -> "SUCCEEDED".equals(fetchRunStatus(http, base, resumedRunId, superAuth)), 8_000L);
            assertThat(WorkflowAdminWebApp.ORDER_CALLS.get()).isEqualTo(orderCallsBeforeResume);
            assertThat(WorkflowAdminWebApp.BILLING_CALLS.get()).isEqualTo(2);

            // 原 Run 仍保持 FAILED 不可变；对已 SUCCEEDED Run 再次续跑返 409 WORKFLOW_NOT_RESUMABLE
            assertThat(fetchRunStatus(http, base, crossRunId, superAuth)).isEqualTo("FAILED");
            HttpResponse<String> resumeSucceeded = send(
                    http, "POST", base + "/workflow-runs/" + resumedRunId + "/resume", "{}", superAuth);
            assertThat(resumeSucceeded.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(resumeSucceeded.body()).path("code").asText())
                    .isEqualTo("WORKFLOW_NOT_RESUMABLE");

            // 7. 取消（按 runId 与按 bizKey）与活跃运行删除保护 409
            String slowWfBody = """
                    {
                      "workflowKey": "wf-orders-slow-cancel",
                      "displayName": "可取消慢工作流",
                      "dag": {
                        "nodes": [{"id": "slow", "type": "TASK", "definitionKey": "wf-orders-slow"}],
                        "edges": []
                      },
                      "triggerType": "MANUAL"
                    }
                    """;
            assertThat(send(http, "POST", base + "/workflows", slowWfBody, ordersOnlyAuth).statusCode()).isEqualTo(201);
            String slowRunId = MAPPER.readTree(send(http, "POST", base + "/workflows/wf-orders-slow-cancel/trigger",
                    "{\"bizKey\":\"biz-slow-1\"}", ordersOnlyAuth).body()).path("id").asText();
            assertThat(WorkflowAdminWebApp.slowEntered.await(8, TimeUnit.SECONDS)).isTrue();

            // 存在活跃 Run 时删除定义返 409 ACTIVE_WORKFLOW_RUNS_EXIST
            HttpResponse<String> deleteActiveResp = send(
                    http, "DELETE", base + "/workflows/wf-orders-slow-cancel", null, ordersOnlyAuth);
            assertThat(deleteActiveResp.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(deleteActiveResp.body()).path("code").asText())
                    .isEqualTo("ACTIVE_WORKFLOW_RUNS_EXIST");

            // 缺少 EXECUTION_CANCEL 返 403；按 runId 取消成功
            assertThat(send(http, "POST", base + "/workflow-runs/" + slowRunId + "/cancel", null, readOnlyAuth)
                    .statusCode()).isEqualTo(403);
            HttpResponse<String> cancelResp = send(
                    http, "POST", base + "/workflow-runs/" + slowRunId + "/cancel", null, cancelOnlyAuth);
            assertThat(cancelResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(cancelResp.body()).path("result").asText())
                    .isIn("CANCEL_REQUESTED", "CANCELLED_IMMEDIATELY");
            awaitEventually(() -> "CANCELLED".equals(fetchRunStatus(http, base, slowRunId, superAuth)), 8_000L);

            // 延迟触发后按 bizKey 取消（同时校验跨组按 bizKey 取消返 403）
            assertThat(send(http, "POST", base + "/workflow-runs/cancel-by-biz-key",
                    "{\"workflowKey\":\"wf-cross-order-billing\",\"bizKey\":\"biz-any\"}", ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);
            String delayedRunId = MAPPER.readTree(send(http, "POST", base + "/workflows/wf-orders-slow-cancel/trigger",
                    "{\"delayMs\":600000,\"bizKey\":\"biz-delay-cancel\"}", ordersOnlyAuth).body()).path("id").asText();
            HttpResponse<String> cancelByBizResp = send(http, "POST", base + "/workflow-runs/cancel-by-biz-key",
                    "{\"workflowKey\":\"wf-orders-slow-cancel\",\"bizKey\":\"biz-delay-cancel\"}", ordersOnlyAuth);
            assertThat(cancelByBizResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(cancelByBizResp.body()).path("result").asText())
                    .isEqualTo("CANCELLED_IMMEDIATELY");
            assertThat(fetchRunStatus(http, base, delayedRunId, superAuth)).isEqualTo("CANCELLED");

            // 全部运行终态后删除工作流成功（204）；ordersOnlyAuth 删除跨组工作流返 403
            assertThat(send(http, "DELETE", base + "/workflows/wf-cross-order-billing", null, ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);
            assertThat(send(http, "DELETE", base + "/workflows/wf-orders-slow-cancel", null, ordersOnlyAuth)
                    .statusCode()).isEqualTo(204);
            assertThat(send(http, "GET", base + "/workflows/wf-orders-slow-cancel", null, superAuth).statusCode())
                    .isEqualTo(404);

            // 8. 纵深安全回归：受限主体取消跨组活跃 Run 返 403；缩编工作流去掉跨组节点后，
            //    历史跨组修订与 Diff 前序快照不得泄露，且同 bizKey 触发不能回读或改期仍在途的旧跨组 Run
            String crossDelayedRunId = MAPPER.readTree(send(http, "POST",
                    base + "/workflows/wf-cross-order-billing/trigger",
                    "{\"delayMs\":600000,\"bizKey\":\"biz-shrunk-guard\"}", superAuth).body()).path("id").asText();
            HttpResponse<String> cancelCrossForbidden = send(
                    http, "POST", base + "/workflow-runs/" + crossDelayedRunId + "/cancel", null, ordersOnlyAuth);
            assertThat(cancelCrossForbidden.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(cancelCrossForbidden.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            JsonNode crossLatest = MAPPER.readTree(
                    send(http, "GET", base + "/workflows/wf-cross-order-billing", null, superAuth).body());
            String shrinkBody = """
                    {
                      "dag": %s,
                      "version": %d,
                      "reason": "缩编为仅含 orders 节点"
                    }
                    """.formatted(ordersOnlyDagJson, crossLatest.path("version").asLong());
            assertThat(send(http, "PUT", base + "/workflows/wf-cross-order-billing", shrinkBody, superAuth)
                    .statusCode()).isEqualTo(200);

            // 缩编后 ordersOnlyAuth 查询修订列表仅见最新纯 orders 版本（total=1），且 Diff beforeValue 已遮蔽跨组拓扑
            JsonNode shrunkRevs = MAPPER.readTree(
                    send(http, "GET", base + "/workflows/wf-cross-order-billing/revisions", null, ordersOnlyAuth).body());
            assertThat(shrunkRevs.path("total").asLong()).isEqualTo(1L);
            assertThat(shrunkRevs.path("items")).hasSize(1);
            assertThat(shrunkRevs.toString()).doesNotContain("wf-billing-settle");
            assertThat(shrunkRevs.toString()).contains("REDACTED");
            assertThat(send(http, "GET", base + "/workflows/wf-cross-order-billing/revisions/1", null, ordersOnlyAuth)
                    .statusCode()).isEqualTo(403);

            // 缩编后 ordersOnlyAuth 携带同 bizKey 触发，不得回读或改期在途旧跨组 Run（均返 403）
            HttpResponse<String> triggerIgnoreConflict = send(http, "POST",
                    base + "/workflows/wf-cross-order-billing/trigger",
                    "{\"bizKey\":\"biz-shrunk-guard\",\"conflictPolicy\":\"IGNORE_EXISTING\"}", ordersOnlyAuth);
            assertThat(triggerIgnoreConflict.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(triggerIgnoreConflict.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");
            HttpResponse<String> triggerRescheduleConflict = send(http, "POST",
                    base + "/workflows/wf-cross-order-billing/trigger",
                    "{\"delayMs\":1000,\"bizKey\":\"biz-shrunk-guard\",\"conflictPolicy\":\"RESCHEDULE_IF_PENDING\"}",
                    ordersOnlyAuth);
            assertThat(triggerRescheduleConflict.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(triggerRescheduleConflict.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");
            assertThat(send(http, "POST", base + "/workflow-runs/" + crossDelayedRunId + "/cancel", null, superAuth)
                    .statusCode()).isEqualTo(200);

            // 9. 默认 Starter（未引入 CEL 插件）契约回归：/bootstrap 下发 capabilities.celExpression=false，
            //    且提交含 CEL 条件分支的工作流预校验立即返回 400 EXPRESSION_ENGINE_UNAVAILABLE
            HttpResponse<String> bootstrapResp = send(http, "GET", base + "/bootstrap", null, superAuth);
            assertThat(bootstrapResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(bootstrapResp.body())
                    .path("capabilities").path("celExpression").asBoolean()).isFalse();
            String celValidateBody = """
                    {
                      "dag": {
                        "nodes": [
                          {
                            "id": "gate",
                            "type": "CONDITION",
                            "branches": [
                              {"name": "cel", "expressionType": "CEL", "expression": "workflow.input.ok == true", "targetNodeId": "n1"}
                            ]
                          },
                          {"id": "n1", "type": "TASK", "definitionKey": "wf-orders-extract"}
                        ],
                        "edges": [{"from": "gate", "to": "n1"}]
                      }
                    }
                    """;
            HttpResponse<String> celUnavailable = send(http, "POST", base + "/workflows/validate", celValidateBody, superAuth);
            assertThat(celUnavailable.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(celUnavailable.body()).path("code").asText())
                    .isEqualTo("EXPRESSION_ENGINE_UNAVAILABLE");
        }
    }

    private static String fetchRunStatus(HttpClient http,
                                         String base,
                                         String runId,
                                         Map<String, String> auth) {
        try {
            HttpResponse<String> r = send(http, "GET", base + "/workflow-runs/" + runId, null, auth);
            if (r.statusCode() != 200) {
                return "";
            }
            return MAPPER.readTree(r.body()).path("run").path("status").asText();
        } catch (Exception ex) {
            return "";
        }
    }

    private static HttpResponse<String> send(HttpClient http,
                                             String method,
                                             String url,
                                             String body,
                                             Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        headers.forEach(builder::header);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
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
