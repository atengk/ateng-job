package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 真实 Spring Boot 3.5 WebMVC 控制面跨执行全局日志检索与 {@code /bootstrap} 能力发现集成测试。
 *
 * <p>覆盖：</p>
 * <ol>
 *   <li>默认 JDBC 模式：{@code /bootstrap} 下发 {@code capabilities.logSearch=false}，
 *       有 {@code ateng-job:log:read} 权限调用 {@code GET /api/v1/logs/search} 返回 HTTP 501 ({@code LOG_SEARCH_UNAVAILABLE})，
 *       无权限主体优先被 HTTP 403 拦截防探测；</li>
 *   <li>装配 {@link SearchableJobLogStore} 模式：{@code /bootstrap} 下发 {@code capabilities.logSearch=true}，
 *       验证完整多条件分页检索（含 ISO-8601 与毫秒时间窗）、{@code ateng-job:log:read} 403 拦截、
 *       多租户强隔离、{@code allowedWorkerGroups} 自动收口与显式越权 {@code workerGroup} 返 403、
 *       无工作组限制主体跨全部工作组检索以及后端异常映射 HTTP 503 ({@code LOG_SEARCH_BACKEND_ERROR})。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
class AtengJobLogSearchAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private static final String TOKEN_FULL_ADMIN = "full-admin-token";
    private static final String TOKEN_NO_LOG_READ = "no-log-read-token";
    private static final String TOKEN_ORDERS_ONLY = "orders-only-token";
    private static final String TOKEN_TENANT_B = "tenant-b-token";

    @SpringBootApplication
    static class DefaultJdbcAdminApp {

        @Bean
        AtengJobAuthProvider testAuthProvider() {
            return buildAuthProvider();
        }

        @Bean
        TenantScopeResolver testTenantResolver() {
            return buildTenantResolver();
        }
    }

    @SpringBootApplication
    static class SearchableAdminApp {

        @Bean
        AtengJobAuthProvider testAuthProvider() {
            return buildAuthProvider();
        }

        @Bean
        TenantScopeResolver testTenantResolver() {
            return buildTenantResolver();
        }

        @Configuration(proxyBeanMethods = false)
        static class SearchableStoreConfig {
            @Bean
            InMemorySearchableJobLogStore inMemorySearchableJobLogStore() {
                return new InMemorySearchableJobLogStore();
            }
        }
    }

    static final class InMemorySearchableJobLogStore implements SearchableJobLogStore {

        private final List<LogSearchHit> hits = new CopyOnWriteArrayList<>();
        private final List<LogSearchQuery> capturedQueries = new CopyOnWriteArrayList<>();
        private final AtomicBoolean failNextSearch = new AtomicBoolean(false);

        void seed(LogSearchHit hit) {
            hits.add(hit);
        }

        void failNextSearch() {
            failNextSearch.set(true);
        }

        List<LogSearchQuery> capturedQueries() {
            return capturedQueries;
        }

        @Override
        public void appendBatch(List<ExecutionLogEntry> entries) {
        }

        @Override
        public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
            return List.of();
        }

        @Override
        public PageResult<LogSearchHit> search(LogSearchQuery query) {
            capturedQueries.add(query);
            if (failNextSearch.compareAndSet(true, false)) {
                throw new AtengJobException("模拟检索后端 503 故障 [endpoint=http://10.0.0.88:9200]");
            }
            if (query.allowedWorkerGroups() != null && query.allowedWorkerGroups().isEmpty()) {
                return new PageResult<>(query.page(), query.size(), 0L, List.of());
            }
            List<LogSearchHit> matched = new ArrayList<>();
            for (LogSearchHit hit : hits) {
                if (!query.tenantId().equals(hit.tenantId())) {
                    continue;
                }
                if (query.allowedWorkerGroups() != null
                        && (hit.workerGroup() == null || !query.allowedWorkerGroups().contains(hit.workerGroup()))) {
                    continue;
                }
                if (query.workerGroup() != null && !query.workerGroup().equals(hit.workerGroup())) {
                    continue;
                }
                if (query.definitionKey() != null && !query.definitionKey().equals(hit.definitionKey())) {
                    continue;
                }
                if (query.level() != null && query.level() != hit.level()) {
                    continue;
                }
                if (query.fromMs() != null && hit.loggedAt() < query.fromMs()) {
                    continue;
                }
                if (query.toMs() != null && hit.loggedAt() > query.toMs()) {
                    continue;
                }
                if (query.keyword() != null
                        && !hit.message().toLowerCase().contains(query.keyword().toLowerCase())) {
                    continue;
                }
                matched.add(hit);
            }
            matched.sort(Comparator.comparingLong(LogSearchHit::loggedAt).reversed()
                    .thenComparingInt(LogSearchHit::attempt).reversed()
                    .thenComparingLong(LogSearchHit::seq).reversed());
            int from = (query.page() - 1) * query.size();
            int start = Math.min(from, matched.size());
            int end = Math.min(start + query.size(), matched.size());
            return new PageResult<>(query.page(), query.size(), matched.size(), matched.subList(start, end));
        }
    }

    @Test
    void defaultJdbcModeExposesLogSearchFalseAndReturns501LogSearchUnavailable() throws Exception {
        String dbUrl = "jdbc:h2:mem:log_search_jdbc_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try (ConfigurableApplicationContext ctx = new SpringApplication(DefaultJdbcAdminApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false"
        )) {
            String baseUrl = resolveBaseUrl(ctx);

            // 1. /bootstrap 下发 capabilities.logSearch = false
            HttpResponse<String> bootResp = get(client, baseUrl + "/bootstrap", TOKEN_FULL_ADMIN, null);
            assertThat(bootResp.statusCode()).isEqualTo(200);
            JsonNode bootJson = MAPPER.readTree(bootResp.body());
            assertThat(bootJson.path("capabilities").path("logSearch").asBoolean()).isFalse();

            // 2. 合法权限调用全局日志检索返回 501 + LOG_SEARCH_UNAVAILABLE
            HttpResponse<String> unavailResp = get(client, baseUrl + "/logs/search?keyword=timeout",
                    TOKEN_FULL_ADMIN, null);
            assertThat(unavailResp.statusCode()).isEqualTo(501);
            JsonNode problem = MAPPER.readTree(unavailResp.body());
            assertThat(problem.path("code").asText()).isEqualTo("LOG_SEARCH_UNAVAILABLE");

            // 3. 无 ateng-job:log:read 权限调用优先返 403，不泄漏底层后端状态
            HttpResponse<String> noPermResp = get(client, baseUrl + "/logs/search?keyword=timeout",
                    TOKEN_NO_LOG_READ, null);
            assertThat(noPermResp.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(noPermResp.body()).path("code").asText()).isEqualTo("PERMISSION_DENIED");

            // 4. 受限工作组传入越权 workerGroup 优先返 403 WORKER_GROUP_FORBIDDEN
            HttpResponse<String> badGroupResp = get(client, baseUrl + "/logs/search?workerGroup=billing",
                    TOKEN_ORDERS_ONLY, null);
            assertThat(badGroupResp.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(badGroupResp.body()).path("code").asText()).isEqualTo("WORKER_GROUP_FORBIDDEN");
        }
    }

    @Test
    void searchableLogStoreExposesCapabilityAndEnforcesAuthTenantWorkerGroupAndValidationBoundaries() throws Exception {
        String dbUrl = "jdbc:h2:mem:log_search_enabled_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try (ConfigurableApplicationContext ctx = new SpringApplication(SearchableAdminApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false"
        )) {
            InMemorySearchableJobLogStore store = ctx.getBean(InMemorySearchableJobLogStore.class);
            long t0 = Instant.parse("2026-12-30T10:00:00Z").toEpochMilli();
            store.seed(new LogSearchHit("exec-1", "tenant-a", "order-sync", "orders",
                    1, 10L, LogLevel.ERROR, t0 + 1_000L, "gateway payment timeout order=1"));
            store.seed(new LogSearchHit("exec-2", "tenant-a", "billing-job", "billing",
                    2, 5L, LogLevel.ERROR, t0 + 2_000L, "billing payment timeout invoice=2"));
            store.seed(new LogSearchHit("exec-3", "tenant-a", "order-sync", "orders",
                    1, 11L, LogLevel.INFO, t0 + 3_000L, "order completed ok"));
            store.seed(new LogSearchHit("exec-4", "tenant-b", "order-sync", "orders",
                    1, 1L, LogLevel.ERROR, t0 + 4_000L, "tenant-b payment timeout secret"));

            String baseUrl = resolveBaseUrl(ctx);

            // 1. /bootstrap 下发 capabilities.logSearch = true
            HttpResponse<String> bootResp = get(client, baseUrl + "/bootstrap", TOKEN_FULL_ADMIN, null);
            assertThat(bootResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(bootResp.body()).path("capabilities").path("logSearch").asBoolean()).isTrue();

            // 2. 全组管理员（allowedWorkerGroups 为空）应跨 orders + billing 命中 2 条（绝不因空 Set 误短路）且不泄漏 tenant-b
            String queryAll = "/logs/search?keyword=" + url("payment timeout")
                    + "&level=ERROR&from=" + url("2026-12-30T10:00:00Z")
                    + "&to=" + (t0 + 10_000L) + "&page=1&size=10";
            HttpResponse<String> allResp = get(client, baseUrl + queryAll, TOKEN_FULL_ADMIN, null);
            assertThat(allResp.statusCode()).isEqualTo(200);
            JsonNode allJson = MAPPER.readTree(allResp.body());
            assertThat(allJson.path("total").asLong()).isEqualTo(2L);
            assertThat(allJson.path("items")).hasSize(2);
            assertThat(allJson.path("items").get(0).path("executionId").asText()).isEqualTo("exec-2");
            assertThat(allJson.path("items").get(0).path("attempt").asInt()).isEqualTo(2);
            assertThat(allJson.path("items").get(0).path("seq").asLong()).isEqualTo(5L);
            assertThat(allJson.path("items").get(1).path("executionId").asText()).isEqualTo("exec-1");
            assertThat(store.capturedQueries().get(store.capturedQueries().size() - 1).allowedWorkerGroups()).isNull();

            // 3. 受 allowedWorkerGroups=[orders] 限制主体：不传 workerGroup 也自动收口仅返回 orders 组
            HttpResponse<String> scopedResp = get(client,
                    baseUrl + "/logs/search?keyword=" + url("payment timeout"), TOKEN_ORDERS_ONLY, null);
            assertThat(scopedResp.statusCode()).isEqualTo(200);
            JsonNode scopedJson = MAPPER.readTree(scopedResp.body());
            assertThat(scopedJson.path("total").asLong()).isEqualTo(1L);
            assertThat(scopedJson.path("items").get(0).path("executionId").asText()).isEqualTo("exec-1");
            assertThat(scopedJson.path("items").get(0).path("workerGroup").asText()).isEqualTo("orders");
            assertThat(store.capturedQueries().get(store.capturedQueries().size() - 1).allowedWorkerGroups())
                    .containsExactly("orders");

            // 4. 受限主体显式传入未授权 workerGroup=billing → 403 WORKER_GROUP_FORBIDDEN
            HttpResponse<String> forbiddenGroup = get(client,
                    baseUrl + "/logs/search?workerGroup=billing", TOKEN_ORDERS_ONLY, null);
            assertThat(forbiddenGroup.statusCode()).isEqualTo(403);
            assertThat(MAPPER.readTree(forbiddenGroup.body()).path("code").asText())
                    .isEqualTo("WORKER_GROUP_FORBIDDEN");

            // 5. 无 ateng-job:log:read 权限 → 403 PERMISSION_DENIED；未认证 → 401
            assertThat(get(client, baseUrl + "/logs/search", TOKEN_NO_LOG_READ, null).statusCode()).isEqualTo(403);
            assertThat(get(client, baseUrl + "/logs/search", null, null).statusCode()).isEqualTo(401);

            // 6. 多租户隔离：普通主体带 X-Tenant-Id 跨租户返 403；TENANT_ADMIN 切换 tenant-b 仅看到 tenant-b
            assertThat(get(client, baseUrl + "/logs/search", TOKEN_ORDERS_ONLY, "tenant-b").statusCode()).isEqualTo(403);
            HttpResponse<String> tenantBResp = get(client,
                    baseUrl + "/logs/search?keyword=" + url("payment timeout"), TOKEN_FULL_ADMIN, "tenant-b");
            assertThat(tenantBResp.statusCode()).isEqualTo(200);
            JsonNode tenantBJson = MAPPER.readTree(tenantBResp.body());
            assertThat(tenantBJson.path("total").asLong()).isEqualTo(1L);
            assertThat(tenantBJson.path("items").get(0).path("executionId").asText()).isEqualTo("exec-4");
            assertThat(tenantBJson.path("items").get(0).path("tenantId").asText()).isEqualTo("tenant-b");

            // 7. 参数校验：非法时间窗与超限分页返 400
            HttpResponse<String> badTime = get(client,
                    baseUrl + "/logs/search?from=" + (t0 + 5000) + "&to=" + t0, TOKEN_FULL_ADMIN, null);
            assertThat(badTime.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(badTime.body()).path("code").asText()).isEqualTo("INVALID_TIME_RANGE");

            HttpResponse<String> badSize = get(client,
                    baseUrl + "/logs/search?size=201", TOKEN_FULL_ADMIN, null);
            assertThat(badSize.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(badSize.body()).path("code").asText()).isEqualTo("INVALID_ARGUMENT");

            // 8. 底层检索后端故障映射为 503 LOG_SEARCH_BACKEND_ERROR（且脱敏不泄漏内网 endpoint 原文）
            store.failNextSearch();
            HttpResponse<String> backendErr = get(client, baseUrl + "/logs/search", TOKEN_FULL_ADMIN, null);
            assertThat(backendErr.statusCode()).isEqualTo(503);
            JsonNode errJson = MAPPER.readTree(backendErr.body());
            assertThat(errJson.path("code").asText()).isEqualTo("LOG_SEARCH_BACKEND_ERROR");
            assertThat(errJson.path("detail").asText()).doesNotContain("10.0.0.88");
        }
    }

    private static AtengJobAuthProvider buildAuthProvider() {
        return new AtengJobAuthProvider() {
            @Override
            public Optional<JobPrincipal> resolve(HttpServletRequest request) {
                String auth = request.getHeader("Authorization");
                if (auth == null || !auth.startsWith("Bearer ")) {
                    return Optional.empty();
                }
                String token = auth.substring("Bearer ".length()).trim();
                return switch (token) {
                    case TOKEN_FULL_ADMIN -> Optional.of(new JobPrincipal(
                            "admin", "Platform Admin", Set.of(JobPermission.values()), Set.of()));
                    case TOKEN_NO_LOG_READ -> Optional.of(new JobPrincipal(
                            "reader-only", "Read Only", Set.of(JobPermission.READ), Set.of()));
                    case TOKEN_ORDERS_ONLY -> Optional.of(new JobPrincipal(
                            "orders-op", "Orders Operator",
                            Set.of(JobPermission.READ, JobPermission.LOG_READ),
                            Set.of("orders")));
                    case TOKEN_TENANT_B -> Optional.of(new JobPrincipal(
                            "tenant-b-op", "Tenant B Op",
                            Set.of(JobPermission.READ, JobPermission.LOG_READ),
                            Set.of()));
                    default -> Optional.empty();
                };
            }

            @Override
            public String mode() {
                return "custom-spi";
            }
        };
    }

    private static TenantScopeResolver buildTenantResolver() {
        return new TenantScopeResolver() {
            @Override
            public TenantScope resolve(HttpServletRequest request, JobPrincipal principal) {
                if ("tenant-b-op".equals(principal.userId())) {
                    return TenantScope.of("tenant-b");
                }
                return TenantScope.of("tenant-a");
            }

            @Override
            public Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
                return Set.of("tenant-a", "tenant-b");
            }
        };
    }

    private static String resolveBaseUrl(ConfigurableApplicationContext ctx) {
        Environment env = ctx.getEnvironment();
        String port = env.getProperty("local.server.port");
        return "http://127.0.0.1:" + port + "/ateng-job/api/v1";
    }

    private static HttpResponse<String> get(HttpClient client, String url, String bearerToken, String tenantHeader)
            throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        if (tenantHeader != null) {
            req.header("X-Tenant-Id", tenantHeader);
        }
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String url(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
