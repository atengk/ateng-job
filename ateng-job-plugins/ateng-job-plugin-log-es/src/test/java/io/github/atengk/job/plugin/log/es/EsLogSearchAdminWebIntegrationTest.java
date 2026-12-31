package io.github.atengk.job.plugin.log.es;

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
 * 接缝 2 + 接缝 3 集成测试：真实装配 {@code ateng-job-plugin-log-es} 启动 Spring Boot WebMVC 控制面，
 * 验证 {@code /bootstrap} 下发 {@code capabilities.logSearch=true}、跨执行全文检索分页定位信息、
 * {@code ateng-job:log:read} 鉴权、租户隔离及 {@code allowedWorkerGroups} 强收口。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class EsLogSearchAdminWebIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final DefaultJobJsonCodec JSON = new DefaultJobJsonCodec();

    private HttpServer esStubServer;
    private String esEndpoint;
    private final List<Map<String, Object>> storedDocs = new CopyOnWriteArrayList<>();

    @SpringBootApplication
    static class EsAdminWebTestApp {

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
        storedDocs.clear();
        esStubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        esStubServer.setExecutor(Executors.newCachedThreadPool());
        esStubServer.createContext("/", this::handleEsRequest);
        esStubServer.start();
        esEndpoint = "http://127.0.0.1:" + esStubServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (esStubServer != null) {
            esStubServer.stop(0);
        }
    }

    @Test
    void wiresEsPluginIntoControlPlaneBootstrapAndLogSearchApiWithSecurityIsolation() throws Exception {
        String dbUrl = "jdbc:h2:mem:es_admin_web_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try (ConfigurableApplicationContext ctx = new SpringApplication(EsAdminWebTestApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.log.es.enabled=true",
                "--ateng.job.log.es.endpoint=" + esEndpoint,
                "--ateng.job.log.es.bulk-flush-interval=30ms"
        )) {
            JobEngine engine = ctx.getBean(JobEngine.class);
            assertThat(engine.supportsLogSearch()).isTrue();
            assertThat(engine.logStore()).isInstanceOf(EsJobLogStore.class);
            assertThat(ctx.getBean(SearchableJobLogStore.class)).isInstanceOf(EsJobLogStore.class);

            // 直接向 ES 桩写入跨执行、跨工作组、跨租户结构化日志文档（同时验证走通真实 EsJobLogStore _bulk 写链路）
            EsJobLogStore esStore = ctx.getBean(EsJobLogStore.class);
            long baseTs = 1_767_100_000_000L;
            seedEsDoc("es-exec-1", "tenant-a", "order-sync", "orders", 1, 7L, "ERROR",
                    baseTs + 100L, "es payment timeout order=101");
            seedEsDoc("es-exec-2", "tenant-a", "billing-settle", "billing", 2, 3L, "ERROR",
                    baseTs + 200L, "es payment timeout invoice=202");
            seedEsDoc("es-exec-3", "tenant-b", "order-sync", "orders", 1, 1L, "ERROR",
                    baseTs + 300L, "tenant-b payment timeout secret");
            // 同步通过 EsJobLogStore 写一条新日志验证批刷链路
            esStore.appendBatch(List.of(new ExecutionLogEntry(
                    "es-exec-live", 1, 1L, "tenant-a", LogLevel.INFO, baseTs + 400L, "live bulk log line")));
            assertThat(esStore.flush(Duration.ofSeconds(5))).isTrue();

            String baseUrl = "http://127.0.0.1:" + ctx.getEnvironment().getProperty("local.server.port")
                    + "/ateng-job/api/v1";

            // 1. /bootstrap 返回 capabilities.logSearch = true
            HttpResponse<String> bootResp = get(client, baseUrl + "/bootstrap", "admin", null);
            assertThat(bootResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(bootResp.body()).path("capabilities").path("logSearch").asBoolean()).isTrue();

            // 2. 全组管理员跨执行检索返回定位完整的分页命中（tenant-a 命中 2 条，不泄漏 tenant-b）
            HttpResponse<String> adminSearch = get(client,
                    baseUrl + "/logs/search?keyword=" + url("payment timeout") + "&level=ERROR&page=1&size=10",
                    "admin", null);
            assertThat(adminSearch.statusCode()).isEqualTo(200);
            JsonNode adminJson = MAPPER.readTree(adminSearch.body());
            assertThat(adminJson.path("total").asLong()).isEqualTo(2L);
            assertThat(adminJson.path("items")).hasSize(2);
            JsonNode first = adminJson.path("items").get(0);
            assertThat(first.path("executionId").asText()).isEqualTo("es-exec-2");
            assertThat(first.path("definitionKey").asText()).isEqualTo("billing-settle");
            assertThat(first.path("workerGroup").asText()).isEqualTo("billing");
            assertThat(first.path("attempt").asInt()).isEqualTo(2);
            assertThat(first.path("seq").asLong()).isEqualTo(3L);

            // 3. 受限主体 orders-op 自动收口至 orders 组，越权查 billing 返回 403
            HttpResponse<String> ordersSearch = get(client,
                    baseUrl + "/logs/search?keyword=" + url("payment timeout"), "orders", null);
            assertThat(ordersSearch.statusCode()).isEqualTo(200);
            JsonNode ordersJson = MAPPER.readTree(ordersSearch.body());
            assertThat(ordersJson.path("total").asLong()).isEqualTo(1L);
            assertThat(ordersJson.path("items").get(0).path("executionId").asText()).isEqualTo("es-exec-1");

            assertThat(get(client, baseUrl + "/logs/search?workerGroup=billing", "orders", null).statusCode())
                    .isEqualTo(403);
            assertThat(get(client, baseUrl + "/logs/search?keyword=timeout", "no-log", null).statusCode())
                    .isEqualTo(403);
        }
    }

    private void seedEsDoc(String execId, String tenantId, String defKey, String group,
                           int attempt, long seq, String level, long loggedAt, String message) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("execution_id", execId);
        doc.put("tenant_id", tenantId);
        doc.put("definition_key", defKey);
        doc.put("worker_group", group);
        doc.put("attempt", attempt);
        doc.put("seq", seq);
        doc.put("level", level);
        doc.put("logged_at", loggedAt);
        doc.put("message", message);
        storedDocs.add(doc);
    }

    @SuppressWarnings("unchecked")
    private void handleEsRequest(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String enc = exchange.getRequestHeaders().getFirst("Content-Encoding");
        String body = (enc != null && enc.toLowerCase().contains("gzip"))
                ? gunzip(raw)
                : new String(raw, StandardCharsets.UTF_8);

        if (path.startsWith("/_index_template/")) {
            writeJson(exchange, 200, "{\"acknowledged\":true}");
            return;
        }
        if ("/_bulk".equals(path)) {
            String[] lines = body.split("\n");
            for (int i = 0; i + 1 < lines.length; i += 2) {
                if (!lines[i + 1].isBlank()) {
                    storedDocs.add(JSON.fromJson(lines[i + 1], Map.class));
                }
            }
            writeJson(exchange, 200, "{\"took\":1,\"errors\":false,\"items\":[]}");
            return;
        }
        if (path.endsWith("/_search")) {
            Map<String, Object> dsl = JSON.fromJson(body, Map.class);
            int from = dsl.get("from") instanceof Number n ? n.intValue() : 0;
            int size = dsl.get("size") instanceof Number n ? n.intValue() : 50;
            Map<String, Object> bool = (Map<String, Object>) ((Map<String, Object>) dsl.get("query")).get("bool");
            List<Map<String, Object>> filters = (List<Map<String, Object>>) bool.getOrDefault("filter", List.of());
            List<Map<String, Object>> musts = (List<Map<String, Object>>) bool.getOrDefault("must", List.of());

            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> doc : storedDocs) {
                if (matchesFilters(doc, filters) && matchesMusts(doc, musts)) {
                    matched.add(doc);
                }
            }
            matched.sort(Comparator.comparingLong((Map<String, Object> d) -> asLong(d.get("logged_at"))).reversed());
            int start = Math.min(from, matched.size());
            int end = Math.min(start + size, matched.size());
            List<Map<String, Object>> hits = new ArrayList<>();
            for (Map<String, Object> doc : matched.subList(start, end)) {
                hits.add(Map.of("_source", doc));
            }
            writeJson(exchange, 200, JSON.toJson(Map.of(
                    "hits", Map.of("total", Map.of("value", matched.size(), "relation", "eq"), "hits", hits))));
            return;
        }
        writeJson(exchange, 404, "{\"error\":\"not_found\"}");
    }

    @SuppressWarnings("unchecked")
    private static boolean matchesFilters(Map<String, Object> doc, List<Map<String, Object>> filters) {
        for (Map<String, Object> f : filters) {
            if (f.containsKey("term")) {
                Map<String, Object> term = (Map<String, Object>) f.get("term");
                for (Map.Entry<String, Object> e : term.entrySet()) {
                    Object actual = doc.get(e.getKey());
                    if (actual == null || !String.valueOf(actual).equals(String.valueOf(e.getValue()))) {
                        return false;
                    }
                }
            } else if (f.containsKey("terms")) {
                Map<String, Object> terms = (Map<String, Object>) f.get("terms");
                for (Map.Entry<String, Object> e : terms.entrySet()) {
                    List<?> allowed = (List<?>) e.getValue();
                    Object actual = doc.get(e.getKey());
                    if (actual == null || allowed.stream().noneMatch(v -> String.valueOf(v).equals(String.valueOf(actual)))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean matchesMusts(Map<String, Object> doc, List<Map<String, Object>> musts) {
        for (Map<String, Object> m : musts) {
            if (m.containsKey("match")) {
                Map<String, Object> match = (Map<String, Object>) m.get("match");
                for (Map.Entry<String, Object> e : match.entrySet()) {
                    String text = String.valueOf(doc.getOrDefault(e.getKey(), "")).toLowerCase();
                    Map<String, Object> spec = (Map<String, Object>) e.getValue();
                    for (String token : String.valueOf(spec.get("query")).toLowerCase().split("\\s+")) {
                        if (!token.isBlank() && !text.contains(token)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static long asLong(Object val) {
        return val instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(val));
    }

    private static String gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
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
