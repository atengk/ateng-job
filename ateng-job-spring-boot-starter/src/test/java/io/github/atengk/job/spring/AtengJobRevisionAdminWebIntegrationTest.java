package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 {@code DefinitionRevision} 控制面 REST API、字段 Diff、追加式回滚、
 * 既有权限原子 403 拦截与 {@code allowedWorkerGroups} 数据域隔离集成测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobRevisionAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class RevisionWebApp {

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
                            "platform-admin", "平台超管", JobPermission.all(), Set.of()));
                    case "token-orders-ops" -> Optional.of(new JobPrincipal(
                            "orders-ops", "订单组运维",
                            Set.of(JobPermission.READ, JobPermission.DEFINITION_WRITE),
                            Set.of("orders")));
                    case "token-orders-ro" -> Optional.of(new JobPrincipal(
                            "orders-ro", "订单组只读",
                            Set.of(JobPermission.READ),
                            Set.of("orders")));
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
    void verifiesRevisionsQueryDetailRollbackPermissionsAndWorkerGroupIsolation() throws Exception {
        String dbUrl = "jdbc:h2:mem:revision_admin_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newHttpClient();

        try (ConfigurableApplicationContext ctx = new SpringApplication(RevisionWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. 订单组运维创建定义（rev 1: CREATE）-> 更新（rev 2: UPDATE）-> 停用（rev 3: DISABLE）
            HttpResponse<String> createdResp = send(http, "POST", base + "/definitions",
                    "token-orders-ops", null, MAPPER.writeValueAsString(Map.of(
                            "definitionKey", "order-sync",
                            "workerGroup", "orders",
                            "handlerName", "order-sync-handler",
                            "displayName", "订单同步 V1",
                            "triggerType", "CRON",
                            "triggerConfig", "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"Asia/Shanghai\"}",
                            "maxRetries", 1,
                            "executionMode", "CLUSTER",
                            "enabled", true,
                            "reason", "首次上线订单同步"
                    )));
            assertThat(createdResp.statusCode()).isEqualTo(201);
            long v0 = MAPPER.readTree(createdResp.body()).path("version").asLong();

            HttpResponse<String> updatedResp = send(http, "PUT", base + "/definitions/order-sync",
                    "token-orders-ops", null, MAPPER.writeValueAsString(Map.of(
                            "displayName", "订单同步 V2",
                            "maxRetries", 5,
                            "executionMode", "BROADCAST",
                            "version", v0,
                            "reason", "误切广播并加大重试"
                    )));
            assertThat(updatedResp.statusCode()).isEqualTo(200);

            HttpResponse<String> disabledResp = send(http, "POST", base + "/definitions/order-sync/disable",
                    "token-orders-ops", null, null);
            assertThat(disabledResp.statusCode()).isEqualTo(200);
            long v2 = MAPPER.readTree(disabledResp.body()).path("version").asLong();
            assertThat(MAPPER.readTree(disabledResp.body()).path("enabled").asBoolean()).isFalse();

            // 2. 分页倒序查询与 action 过滤（只读用户 token-orders-ro 具备 ateng-job:read 可正常读取）
            HttpResponse<String> listPage1 = send(http, "GET", base + "/definitions/order-sync/revisions?page=1&size=2",
                    "token-orders-ro", null, null);
            assertThat(listPage1.statusCode()).isEqualTo(200);
            JsonNode page1Json = MAPPER.readTree(listPage1.body());
            assertThat(page1Json.path("total").asLong()).isEqualTo(3L);
            assertThat(page1Json.path("items")).hasSize(2);
            assertThat(page1Json.path("items").get(0).path("revisionNo").asLong()).isEqualTo(3L);
            assertThat(page1Json.path("items").get(0).path("action").asText()).isEqualTo("DISABLE");
            assertThat(page1Json.path("items").get(1).path("revisionNo").asLong()).isEqualTo(2L);
            assertThat(page1Json.path("items").get(1).path("reason").asText()).isEqualTo("误切广播并加大重试");

            HttpResponse<String> filtered = send(http, "GET", base + "/definitions/order-sync/revisions?action=UPDATE",
                    "token-orders-ro", null, null);
            assertThat(filtered.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(filtered.body()).path("total").asLong()).isEqualTo(1L);

            // 3. 单版本详情查询（含完整 snapshot 与 diff）
            HttpResponse<String> detailResp = send(http, "GET", base + "/definitions/order-sync/revisions/2",
                    "token-orders-ro", null, null);
            assertThat(detailResp.statusCode()).isEqualTo(200);
            JsonNode detailJson = MAPPER.readTree(detailResp.body());
            assertThat(detailJson.path("revisionNo").asLong()).isEqualTo(2L);
            assertThat(detailJson.path("snapshot").path("executionMode").asText()).isEqualTo("BROADCAST");
            assertThat(detailJson.path("snapshot").path("maxRetries").asInt()).isEqualTo(5);
            assertThat(detailJson.path("diff")).isNotEmpty();

            // 非法 revisionNo=0 -> 400；不存在 revisionNo=99 -> 404
            assertThat(send(http, "GET", base + "/definitions/order-sync/revisions/0",
                    "token-orders-ro", null, null).statusCode()).isEqualTo(400);
            assertThat(send(http, "GET", base + "/definitions/order-sync/revisions/99",
                    "token-orders-ro", null, null).statusCode()).isEqualTo(404);

            // 4. 权限 403 拦截：匿名 401；只读用户回滚 403（缺少 ateng-job:definition:write）
            assertThat(send(http, "GET", base + "/definitions/order-sync/revisions", null, null, null).statusCode())
                    .isEqualTo(401);
            HttpResponse<String> roRollback = send(http, "POST", base + "/definitions/order-sync/revisions/1/rollback",
                    "token-orders-ro", null, MAPPER.writeValueAsString(Map.of("reason", "越权尝试")));
            assertThat(roRollback.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(roRollback.body()).path("requiredPermission").asText())
                    .isEqualTo("ateng-job:definition:write");

            // 5. 乐观锁冲突回滚 -> 409 VERSION_CONFLICT
            HttpResponse<String> conflictRollback = send(http, "POST",
                    base + "/definitions/order-sync/revisions/1/rollback",
                    "token-orders-ops", null,
                    MAPPER.writeValueAsString(Map.of("version", 0, "reason", "过旧版本")));
            assertThat(conflictRollback.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(conflictRollback.body()).path("code").asText()).isEqualTo("VERSION_CONFLICT");

            // 6. 正确版本回滚至 rev 1：还原字段、重算 nextFireAt、追加 rev 4 (ROLLBACK) 并记录原因与操作人
            HttpResponse<String> rollbackOk = send(http, "POST",
                    base + "/definitions/order-sync/revisions/1/rollback",
                    "token-orders-ops", null,
                    MAPPER.writeValueAsString(Map.of("version", v2, "reason", "生产紧急回滚至 V1")));
            assertThat(rollbackOk.statusCode()).isEqualTo(200);
            JsonNode rollbackJson = MAPPER.readTree(rollbackOk.body());
            assertThat(rollbackJson.path("rollbackFromRevision").asLong()).isEqualTo(1L);
            assertThat(rollbackJson.path("definition").path("displayName").asText()).isEqualTo("订单同步 V1");
            assertThat(rollbackJson.path("definition").path("maxRetries").asInt()).isEqualTo(1);
            assertThat(rollbackJson.path("definition").path("executionMode").asText()).isEqualTo("CLUSTER");
            assertThat(rollbackJson.path("definition").path("enabled").asBoolean()).isTrue();
            assertThat(rollbackJson.path("definition").path("nextFireAt").asLong()).isPositive();
            assertThat(rollbackJson.path("revision").path("revisionNo").asLong()).isEqualTo(4L);
            assertThat(rollbackJson.path("revision").path("action").asText()).isEqualTo("ROLLBACK");
            assertThat(rollbackJson.path("revision").path("rollbackFromRevision").asLong()).isEqualTo(1L);
            assertThat(rollbackJson.path("revision").path("reason").asText()).isEqualTo("生产紧急回滚至 V1");
            assertThat(rollbackJson.path("revision").path("operator").asText()).isEqualTo("orders-ops");

            // 7. 工作组数据域隔离 & 防借回滚跨工作组提权
            // 7a. 平台超管在 payments 组创建定义 -> orders-ops 查看历史与回滚一律 403
            HttpResponse<String> payCreated = send(http, "POST", base + "/definitions",
                    "token-super", null, MAPPER.writeValueAsString(Map.of(
                            "definitionKey", "pay-settle",
                            "workerGroup", "payments",
                            "handlerName", "pay-handler",
                            "triggerType", "MANUAL"
                    )));
            assertThat(payCreated.statusCode()).isEqualTo(201);
            long payV0 = MAPPER.readTree(payCreated.body()).path("version").asLong();

            assertThat(send(http, "GET", base + "/definitions/pay-settle/revisions",
                    "token-orders-ops", null, null).statusCode()).isEqualTo(403);
            assertThat(send(http, "GET", base + "/definitions/pay-settle/revisions/1",
                    "token-orders-ops", null, null).statusCode()).isEqualTo(403);
            assertThat(send(http, "POST", base + "/definitions/pay-settle/revisions/1/rollback",
                    "token-orders-ops", null, "{}").statusCode()).isEqualTo(403);

            // 7b. 超管把 pay-settle 迁至 orders 组（rev 2）；orders-ops 虽能查看历史，但试图回滚回 payments 组的 rev 1 必须 403 拦截！
            HttpResponse<String> migrated = send(http, "PUT", base + "/definitions/pay-settle",
                    "token-super", null, MAPPER.writeValueAsString(Map.of(
                            "workerGroup", "orders",
                            "version", payV0,
                            "reason", "迁移至订单组"
                    )));
            assertThat(migrated.statusCode()).isEqualTo(200);
            assertThat(send(http, "GET", base + "/definitions/pay-settle/revisions",
                    "token-orders-ops", null, null).statusCode()).isEqualTo(200);
            assertThat(send(http, "POST", base + "/definitions/pay-settle/revisions/1/rollback",
                    "token-orders-ops", null, "{}").statusCode()).isEqualTo(403);
        }
    }

    private static HttpResponse<String> send(HttpClient http,
                                             String method,
                                             String url,
                                             String token,
                                             String tenantHeader,
                                             String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (tenantHeader != null) {
            builder.header("X-Tenant-Id", tenantHeader);
        }
        if (jsonBody != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
