package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.ExecutionTransport;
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
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 {@code BROADCAST} 控制面 REST API 与权限隔离集成测试：
 * <ul>
 *   <li>验证 {@code @AtengJob(executionMode = BROADCAST)} 自动建档与 {@code POST/PUT/GET /definitions} 持久化；</li>
 *   <li>验证 {@code GET /executions/{id}/children} 子执行明细与聚合进度统计；</li>
 *   <li>验证 {@code TenantScope} 跨租户 404 隐匿隔离与 {@code allowedWorkerGroups} 跨组 403 阻断；</li>
 *   <li>验证 {@code POST /executions/{id}/rerun} 父重扇出与单子离线 RFC 9457 {@code 409 TARGET_NODE_OFFLINE}。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobBroadcastAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class BroadcastWebApp {

        @Bean
        BroadcastHandlers broadcastHandlers() {
            return new BroadcastHandlers();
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
                            "super-1", "平台超管", JobPermission.all(), Set.of()));
                    case "token-billing-only" -> Optional.of(new JobPrincipal(
                            "billing-ops", "账单运维",
                            Set.of(JobPermission.READ, JobPermission.EXECUTION_TRIGGER),
                            Set.of("billing")));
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

    static class BroadcastHandlers {
        @AtengJob(
                name = "annotated-cache-evict",
                tenantId = "tenant-a",
                workerGroup = "orders",
                executionMode = ExecutionMode.BROADCAST,
                description = "注解声明的本地缓存广播清理"
        )
        public JobResult evictCache(JobContext ctx) {
            return JobResult.ok("evicted");
        }
    }

    @Test
    void verifiesBroadcastDefinitionCrudChildrenEndpointPermissionsAndOfflineChildRerun409() throws Exception {
        String dbUrl = "jdbc:h2:mem:broadcast_admin_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newHttpClient();

        try (ConfigurableApplicationContext ctx = new SpringApplication(BroadcastWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";
            ExecutionTransport transport = ctx.getBean(ExecutionTransport.class);
            Map<String, String> superAuth = Map.of("Authorization", "Bearer token-super");

            // 1. 验证 @AtengJob(executionMode = BROADCAST) 自动建档正确落库
            HttpResponse<String> annotatedDefResp = send(http, "GET", base + "/definitions/annotated-cache-evict", null, superAuth);
            assertThat(annotatedDefResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(annotatedDefResp.body()).path("executionMode").asText()).isEqualTo("BROADCAST");

            // 2. 通过控制面 POST /definitions 创建 CLUSTER 定义再 PUT 乐观锁切换为 BROADCAST
            String createBody = """
                    {
                      "definitionKey": "api-broadcast-job",
                      "workerGroup": "orders",
                      "handlerName": "annotated-cache-evict",
                      "displayName": "API 广播任务",
                      "triggerType": "MANUAL",
                      "executionMode": "CLUSTER"
                    }
                    """;
            HttpResponse<String> createResp = send(http, "POST", base + "/definitions", createBody, superAuth);
            assertThat(createResp.statusCode()).isEqualTo(201);
            JsonNode createdDef = MAPPER.readTree(createResp.body());
            assertThat(createdDef.path("executionMode").asText()).isEqualTo("CLUSTER");
            long version = createdDef.path("version").asLong();

            String updateBody = """
                    {
                      "executionMode": "BROADCAST",
                      "version": %d
                    }
                    """.formatted(version);
            HttpResponse<String> updateResp = send(http, "PUT", base + "/definitions/api-broadcast-job", updateBody, superAuth);
            assertThat(updateResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(updateResp.body()).path("executionMode").asText()).isEqualTo("BROADCAST");

            // 3. 登记 3 个在线 WorkerNode 后手动触发广播定义
            long now = System.currentTimeMillis();
            for (String nodeId : List.of("orders-node-1", "orders-node-2", "orders-node-3")) {
                transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                        nodeId, "orders", "host-" + nodeId, "10.0.0.1",
                        NodeRole.toMask(EnumSet.of(NodeRole.WORKER)),
                        List.of("annotated-cache-evict"), 4, 0, now, now
                ));
            }

            HttpResponse<String> triggerResp = send(http, "POST", base + "/definitions/api-broadcast-job/trigger", "{}", superAuth);
            assertThat(triggerResp.statusCode()).isEqualTo(201);
            JsonNode parentNode = MAPPER.readTree(triggerResp.body());
            String parentId = parentNode.path("id").asText();
            assertThat(parentNode.path("executionKind").asText()).isEqualTo("BROADCAST_PARENT");
            assertThat(parentNode.path("status").asText()).isEqualTo("RUNNING");
            assertThat(parentNode.path("active").asBoolean()).isTrue();

            // 4. GET /executions/{id}/children：验证子执行明细、聚合统计与租户/工作组权限隔离
            HttpResponse<String> childrenResp = send(http, "GET", base + "/executions/" + parentId + "/children", null, superAuth);
            assertThat(childrenResp.statusCode()).isEqualTo(200);
            JsonNode childrenJson = MAPPER.readTree(childrenResp.body());
            assertThat(childrenJson.path("parentExecutionId").asText()).isEqualTo(parentId);
            assertThat(childrenJson.path("parentStatus").asText()).isEqualTo("RUNNING");
            assertThat(childrenJson.path("parentExecutionKind").asText()).isEqualTo("BROADCAST_PARENT");
            assertThat(childrenJson.path("total").asInt()).isEqualTo(3);
            assertThat(childrenJson.path("pending").asInt()).isEqualTo(3);
            assertThat(childrenJson.path("items")).hasSize(3);

            // 4a. 无读权限返 403
            HttpResponse<String> noPermResp = send(http, "GET", base + "/executions/" + parentId + "/children", null,
                    Map.of("Authorization", "Bearer token-no-perm"));
            assertThat(noPermResp.statusCode()).isEqualTo(403);

            // 4b. 工作组越权（billing 运维访问 orders 组广播父）返 403 WORKER_GROUP_FORBIDDEN
            HttpResponse<String> wrongGroupResp = send(http, "GET", base + "/executions/" + parentId + "/children", null,
                    Map.of("Authorization", "Bearer token-billing-only"));
            assertThat(wrongGroupResp.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(wrongGroupResp.body()).path("code").asText()).isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 4c. 跨租户（tenant-b 访问 tenant-a 广播父）返 404 NOT_FOUND
            HttpResponse<String> wrongTenantResp = send(http, "GET", base + "/executions/" + parentId + "/children", null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "tenant-b"));
            assertThat(wrongTenantResp.statusCode()).isEqualTo(404);

            // 5. 模拟 3 节点各自认领并完成（node-1/node-2 成功，node-3 失败）→ 父汇总收口 FAILED
            long claimNow = System.currentTimeMillis() + 5_000L;
            String failedChild3Id = null;
            for (String nodeId : List.of("orders-node-1", "orders-node-2", "orders-node-3")) {
                var claimed = transport.claimBatch(nodeId, "orders", List.of("annotated-cache-evict"), claimNow, claimNow + 60_000L, 4);
                assertThat(claimed).hasSize(1);
                boolean fail = "orders-node-3".equals(nodeId);
                if (fail) {
                    failedChild3Id = claimed.get(0).id();
                }
                transport.completeWithEvents(new ExecutionCompletion(
                        claimed.get(0).id(),
                        nodeId,
                        1,
                        fail ? JobExecutionStatus.FAILED : JobExecutionStatus.SUCCEEDED,
                        claimNow + 200,
                        fail ? null : "done",
                        fail ? "EVICT_ERR" : null,
                        fail ? "local cache locked" : null,
                        null
                ));
            }
            assertThat(failedChild3Id).isNotNull();

            HttpResponse<String> settledChildrenResp = send(http, "GET", base + "/executions/" + parentId + "/children", null, superAuth);
            assertThat(settledChildrenResp.statusCode()).isEqualTo(200);
            JsonNode settledChildren = MAPPER.readTree(settledChildrenResp.body());
            assertThat(settledChildren.path("parentStatus").asText()).isEqualTo("FAILED");
            assertThat(settledChildren.path("succeeded").asInt()).isEqualTo(2);
            assertThat(settledChildren.path("failed").asInt()).isEqualTo(1);
            assertThat(settledChildren.path("pending").asInt()).isZero();
            assertThat(settledChildren.path("running").asInt()).isZero();

            // 6. 注销 orders-node-3 离线后：
            // 6a. 重跑父实例 → 按最新 2 个在线节点重新扇出 2 条子执行
            transport.deregisterNode("orders-node-3", claimNow + 500);
            HttpResponse<String> rerunParentResp = send(http, "POST", base + "/executions/" + parentId + "/rerun", "{}", superAuth);
            assertThat(rerunParentResp.statusCode()).isEqualTo(201);
            String newParentId = MAPPER.readTree(rerunParentResp.body()).path("execution").path("id").asText();
            HttpResponse<String> newChildrenResp = send(http, "GET", base + "/executions/" + newParentId + "/children", null, superAuth);
            assertThat(newChildrenResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(newChildrenResp.body()).path("total").asInt()).isEqualTo(2);

            // 6b. 对已离线节点 orders-node-3 的失败子实例单独重跑 → RFC 9457 409 TARGET_NODE_OFFLINE
            HttpResponse<String> rerunOfflineChildResp = send(
                    http, "POST", base + "/executions/" + failedChild3Id + "/rerun", "{}", superAuth);
            assertThat(rerunOfflineChildResp.statusCode()).isEqualTo(409);
            assertThat(rerunOfflineChildResp.headers().firstValue("Content-Type").orElse(""))
                    .contains("application/problem+json");
            JsonNode problem = MAPPER.readTree(rerunOfflineChildResp.body());
            assertThat(problem.path("status").asInt()).isEqualTo(409);
            assertThat(problem.path("code").asText()).isEqualTo("TARGET_NODE_OFFLINE");
        }
    }

    private static HttpResponse<String> send(HttpClient http,
                                             String method,
                                             String url,
                                             String body,
                                             Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url));
        headers.forEach(builder::header);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
