package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.spring.annotation.AtengJob;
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
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 真实 Spring Boot 3.5 WebMVC 全链路集成测试：
 * <ul>
 *   <li>非根 {@code server.servlet.context-path=/biz-app} 与反向代理 {@code X-Forwarded-Prefix: /gw}；</li>
 *   <li>全部 19 个控制面 REST 端点、标准分页与 OpenAPI 3.1.0 契约端点；</li>
 *   <li>6 项 {@link JobPermission} 强校验与 RFC 9457 {@code 401}/{@code 403}/{@code 404}/{@code 409}/{@code 400}；</li>
 *   <li>{@link TenantScopeResolver} 行级隔离、{@code tenant:admin} 跨租户与 {@code global} 域治理；</li>
 *   <li>{@code allowedWorkerGroups} 部门级数据域强过滤与操作人审计归因；</li>
 *   <li>人工重跑派生全新不可变 {@code JobExecution} 与 {@code CSP: frame-ancestors} 响应头。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AtengJobAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    record OrderPayload(String orderId, int amount) {
    }

    @SpringBootApplication
    static class WebHostApp {

        @Bean
        OrderJobs orderJobs() {
            return new OrderJobs();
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
                    case "token-reader" -> Optional.of(new JobPrincipal(
                            "reader-1", "只读访客", Set.of(JobPermission.READ), Set.of()));
                    case "token-orders-ops" -> Optional.of(new JobPrincipal(
                            "ops-orders", "订单运维",
                            Set.of(JobPermission.READ, JobPermission.DEFINITION_WRITE,
                                    JobPermission.EXECUTION_TRIGGER, JobPermission.EXECUTION_CANCEL),
                            Set.of("orders")));
                    case "token-no-perm" -> Optional.of(new JobPrincipal(
                            "guest-1", "无权账号", Set.of(), Set.of()));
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

    static class OrderJobs {
        @AtengJob(
                name = "order-sync",
                tenantId = "tenant-a",
                workerGroup = "orders",
                cron = "0 */10 * * * *",
                zoneId = "Asia/Shanghai",
                description = "订单同步任务"
        )
        public JobResult syncOrder(JobContext ctx, OrderPayload payload) {
            return JobResult.ok("synced:" + (payload == null ? "empty" : payload.orderId()));
        }

        @AtengJob(
                name = "billing-close",
                tenantId = "tenant-a",
                workerGroup = "billing",
                description = "账单结算任务"
        )
        public JobResult closeBilling(JobContext ctx) {
            return JobResult.ok("billed");
        }
    }

    @Test
    void verifiesAllAdminEndpointsPermissionsTenantScopeWorkerGroupsRerunAndCsp() throws Exception {
        String dbUrl = "jdbc:h2:mem:admin_web_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newHttpClient();

        try (ConfigurableApplicationContext ctx = new SpringApplication(WebHostApp.class).run(
                "--server.port=0",
                "--server.servlet.context-path=/biz-app",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=60ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true",
                "--ateng.job.console.base-path=/ops-job",
                "--ateng.job.console.frame-ancestors[0]='self'",
                "--ateng.job.console.frame-ancestors[1]=https://portal.example:8443"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/biz-app/ops-job/api/v1";

            // 1. 未认证返回 401 RFC 9457
            HttpResponse<String> unauth = send(http, "GET", base + "/bootstrap", null, Map.of());
            assertThat(unauth.statusCode()).isEqualTo(401);
            assertThat(unauth.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
            assertThat(unauth.headers().firstValue("Content-Security-Policy").orElse(""))
                    .isEqualTo("frame-ancestors 'self' https://portal.example:8443");
            assertThat(unauth.headers().firstValue("X-Content-Type-Options").orElse("")).isEqualTo("nosniff");
            assertThat(unauth.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
            assertThat(MAPPER.readTree(unauth.body()).path("code").asText()).isEqualTo("UNAUTHORIZED");

            // 2. bootstrap：无业务权限仍可读自身主体与动态反向代理前缀
            HttpResponse<String> bootGuest = send(http, "GET", base + "/bootstrap?embed=true", null,
                    Map.of("Authorization", "Bearer token-no-perm", "X-Forwarded-Prefix", "/gw"));
            assertThat(bootGuest.statusCode()).isEqualTo(200);
            JsonNode bootJson = MAPPER.readTree(bootGuest.body());
            assertThat(bootJson.path("apiPrefix").asText()).isEqualTo("/gw/biz-app/ops-job/api/v1");
            assertThat(bootJson.path("basePath").asText()).isEqualTo("/gw/biz-app/ops-job");
            assertThat(bootJson.path("embedMode").asBoolean()).isTrue();
            assertThat(bootJson.path("principal").path("id").asText()).isEqualTo("guest-1");
            assertThat(bootJson.path("principal").path("permissions")).isEmpty();
            assertThat(bootJson.path("tenantScope").path("multiTenantEnabled").asBoolean()).isTrue();
            assertThat(bootJson.path("tenantScope").path("current").asText()).isEqualTo("tenant-a");

            // 3. 缺权访问返回 403 PERMISSION_DENIED + requiredPermission
            HttpResponse<String> deniedRead = send(http, "GET", base + "/definitions", null,
                    Map.of("Authorization", "Bearer token-no-perm"));
            assertThat(deniedRead.statusCode()).isEqualTo(403);
            JsonNode deniedReadBody = MAPPER.readTree(deniedRead.body());
            assertThat(deniedReadBody.path("code").asText()).isEqualTo("PERMISSION_DENIED");
            assertThat(deniedReadBody.path("requiredPermission").asText()).isEqualTo("ateng-job:read");

            HttpResponse<String> deniedTrigger = send(http, "POST", base + "/definitions/order-sync/trigger", "{}",
                    Map.of("Authorization", "Bearer token-reader"));
            assertThat(deniedTrigger.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(deniedTrigger.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:execution:trigger");

            // 4. 非 tenant:admin 跨租户切换返回 403 TENANT_ADMIN
            HttpResponse<String> deniedTenantSwitch = send(http, "GET", base + "/definitions", null,
                    Map.of("Authorization", "Bearer token-reader", "X-Tenant-Id", "tenant-b"));
            assertThat(deniedTenantSwitch.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(deniedTenantSwitch.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:tenant:admin");

            // 5. allowedWorkerGroups 强过滤（订单运维只能看到 orders，不能访问 billing）
            HttpResponse<String> opsDefs = send(http, "GET", base + "/definitions", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(opsDefs.statusCode()).isEqualTo(200);
            JsonNode opsDefsJson = MAPPER.readTree(opsDefs.body());
            assertThat(opsDefsJson.path("total").asLong()).isEqualTo(1L);
            assertThat(opsDefsJson.path("items").get(0).path("definitionKey").asText()).isEqualTo("order-sync");

            HttpResponse<String> opsForbiddenGroup = send(http, "GET", base + "/definitions/billing-close", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(opsForbiddenGroup.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(opsForbiddenGroup.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            HttpResponse<String> opsHandlers = send(http, "GET", base + "/handlers", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(opsHandlers.statusCode()).isEqualTo(200);
            assertThat(opsHandlers.body()).contains("order-sync").doesNotContain("billing-close");

            HttpResponse<String> opsForbiddenNodes = send(http, "GET", base + "/nodes?workerGroup=billing", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(opsForbiddenNodes.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(opsForbiddenNodes.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 非支持 HTTP 方法由 Spring MVC 原生返回 405（HandlerMapping 阶段未进入控制器作用域，不干扰宿主）
            HttpResponse<String> methodNotAllowed = send(http, "DELETE", base + "/bootstrap", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(methodNotAllowed.statusCode()).isEqualTo(405);

            // 非法枚举查询参数进入控制器作用域，验证 AdminExceptionHandler 精确返回 RFC 9457 400 而非吞成 500
            HttpResponse<String> badEnumParam = send(http, "GET", base + "/nodes?status=BOGUS", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(badEnumParam.statusCode()).isEqualTo(400);
            assertThat(badEnumParam.headers().firstValue("Content-Type").orElse(""))
                    .contains("application/problem+json");
            assertThat(MAPPER.readTree(badEnumParam.body()).path("code").asText())
                    .isEqualTo("INVALID_ARGUMENT");

            // 6. handlers / schema / cron preview / openapi
            HttpResponse<String> handlersResp = send(http, "GET", base + "/handlers", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(handlersResp.statusCode()).isEqualTo(200);
            assertThat(handlersResp.body()).contains("order-sync").contains("billing-close");

            HttpResponse<String> schemaResp = send(http, "GET", base + "/definitions/order-sync/schema", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(schemaResp.statusCode()).isEqualTo(200);
            assertThat(schemaResp.body()).contains("https://json-schema.org/draft/2020-12/schema");

            HttpResponse<String> cronOk = send(http, "POST", base + "/cron/preview",
                    "{\"expression\":\"0 0 9 * * MON-FRI\",\"zoneId\":\"Asia/Shanghai\",\"count\":3}",
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(cronOk.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(cronOk.body()).path("nextTimes")).hasSize(3);

            HttpResponse<String> cronBad = send(http, "POST", base + "/cron/preview",
                    "{\"expression\":\"invalid cron\",\"zoneId\":\"UTC\",\"count\":3}",
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(cronBad.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(cronBad.body()).path("code").asText()).isEqualTo("INVALID_CRON");

            HttpResponse<String> cronBadZone = send(http, "POST", base + "/cron/preview",
                    "{\"expression\":\"0 0 9 * * *\",\"zoneId\":\"Invalid/Zone\",\"count\":3}",
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(cronBadZone.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(cronBadZone.body()).path("code").asText()).isEqualTo("INVALID_TIMEZONE");

            HttpResponse<String> openApiResp = send(http, "GET", base + "/openapi.json", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(openApiResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(openApiResp.body()).path("openapi").asText()).isEqualTo("3.1.0");

            // 7. 定义 CRUD、global 域管理、启停与审计归因（updated_by）
            String createGlobal = """
                    {
                      "definitionKey": "global-audit",
                      "workerGroup": "orders",
                      "handlerName": "order-sync",
                      "displayName": "全局审计任务",
                      "triggerType": "MANUAL"
                    }
                    """;
            HttpResponse<String> createdGlobal = send(http, "POST", base + "/definitions", createGlobal,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "global"));
            assertThat(createdGlobal.statusCode()).isEqualTo(201);
            JsonNode globalDef = MAPPER.readTree(createdGlobal.body());
            assertThat(globalDef.path("tenantId").asText()).isEqualTo("global");
            assertThat(globalDef.path("updatedBy").asText()).isEqualTo("super-1");

            // 非 tenant:admin 尝试创建 global 定义返回 403 TENANT_ADMIN
            HttpResponse<String> opsCreateGlobal = send(http, "POST", base + "/definitions", createGlobal,
                    Map.of("Authorization", "Bearer token-orders-ops", "X-Tenant-Id", "global"));
            assertThat(opsCreateGlobal.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(opsCreateGlobal.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:tenant:admin");

            // 缺少乐观锁 version 更新返回 400 VERSION_REQUIRED
            HttpResponse<String> missingVersionUpdate = send(http, "PUT", base + "/definitions/order-sync",
                    "{\"displayName\":\"missing-version\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(missingVersionUpdate.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(missingVersionUpdate.body()).path("code").asText())
                    .isEqualTo("VERSION_REQUIRED");

            String updateBody = """
                    {
                      "displayName": "订单同步任务-已更新",
                      "triggerType": "CRON",
                      "triggerConfig": "{\\"cron\\":\\"0 */15 * * * *\\",\\"zoneId\\":\\"Asia/Shanghai\\"}",
                      "version": 0
                    }
                    """;
            HttpResponse<String> updatedDef = send(http, "PUT", base + "/definitions/order-sync", updateBody,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(updatedDef.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(updatedDef.body()).path("updatedBy").asText()).isEqualTo("ops-orders");
            assertThat(MAPPER.readTree(updatedDef.body()).path("version").asLong()).isEqualTo(1L);

            // 乐观锁冲突返回 409
            HttpResponse<String> staleUpdate = send(http, "PUT", base + "/definitions/order-sync", updateBody,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(staleUpdate.statusCode()).isEqualTo(409);

            HttpResponse<String> disabled = send(http, "POST", base + "/definitions/global-audit/disable", null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "global"));
            assertThat(disabled.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(disabled.body()).path("enabled").asBoolean()).isFalse();

            HttpResponse<String> enabled = send(http, "POST", base + "/definitions/global-audit/enable", null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "global"));
            assertThat(enabled.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(enabled.body()).path("enabled").asBoolean()).isTrue();

            HttpResponse<String> deleted = send(http, "DELETE", base + "/definitions/global-audit", null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "global"));
            assertThat(deleted.statusCode()).isEqualTo(204);

            // 8. 手动触发、精确时间窗检索、取消与人工重跑派生全新不可变实例
            String triggerPayload = """
                    {"params":{"orderId":"ORD-2026","amount":99},"bizKey":"bk-web-1"}
                    """;
            String beforeTriggerIso = Instant.now().minusSeconds(2).toString();
            HttpResponse<String> triggered = send(http, "POST", base + "/definitions/order-sync/trigger",
                    triggerPayload, Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(triggered.statusCode()).isEqualTo(201);
            JsonNode execJson = MAPPER.readTree(triggered.body());
            String execId = execJson.path("id").asText();
            assertThat(execJson.path("triggeredBy").asText()).isEqualTo("ops-orders");
            assertThat(execJson.path("triggerSource").asText()).isEqualTo("MANUAL");

            // 等待执行到达 SUCCEEDED
            awaitSucceeded(http, base, execId);
            String afterTriggerIso = Instant.now().plusSeconds(2).toString();

            // 跨租户读取单条执行返回 404 防探测
            HttpResponse<String> crossTenantExec = send(http, "GET", base + "/executions/" + execId, null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "tenant-b"));
            assertThat(crossTenantExec.statusCode()).isEqualTo(404);

            // 精确到秒 ISO-8601 时间窗检索
            String queryUrl = base + "/executions?definitionKey=order-sync&status=SUCCEEDED&from="
                    + beforeTriggerIso + "&to=" + afterTriggerIso + "&page=1&size=10";
            HttpResponse<String> execPageResp = send(http, "GET", queryUrl, null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(execPageResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(execPageResp.body()).path("total").asLong()).isGreaterThanOrEqualTo(1L);

            // 非法 params JSON 字符串返回 400 INVALID_PARAMS_JSON
            HttpResponse<String> badParamsTrigger = send(http, "POST", base + "/definitions/order-sync/trigger",
                    "{\"params\":\"{not-json\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(badParamsTrigger.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(badParamsTrigger.body()).path("code").asText())
                    .isEqualTo("INVALID_PARAMS_JSON");

            // 人工重跑派生全新不可变实例（保留原快照与原终态）
            JsonNode beforeRerun = MAPPER.readTree(send(http, "GET", base + "/executions/" + execId, null,
                    Map.of("Authorization", "Bearer token-orders-ops")).body());
            HttpResponse<String> rerunResp = send(http, "POST", base + "/executions/" + execId + "/rerun", "{}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(rerunResp.statusCode()).isEqualTo(201);
            JsonNode rerunJson = MAPPER.readTree(rerunResp.body());
            String newExecId = rerunJson.path("execution").path("id").asText();
            assertThat(rerunJson.path("sourceExecutionId").asText()).isEqualTo(execId);
            assertThat(newExecId).isNotEqualTo(execId);
            assertThat(rerunJson.path("execution").path("triggerSource").asText()).isEqualTo("RERUN");
            assertThat(rerunJson.path("execution").path("triggeredBy").asText()).isEqualTo("ops-orders");
            assertThat(rerunJson.path("execution").path("paramsSnapshot").asText()).contains("ORD-2026");

            // 回查原执行实例，确认关键字段完全不可变
            JsonNode afterRerun = MAPPER.readTree(send(http, "GET", base + "/executions/" + execId, null,
                    Map.of("Authorization", "Bearer token-orders-ops")).body());
            assertThat(afterRerun.path("status").asText()).isEqualTo(beforeRerun.path("status").asText());
            assertThat(afterRerun.path("attempt").asInt()).isEqualTo(beforeRerun.path("attempt").asInt());
            assertThat(afterRerun.path("triggerSource").asText()).isEqualTo(beforeRerun.path("triggerSource").asText());
            assertThat(afterRerun.path("triggeredBy").asText()).isEqualTo(beforeRerun.path("triggeredBy").asText());
            assertThat(afterRerun.path("paramsSnapshot").asText()).isEqualTo(beforeRerun.path("paramsSnapshot").asText());
            assertThat(afterRerun.path("updatedAt").asLong()).isEqualTo(beforeRerun.path("updatedAt").asLong());

            // 延迟触发后验证：带活跃执行阻断删除(409)、缺权取消(403)、授权取消(200)
            HttpResponse<String> delayedResp = send(http, "POST", base + "/definitions/order-sync/trigger",
                    "{\"delayMs\":60000,\"bizKey\":\"bk-cancel-1\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(delayedResp.statusCode()).isEqualTo(201);
            String delayedId = MAPPER.readTree(delayedResp.body()).path("id").asText();

            HttpResponse<String> deleteActiveBlocked = send(http, "DELETE", base + "/definitions/order-sync", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(deleteActiveBlocked.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(deleteActiveBlocked.body()).path("code").asText())
                    .isEqualTo("ACTIVE_EXECUTIONS_EXIST");

            HttpResponse<String> deniedCancel = send(http, "POST", base + "/executions/" + delayedId + "/cancel", null,
                    Map.of("Authorization", "Bearer token-reader"));
            assertThat(deniedCancel.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(deniedCancel.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:execution:cancel");

            HttpResponse<String> cancelResp = send(http, "POST", base + "/executions/" + delayedId + "/cancel", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(cancelResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(cancelResp.body()).path("result").asText())
                    .isEqualTo("CANCELLED_IMMEDIATELY");
            assertThat(MAPPER.readTree(cancelResp.body()).path("cancelledBy").asText()).isEqualTo("ops-orders");

            // 9. overview/metrics 与 nodes 端点（含 allowedWorkerGroups 数据域裁剪）
            HttpResponse<String> metricsResp = send(http, "GET", base + "/overview/metrics?buckets=4", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(metricsResp.statusCode()).isEqualTo(200);
            JsonNode metricsJson = MAPPER.readTree(metricsResp.body());
            assertThat(metricsJson.path("totalDefinitions").asLong()).isEqualTo(2L);
            assertThat(metricsJson.path("trend")).hasSize(4);

            HttpResponse<String> opsMetricsResp = send(http, "GET", base + "/overview/metrics?buckets=4", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(opsMetricsResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(opsMetricsResp.body()).path("totalDefinitions").asLong()).isEqualTo(1L);

            HttpResponse<String> opsExecList = send(http, "GET", base + "/executions?page=1&size=10", null,
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(opsExecList.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(opsExecList.body()).path("total").asLong()).isGreaterThanOrEqualTo(1L);

            HttpResponse<String> nodesResp = send(http, "GET", base + "/nodes?page=1&size=10", null,
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(nodesResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(nodesResp.body()).path("total").asLong()).isGreaterThanOrEqualTo(1L);

            // 10. 默认策略收敛（SKIP / 5000ms）与物理列宽前置校验（400 INVALID_ARGUMENT）
            assertThat(globalDef.path("overlappingPolicy").asText()).isEqualTo("SKIP");
            assertThat(globalDef.path("retryBackoffMs").asLong()).isEqualTo(5_000L);

            HttpResponse<String> oversizedKeyResp = send(http, "POST", base + "/definitions",
                    "{\"definitionKey\":\"" + "k".repeat(129) + "\",\"handlerName\":\"order-sync\",\"workerGroup\":\"orders\"}",
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(oversizedKeyResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(oversizedKeyResp.body()).path("code").asText()).isEqualTo("INVALID_ARGUMENT");

            HttpResponse<String> oversizedBizKeyResp = send(http, "POST", base + "/definitions/order-sync/trigger",
                    "{\"bizKey\":\"" + "b".repeat(256) + "\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(oversizedBizKeyResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(oversizedBizKeyResp.body()).path("code").asText()).isEqualTo("INVALID_ARGUMENT");

            // 11. POST /executions/cancel-by-biz-key 权限、工作组数据域与原子取消闭环
            HttpResponse<String> delayedBizTrigger = send(http, "POST", base + "/definitions/order-sync/trigger",
                    "{\"delayMs\":60000,\"bizKey\":\"bk-cancel-api-1\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(delayedBizTrigger.statusCode()).isEqualTo(201);

            HttpResponse<String> deniedCancelByBizKey = send(http, "POST", base + "/executions/cancel-by-biz-key",
                    "{\"definitionKey\":\"order-sync\",\"bizKey\":\"bk-cancel-api-1\"}",
                    Map.of("Authorization", "Bearer token-reader"));
            assertThat(deniedCancelByBizKey.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(deniedCancelByBizKey.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:execution:cancel");

            HttpResponse<String> forbiddenGroupCancel = send(http, "POST", base + "/executions/cancel-by-biz-key",
                    "{\"definitionKey\":\"billing-close\",\"bizKey\":\"any-bk\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(forbiddenGroupCancel.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(forbiddenGroupCancel.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            HttpResponse<String> missingDefCancel = send(http, "POST", base + "/executions/cancel-by-biz-key",
                    "{\"definitionKey\":\"non-existent-def\",\"bizKey\":\"any-bk\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(missingDefCancel.statusCode()).isEqualTo(404);

            HttpResponse<String> okCancelByBizKey = send(http, "POST", base + "/executions/cancel-by-biz-key",
                    "{\"definitionKey\":\"order-sync\",\"bizKey\":\"bk-cancel-api-1\"}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(okCancelByBizKey.statusCode()).isEqualTo(200);
            JsonNode cancelByBizJson = MAPPER.readTree(okCancelByBizKey.body());
            assertThat(cancelByBizJson.path("result").asText()).isEqualTo("CANCELLED_IMMEDIATELY");
            assertThat(cancelByBizJson.path("cancelledBy").asText()).isEqualTo("ops-orders");
            assertThat(cancelByBizJson.path("tenantId").asText()).isEqualTo("tenant-a");

            // 12. POST /definitions/batch-disable & batch-enable 权限、global 保护与逐项工作组强校验
            HttpResponse<String> deniedBatch = send(http, "POST", base + "/definitions/batch-disable",
                    "{\"definitionKeys\":[\"order-sync\"]}",
                    Map.of("Authorization", "Bearer token-reader"));
            assertThat(deniedBatch.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(deniedBatch.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:definition:write");

            HttpResponse<String> deniedGlobalBatch = send(http, "POST", base + "/definitions/batch-disable",
                    "{\"definitionKeys\":[\"order-sync\"]}",
                    Map.of("Authorization", "Bearer token-orders-ops", "X-Tenant-Id", "global"));
            assertThat(deniedGlobalBatch.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(deniedGlobalBatch.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:tenant:admin");

            HttpResponse<String> emptyBatch = send(http, "POST", base + "/definitions/batch-disable",
                    "{\"definitionKeys\":[]}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(emptyBatch.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(emptyBatch.body()).path("code").asText()).isEqualTo("INVALID_ARGUMENT");

            HttpResponse<String> partialBatchDisable = send(http, "POST", base + "/definitions/batch-disable",
                    "{\"definitionKeys\":[\"order-sync\",\"billing-close\",\"missing-key\"]}",
                    Map.of("Authorization", "Bearer token-orders-ops"));
            assertThat(partialBatchDisable.statusCode()).isEqualTo(200);
            JsonNode batchDisableJson = MAPPER.readTree(partialBatchDisable.body());
            assertThat(batchDisableJson.path("enabled").asBoolean()).isFalse();
            assertThat(batchDisableJson.path("total").asInt()).isEqualTo(3);
            assertThat(batchDisableJson.path("succeededCount").asInt()).isEqualTo(1);
            assertThat(batchDisableJson.path("failedCount").asInt()).isEqualTo(2);
            assertThat(batchDisableJson.path("succeededKeys").get(0).asText()).isEqualTo("order-sync");
            assertThat(batchDisableJson.path("failed").toString())
                    .contains("WORKER_GROUP_FORBIDDEN")
                    .contains("NOT_FOUND");

            // 确认 billing-close 未被越权修改，order-sync 已停用
            JsonNode billingCheck = MAPPER.readTree(send(http, "GET", base + "/definitions/billing-close", null,
                    Map.of("Authorization", "Bearer token-super")).body());
            assertThat(billingCheck.path("enabled").asBoolean()).isTrue();
            JsonNode orderCheckDisabled = MAPPER.readTree(send(http, "GET", base + "/definitions/order-sync", null,
                    Map.of("Authorization", "Bearer token-super")).body());
            assertThat(orderCheckDisabled.path("enabled").asBoolean()).isFalse();

            HttpResponse<String> batchEnableResp = send(http, "POST", base + "/definitions/batch-enable",
                    "{\"definitionKeys\":[\"order-sync\",\"billing-close\"]}",
                    Map.of("Authorization", "Bearer token-super"));
            assertThat(batchEnableResp.statusCode()).isEqualTo(200);
            JsonNode batchEnableJson = MAPPER.readTree(batchEnableResp.body());
            assertThat(batchEnableJson.path("enabled").asBoolean()).isTrue();
            assertThat(batchEnableJson.path("succeededCount").asInt()).isEqualTo(2);
            assertThat(batchEnableJson.path("failedCount").asInt()).isEqualTo(0);
        }
    }

    private static void awaitSucceeded(HttpClient http, String base, String executionId) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = send(http, "GET", base + "/executions/" + executionId, null,
                    Map.of("Authorization", "Bearer token-super"));
            if (resp.statusCode() == 200) {
                String status = MAPPER.readTree(resp.body()).path("status").asText();
                if ("SUCCEEDED".equals(status)) {
                    return;
                }
            }
            Thread.sleep(30);
        }
        throw new AssertionError("等待执行到达 SUCCEEDED 超时: " + executionId);
    }

    private static HttpResponse<String> send(HttpClient http,
                                             String method,
                                             String url,
                                             String jsonBody,
                                             Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url));
        headers.forEach(builder::header);
        if (jsonBody != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
