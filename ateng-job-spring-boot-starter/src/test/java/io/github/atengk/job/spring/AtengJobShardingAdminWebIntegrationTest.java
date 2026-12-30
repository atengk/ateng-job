package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ShardResultItem;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 {@code DynamicSharding} 控制面 REST API、权限隔离与不可变「续跑失败分片」集成测试。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>{@code POST/PUT/GET /definitions} 完整读写 {@code executionMode=SHARDING}、{@code shardMaxConcurrency}、
 *       {@code shardFailFast} 与 {@code shardReduceOnPartialFailure}；</li>
 *   <li>{@code GET /executions/{id}/shards} 校验全量进度百分比、状态分布统计、状态筛选分页与
 *       {@code ateng-job:read} / {@code allowedWorkerGroups} 403 / 跨租户 404 隔离；</li>
 *   <li>{@code POST /executions/{id}/resume-failed-shards} 校验 {@code ateng-job:execution:trigger}、
 *       {@code allowedWorkerGroups} 403、不可变派生新父实例、已成功分片零重算、自动 Reduce 收口与
 *       已成功父实例 409 {@code SHARDING_NOT_RESUMABLE} 拒绝。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class AtengJobShardingAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class ShardingAdminWebApp {

        static final AtomicBoolean FAIL_SHARD_2 = new AtomicBoolean(true);
        static final AtomicInteger MAP_CALLS = new AtomicInteger(0);
        static final ConcurrentHashMap<Integer, AtomicInteger> SHARD_RUNS = new ConcurrentHashMap<>();

        @Bean
        SimpleShardingJobHandler<Integer> ordersShardingHandler() {
            return new SimpleShardingJobHandler<>() {
                @Override
                public String name() {
                    return "orders-sharding-reconcile";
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
                public Class<Integer> shardType() {
                    return Integer.class;
                }

                @Override
                public boolean reduceEnabled() {
                    return true;
                }

                @Override
                public List<Integer> map(JobContext context) {
                    MAP_CALLS.incrementAndGet();
                    return List.of(100, 200, 300, 400);
                }

                @Override
                public JobResult process(ShardTaskContext<Integer> context) {
                    SHARD_RUNS.computeIfAbsent(context.shardIndex(), ignored -> new AtomicInteger()).incrementAndGet();
                    if (FAIL_SHARD_2.get() && context.shardIndex() == 2) {
                        return JobResult.failed("RECONCILE_ERR", "shard-2 模拟对账超时");
                    }
                    return JobResult.ok("amt=" + context.shard(), "{\"amount\":" + context.shard() + "}");
                }

                @Override
                public JobResult reduce(ShardReduceContext context) {
                    int total = 0;
                    for (ShardResultItem item : context.collectAll()) {
                        total += ((Number) context.parseOutput(item, Map.class).get("amount")).intValue();
                    }
                    return JobResult.ok("total=" + total, "{\"totalAmount\":" + total + "}");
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
                            "super-1", "平台超管", JobPermission.all(), Set.of()));
                    case "token-read-only" -> Optional.of(new JobPrincipal(
                            "reader-1", "只读观测员", Set.of(JobPermission.READ), Set.of("orders")));
                    case "token-billing-only" -> Optional.of(new JobPrincipal(
                            "billing-ops", "账单运维",
                            Set.of(JobPermission.READ, JobPermission.EXECUTION_TRIGGER, JobPermission.DEFINITION_WRITE),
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

    @Test
    void verifiesShardingDefinitionConfigShardsProgressPaginationResumeAndPermissionGuards() throws Exception {
        ShardingAdminWebApp.FAIL_SHARD_2.set(true);
        ShardingAdminWebApp.MAP_CALLS.set(0);
        ShardingAdminWebApp.SHARD_RUNS.clear();

        String dbUrl = "jdbc:h2:mem:sharding_admin_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient http = HttpClient.newHttpClient();

        try (ConfigurableApplicationContext ctx = new SpringApplication(ShardingAdminWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker-group=orders",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=80ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";
            Map<String, String> superAuth = Map.of("Authorization", "Bearer token-super");
            Map<String, String> readOnlyAuth = Map.of("Authorization", "Bearer token-read-only");
            Map<String, String> billingAuth = Map.of("Authorization", "Bearer token-billing-only");
            Map<String, String> noPermAuth = Map.of("Authorization", "Bearer token-no-perm");

            // 1. POST/PUT/GET /definitions：读写动态切片策略配置
            String createBody = """
                    {
                      "definitionKey": "api-orders-sharding",
                      "workerGroup": "orders",
                      "handlerName": "orders-sharding-reconcile",
                      "displayName": "API 动态切片对账",
                      "triggerType": "MANUAL",
                      "executionMode": "SHARDING",
                      "shardMaxConcurrency": 2,
                      "shardFailFast": false,
                      "shardReduceOnPartialFailure": false
                    }
                    """;
            HttpResponse<String> createResp = send(http, "POST", base + "/definitions", createBody, superAuth);
            assertThat(createResp.statusCode()).isEqualTo(201);
            JsonNode created = MAPPER.readTree(createResp.body());
            assertThat(created.path("executionMode").asText()).isEqualTo("SHARDING");
            assertThat(created.path("shardMaxConcurrency").asInt()).isEqualTo(2);
            assertThat(created.path("shardFailFast").asBoolean()).isFalse();
            assertThat(created.path("shardReduceOnPartialFailure").asBoolean()).isFalse();

            String updateBody = """
                    {
                      "shardMaxConcurrency": 3,
                      "shardFailFast": false,
                      "shardReduceOnPartialFailure": false,
                      "version": %d,
                      "reason": "调整切片并发配额"
                    }
                    """.formatted(created.path("version").asLong());
            HttpResponse<String> updateResp = send(http, "PUT", base + "/definitions/api-orders-sharding", updateBody, superAuth);
            assertThat(updateResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(updateResp.body()).path("shardMaxConcurrency").asInt()).isEqualTo(3);

            // 2. 手动触发并等待首次运行收口为 FAILED（shard 2 失败）
            HttpResponse<String> triggerResp = send(
                    http, "POST", base + "/definitions/api-orders-sharding/trigger", "{}", superAuth);
            assertThat(triggerResp.statusCode()).isEqualTo(201);
            String parentId = MAPPER.readTree(triggerResp.body()).path("id").asText();

            awaitEventually(() -> {
                try {
                    HttpResponse<String> r = send(http, "GET", base + "/executions/" + parentId, null, superAuth);
                    JsonNode j = MAPPER.readTree(r.body());
                    return !j.path("active").asBoolean() && "FAILED".equals(j.path("status").asText());
                } catch (Exception ex) {
                    return false;
                }
            }, 8_000L);

            // 3. GET /executions/{id}/shards：全量统计、百分比、分页与状态筛选
            HttpResponse<String> shardsAllResp = send(
                    http, "GET", base + "/executions/" + parentId + "/shards?page=1&size=2", null, readOnlyAuth);
            assertThat(shardsAllResp.statusCode()).isEqualTo(200);
            JsonNode shardsAll = MAPPER.readTree(shardsAllResp.body());
            assertThat(shardsAll.path("parentExecutionId").asText()).isEqualTo(parentId);
            assertThat(shardsAll.path("parentStatus").asText()).isEqualTo("FAILED");
            assertThat(shardsAll.path("parentExecutionKind").asText()).isEqualTo("SHARD_PARENT");
            assertThat(shardsAll.path("totalShards").asInt()).isEqualTo(4);
            assertThat(shardsAll.path("succeeded").asInt()).isEqualTo(3);
            assertThat(shardsAll.path("failed").asInt()).isEqualTo(1);
            assertThat(shardsAll.path("completed").asInt()).isEqualTo(4);
            assertThat(shardsAll.path("progressPercent").asDouble()).isEqualTo(100.0);
            assertThat(shardsAll.path("total").asLong()).isEqualTo(4L);
            assertThat(shardsAll.path("items")).hasSize(2);
            assertThat(shardsAll.path("items").get(0).path("shardIndex").asInt()).isEqualTo(0);
            assertThat(shardsAll.path("items").get(1).path("shardIndex").asInt()).isEqualTo(1);

            HttpResponse<String> failedShardsResp = send(
                    http, "GET", base + "/executions/" + parentId + "/shards?status=FAILED&page=1&size=10", null, readOnlyAuth);
            assertThat(failedShardsResp.statusCode()).isEqualTo(200);
            JsonNode failedShards = MAPPER.readTree(failedShardsResp.body());
            assertThat(failedShards.path("totalShards").asInt()).isEqualTo(4);
            assertThat(failedShards.path("total").asLong()).isEqualTo(1L);
            assertThat(failedShards.path("items")).hasSize(1);
            assertThat(failedShards.path("items").get(0).path("shardIndex").asInt()).isEqualTo(2);

            // 4. 权限与数据域拦截矩阵：
            // 4a. GET /shards 缺少 ateng-job:read -> 403；跨组 billing -> 403 WORKER_GROUP_FORBIDDEN；跨租户 -> 404
            assertThat(send(http, "GET", base + "/executions/" + parentId + "/shards", null, noPermAuth).statusCode())
                    .isEqualTo(403);
            HttpResponse<String> shardsWrongGroup = send(
                    http, "GET", base + "/executions/" + parentId + "/shards", null, billingAuth);
            assertThat(shardsWrongGroup.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(shardsWrongGroup.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");
            assertThat(send(http, "GET", base + "/executions/" + parentId + "/shards", null,
                    Map.of("Authorization", "Bearer token-super", "X-Tenant-Id", "tenant-b")).statusCode())
                    .isEqualTo(404);

            // 4b. POST /resume-failed-shards 仅持 READ 无 EXECUTION_TRIGGER -> 403；跨组 billing -> 403 WORKER_GROUP_FORBIDDEN
            HttpResponse<String> resumeNoTrigger = send(
                    http, "POST", base + "/executions/" + parentId + "/resume-failed-shards", "{}", readOnlyAuth);
            assertThat(resumeNoTrigger.statusCode()).isEqualTo(403);
            HttpResponse<String> resumeWrongGroup = send(
                    http, "POST", base + "/executions/" + parentId + "/resume-failed-shards", "{}", billingAuth);
            assertThat(resumeWrongGroup.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(resumeWrongGroup.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 5. 修复 shard-2 后调用 POST /executions/{id}/resume-failed-shards 派生新父实例并全量收口 SUCCEEDED
            ShardingAdminWebApp.FAIL_SHARD_2.set(false);
            HttpResponse<String> resumeResp = send(
                    http, "POST", base + "/executions/" + parentId + "/resume-failed-shards", "{}", superAuth);
            assertThat(resumeResp.statusCode()).isEqualTo(201);
            JsonNode resumeJson = MAPPER.readTree(resumeResp.body());
            assertThat(resumeJson.path("sourceExecutionId").asText()).isEqualTo(parentId);
            String resumedParentId = resumeJson.path("execution").path("id").asText();
            assertThat(resumedParentId).isNotEqualTo(parentId);
            assertThat(resumeJson.path("execution").path("resumedFromExecutionId").asText()).isEqualTo(parentId);

            awaitEventually(() -> {
                try {
                    HttpResponse<String> r = send(http, "GET", base + "/executions/" + resumedParentId, null, superAuth);
                    JsonNode j = MAPPER.readTree(r.body());
                    return !j.path("active").asBoolean() && "SUCCEEDED".equals(j.path("status").asText());
                } catch (Exception ex) {
                    return false;
                }
            }, 8_000L);

            HttpResponse<String> resumedDetail = send(http, "GET", base + "/executions/" + resumedParentId, null, superAuth);
            JsonNode resumedNode = MAPPER.readTree(resumedDetail.body());
            assertThat(resumedNode.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(resumedNode.path("outputJson").asText()).isEqualTo("{\"totalAmount\":1000}");
            assertThat(resumedNode.path("resumedFromExecutionId").asText()).isEqualTo(parentId);
            assertThat(ShardingAdminWebApp.MAP_CALLS.get()).isEqualTo(1);
            assertThat(ShardingAdminWebApp.SHARD_RUNS.get(0).get()).isEqualTo(1);
            assertThat(ShardingAdminWebApp.SHARD_RUNS.get(1).get()).isEqualTo(1);
            assertThat(ShardingAdminWebApp.SHARD_RUNS.get(2).get()).isEqualTo(2);
            assertThat(ShardingAdminWebApp.SHARD_RUNS.get(3).get()).isEqualTo(1);

            // 6. 原父实例终态保持 FAILED 不可变；对已 SUCCEEDED 父实例续跑返 409 SHARDING_NOT_RESUMABLE
            JsonNode originalAfter = MAPPER.readTree(
                    send(http, "GET", base + "/executions/" + parentId, null, superAuth).body());
            assertThat(originalAfter.path("status").asText()).isEqualTo("FAILED");
            HttpResponse<String> resumeSucceededResp = send(
                    http, "POST", base + "/executions/" + resumedParentId + "/resume-failed-shards", "{}", superAuth);
            assertThat(resumeSucceededResp.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(resumeSucceededResp.body()).path("code").asText())
                    .isEqualTo("SHARDING_NOT_RESUMABLE");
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
