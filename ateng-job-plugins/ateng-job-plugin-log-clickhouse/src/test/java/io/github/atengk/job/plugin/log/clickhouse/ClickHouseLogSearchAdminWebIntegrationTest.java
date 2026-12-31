package io.github.atengk.job.plugin.log.clickhouse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.engine.JobEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 + 接缝 3 集成测试：真实装配 {@code ateng-job-plugin-log-clickhouse} 启动 Spring Boot WebMVC 控制面，
 * 验证 {@code /bootstrap} 下发 {@code capabilities.logSearch=true}、跨执行检索分页定位信息、
 * {@code param_*} 防 SQL 注入安全透传、{@code ateng-job:log:read} 鉴权、租户隔离及 {@code allowedWorkerGroups} 强收口。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class ClickHouseLogSearchAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    private HttpServer chStubServer;
    private String chEndpoint;
    private final List<Map<String, Object>> storedRows = new CopyOnWriteArrayList<>();
    private final List<String> capturedSqls = new CopyOnWriteArrayList<>();

    @SpringBootApplication
    static class ClickHouseAdminWebTestApp {

        @Bean
        AtengJobAuthProvider testAuthProvider() {
            return new AtengJobAuthProvider() {
                @Override
                public Optional<JobPrincipal> resolve(HttpServletRequest request) {
                    String auth = request.getHeader("Authorization");
                    if (auth == null || !auth.startsWith("Bearer ")) {
                        return Optional.empty();
                    }
                    String token = auth.substring("Bearer ".length()).trim();
                    return switch (token) {
                        case "admin" -> Optional.of(new JobPrincipal(
                                "admin", "Admin", Set.of(JobPermission.values()), Set.of()));
                        case "orders" -> Optional.of(new JobPrincipal(
                                "orders-op", "Orders Op",
                                Set.of(JobPermission.READ, JobPermission.LOG_READ),
                                Set.of("orders")));
                        case "no-log" -> Optional.of(new JobPrincipal(
                                "no-log", "No Log", Set.of(JobPermission.READ), Set.of()));
                        default -> Optional.empty();
                    };
                }

                @Override
                public String mode() {
                    return "custom-spi";
                }
            };
        }

        @Bean
        TenantScopeResolver testTenantResolver() {
            return (request, principal) -> TenantScope.of("tenant-a");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        storedRows.clear();
        capturedSqls.clear();
        chStubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chStubServer.setExecutor(Executors.newCachedThreadPool());
        chStubServer.createContext("/", this::handleClickHouseRequest);
        chStubServer.start();
        chEndpoint = "http://127.0.0.1:" + chStubServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (chStubServer != null) {
            chStubServer.stop(0);
        }
    }

    @Test
    void wiresClickHousePluginIntoControlPlaneBootstrapAndLogSearchApiWithSecurityIsolation() throws Exception {
        String dbUrl = "jdbc:h2:mem:ch_admin_web_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try (ConfigurableApplicationContext ctx = new SpringApplication(ClickHouseAdminWebTestApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.clickhouse.enabled=true",
                "--ateng.job.log.clickhouse.endpoint=" + chEndpoint,
                "--ateng.job.log.clickhouse.bulk-flush-interval=30ms"
        )) {
            JobEngine engine = ctx.getBean(JobEngine.class);
            assertThat(engine.supportsLogSearch()).isTrue();
            assertThat(engine.logStore()).isInstanceOf(ClickHouseJobLogStore.class);
            assertThat(ctx.getBean(SearchableJobLogStore.class)).isInstanceOf(ClickHouseJobLogStore.class);

            ClickHouseJobLogStore chStore = ctx.getBean(ClickHouseJobLogStore.class);
            long baseTs = 1_767_100_000_000L;
            seedRow("ch-exec-1", "tenant-a", "order-sync", "orders", 1, 9L, "ERROR",
                    baseTs + 100L, "ch payment '; DROP TABLE x; -- timeout");
            seedRow("ch-exec-2", "tenant-a", "billing-settle", "billing", 2, 4L, "ERROR",
                    baseTs + 200L, "ch payment timeout invoice=202");
            seedRow("ch-exec-3", "tenant-b", "order-sync", "orders", 1, 1L, "ERROR",
                    baseTs + 300L, "tenant-b payment timeout secret");
            chStore.appendBatch(List.of(new ExecutionLogEntry(
                    "ch-exec-live", 1, 1L, "tenant-a", LogLevel.INFO, baseTs + 400L, "live clickhouse line")));
            assertThat(chStore.flush(Duration.ofSeconds(5))).isTrue();

            String baseUrl = "http://127.0.0.1:" + ctx.getEnvironment().getProperty("local.server.port")
                    + "/ateng-job/api/v1";

            // 1. /bootstrap 返回 capabilities.logSearch = true
            HttpResponse<String> bootResp = get(client, baseUrl + "/bootstrap", "admin", null);
            assertThat(bootResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(bootResp.body()).path("capabilities").path("logSearch").asBoolean()).isTrue();

            // 2. 全组管理员跨执行检索返回定位完整的分页命中，并验证恶意注入关键词经 param_* 参数化透传
            capturedSqls.clear();
            HttpResponse<String> injectionResp = get(client,
                    baseUrl + "/logs/search?keyword=" + url("'; DROP TABLE timeout") + "&level=ERROR&page=1&size=10",
                    "admin", null);
            assertThat(injectionResp.statusCode()).isEqualTo(200);
            JsonNode injJson = MAPPER.readTree(injectionResp.body());
            assertThat(injJson.path("total").asLong()).isEqualTo(1L);
            JsonNode first = injJson.path("items").get(0);
            assertThat(first.path("executionId").asText()).isEqualTo("ch-exec-1");
            assertThat(first.path("definitionKey").asText()).isEqualTo("order-sync");
            assertThat(first.path("workerGroup").asText()).isEqualTo("orders");
            assertThat(first.path("attempt").asInt()).isEqualTo(1);
            assertThat(first.path("seq").asLong()).isEqualTo(9L);
            assertThat(capturedSqls).isNotEmpty().allSatisfy(sql -> assertThat(sql).doesNotContain("DROP TABLE"));

            // 3. 受限主体 orders-op 自动收口至 orders 组，越权查 billing 返回 403，无 log:read 返回 403
            HttpResponse<String> ordersSearch = get(client,
                    baseUrl + "/logs/search?keyword=" + url("payment timeout"), "orders", null);
            assertThat(ordersSearch.statusCode()).isEqualTo(200);
            JsonNode ordersJson = MAPPER.readTree(ordersSearch.body());
            assertThat(ordersJson.path("total").asLong()).isEqualTo(1L);
            assertThat(ordersJson.path("items").get(0).path("executionId").asText()).isEqualTo("ch-exec-1");

            assertThat(get(client, baseUrl + "/logs/search?workerGroup=billing", "orders", null).statusCode())
                    .isEqualTo(403);
            assertThat(get(client, baseUrl + "/logs/search?keyword=timeout", "no-log", null).statusCode())
                    .isEqualTo(403);
        }
    }

    private void seedRow(String execId, String tenantId, String defKey, String group,
                         int attempt, long seq, String level, long loggedAt, String message) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("execution_id", execId);
        row.put("tenant_id", tenantId);
        row.put("definition_key", defKey);
        row.put("worker_group", group);
        row.put("attempt", attempt);
        row.put("seq", seq);
        row.put("level", level);
        row.put("logged_at", loggedAt);
        row.put("message", message);
        storedRows.add(row);
    }

    @SuppressWarnings("unchecked")
    private void handleClickHouseRequest(HttpExchange exchange) throws IOException {
        Map<String, String> queryMap = parseQuery(exchange.getRequestURI().getRawQuery());
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String enc = exchange.getRequestHeaders().getFirst("Content-Encoding");
        String body = (enc != null && enc.toLowerCase().contains("gzip"))
                ? gunzip(raw)
                : new String(raw, StandardCharsets.UTF_8);

        String urlQuery = queryMap.getOrDefault("query", "");
        if (urlQuery.startsWith("INSERT INTO")) {
            for (String line : body.split("\n")) {
                if (!line.isBlank()) {
                    storedRows.add(JSON.fromJson(line, Map.class));
                }
            }
            writeText(exchange, 200, "");
            return;
        }
        if (body.startsWith("CREATE TABLE IF NOT EXISTS")) {
            writeText(exchange, 200, "");
            return;
        }
        if (body.startsWith("SELECT ")) {
            capturedSqls.add(body);
            Map<String, String> params = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : queryMap.entrySet()) {
                if (e.getKey().startsWith("param_")) {
                    params.put(e.getKey().substring("param_".length()), e.getValue());
                }
            }
            List<Map<String, Object>> matched = filterRows(params);
            if (body.startsWith("SELECT uniqExact(")) {
                writeText(exchange, 200, "{\"total\":\"" + matched.size() + "\"}\n");
                return;
            }
            matched.sort(Comparator.comparingLong((Map<String, Object> r) -> asLong(r.get("logged_at"))).reversed());
            int offset = Integer.parseInt(params.getOrDefault("offset", "0"));
            int limit = Integer.parseInt(params.getOrDefault("limit", "50"));
            int start = Math.min(offset, matched.size());
            int end = Math.min(start + limit, matched.size());
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> r : matched.subList(start, end)) {
                sb.append(JSON.toJson(r)).append('\n');
            }
            writeText(exchange, 200, sb.toString());
            return;
        }
        writeText(exchange, 400, "unsupported");
    }

    private List<Map<String, Object>> filterRows(Map<String, String> params) {
        String tenantId = params.get("tenant_id");
        String singleWg = params.get("worker_group");
        List<String> wgList = new ArrayList<>();
        for (int i = 0; params.containsKey("wg_" + i); i++) {
            wgList.add(params.get("wg_" + i));
        }
        String level = params.get("level");
        List<String> tokens = new ArrayList<>();
        for (int i = 0; params.containsKey("kw_" + i); i++) {
            tokens.add(params.get("kw_" + i).toLowerCase());
        }
        List<Map<String, Object>> res = new ArrayList<>();
        for (Map<String, Object> row : storedRows) {
            if (tenantId != null && !tenantId.equals(String.valueOf(row.get("tenant_id")))) {
                continue;
            }
            if (singleWg != null && !singleWg.equals(String.valueOf(row.get("worker_group")))) {
                continue;
            }
            if (!wgList.isEmpty() && !wgList.contains(String.valueOf(row.get("worker_group")))) {
                continue;
            }
            if (level != null && !level.equals(String.valueOf(row.get("level")))) {
                continue;
            }
            String msg = String.valueOf(row.getOrDefault("message", "")).toLowerCase();
            boolean ok = true;
            for (String token : tokens) {
                if (!msg.contains(token)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                res.add(row);
            }
        }
        return res;
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                map.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                map.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static long asLong(Object val) {
        return val instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(val));
    }

    private static String gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void writeText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url, String token, String tenantHeader)
            throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET();
        if (tenantHeader != null) {
            req.header("X-Tenant-Id", tenantHeader);
        }
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String url(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
