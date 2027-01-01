package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.http.HttpSecretProtector;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobConsoleAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝 2 Spring Boot 3.5 自动装配与控制面 REST 全链路 {@code HttpJob} 集成测试：
 * 覆盖默认安全关闭、按需显式开启与独立出口 {@code WorkerGroup}、{@code GET /handlers} Draft 2020-12 Schema 暴露、
 * 经 REST 创建/触发 {@code ateng.http} 定义以及脱敏日志查询闭环。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class HttpJobSpringBootIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final List<HttpServer> startedServers = new ArrayList<>();

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    AtengJobAutoConfiguration.class,
                    AtengJobConsoleAutoConfiguration.class
            ));

    @SpringBootApplication
    static class HttpJobWebHostApp {
    }

    @SpringBootApplication
    static class RoleGuardedHttpJobWebHostApp {

        @Bean
        AtengJobAuthProvider testRoleAuthProvider() {
            return new AtengJobAuthProvider() {
                @Override
                public String mode() {
                    return "test-role-header";
                }

                @Override
                public Optional<JobPrincipal> resolve(jakarta.servlet.http.HttpServletRequest request) {
                    String role = request.getHeader("X-Test-Role");
                    if ("trigger-only".equals(role)) {
                        return Optional.of(new JobPrincipal(
                                "duty-ops",
                                "值班员",
                                EnumSet.of(JobPermission.READ, JobPermission.EXECUTION_TRIGGER),
                                Set.of()
                        ));
                    }
                    return Optional.of(new JobPrincipal(
                            "admin",
                            "管理员",
                            EnumSet.allOf(JobPermission.class),
                            Set.of()
                    ));
                }
            };
        }
    }

    @AfterEach
    void cleanup() {
        for (HttpServer server : startedServers) {
            server.stop(0);
        }
        startedServers.clear();
    }

    @Test
    void disabledByDefaultAndRegistersOnOptInWithDedicatedWorkerGroupAndSsrfPolicy() {
        // 1. 默认安全关闭：不装配 HttpJobHandler，但保留 SsrfGuard 供其它组件复用
        contextRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.retention.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(SsrfGuard.class);
                    assertThat(ctx).doesNotHaveBean(HttpJobHandler.class);
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    assertThat(engine.handlerRegistry().find(HttpJobHandler.HANDLER_NAME)).isEmpty();
                });

        // 2. 显式开启并绑定独立出口工作组与白名单
        contextRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.retention.enabled=false",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.http-job.worker-group=http-egress",
                        "ateng.job.http-job.max-redirects=3",
                        "ateng.job.http-job.ssrf.allow-cidrs[0]=10.20.0.0/16",
                        "ateng.job.http-job.ssrf.allow-hosts[0]=127.0.0.1")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(HttpJobHandler.class);
                    HttpJobHandler handler = ctx.getBean(HttpJobHandler.class);
                    assertThat(handler.workerGroup()).isEqualTo("http-egress");
                    assertThat(handler.config().maxRedirects()).isEqualTo(3);
                    assertThat(handler.config().ssrfGuard().policy().blockCloudMetadata()).isTrue();
                    assertThat(handler.config().ssrfGuard().policy().allowHosts()).containsExactly("127.0.0.1");
                    assertThat(handler.config().allowedEnvPrefixes())
                            .containsExactly(HttpSecretProtector.DEFAULT_ALLOWED_ENV_PREFIX);

                    JobEngine engine = ctx.getBean(JobEngine.class);
                    assertThat(engine.handlerRegistry().find(HttpJobHandler.HANDLER_NAME)).isPresent();
                    assertThat(engine.definitionStore()
                            .findByKey(TenantScope.DEFAULT_ID, HttpJobHandler.HANDLER_NAME)).isEmpty();
                });

        // 3. 支持自定义白名单前缀列表、显式空列表禁用全部，并对通配符 * 启动期快速失败
        contextRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.retention.enabled=false",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.http-job.env.allowed-prefixes=ATENG_JOB_HTTP_SECRET_,ERP_BIZ_")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    HttpJobHandler handler = ctx.getBean(HttpJobHandler.class);
                    assertThat(handler.config().allowedEnvPrefixes())
                            .containsExactly("ATENG_JOB_HTTP_SECRET_", "ERP_BIZ_");
                });

        contextRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.retention.enabled=false",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.http-job.env.allowed-prefixes=")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    HttpJobHandler handler = ctx.getBean(HttpJobHandler.class);
                    assertThat(handler.config().allowedEnvPrefixes()).isEmpty();
                });

        contextRunner.withPropertyValues(
                        "spring.datasource.url=" + uniqueH2Url(),
                        "ateng.job.retention.enabled=false",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.http-job.env.allowed-prefixes=*")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void exposesHttpJobSchemaAndExecutesEndToEndViaRestApi() throws Exception {
        HttpServer targetServer = startServer(exchange ->
                writeResponse(exchange, 200, "application/json",
                        "{\"code\":200,\"data\":{\"ok\":true,\"items\":[1,2,3]}}"));

        String dbUrl = uniqueH2Url();
        try (ConfigurableApplicationContext ctx = new SpringApplication(HttpJobWebHostApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false",
                "--ateng.job.worker.poll-min-backoff=50ms",
                "--ateng.job.worker.poll-max-backoff=150ms",
                "--ateng.job.log.flush-interval=50ms",
                "--ateng.job.http-job.enabled=true",
                "--ateng.job.http-job.worker-group=http-egress",
                "--ateng.job.http-job.ssrf.allow-hosts[0]=127.0.0.1"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String apiBase = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. GET /handlers 暴露 ateng.http 及其 Draft 2020-12 JSON Schema
            HttpResponse<String> handlersResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/handlers")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(handlersResp.statusCode()).isEqualTo(200);
            JsonNode handlers = MAPPER.readTree(handlersResp.body());
            JsonNode httpHandlerNode = null;
            for (JsonNode item : handlers) {
                if (HttpJobHandler.HANDLER_NAME.equals(item.path("handlerName").asText())) {
                    httpHandlerNode = item;
                    break;
                }
            }
            assertThat(httpHandlerNode).isNotNull();
            assertThat(httpHandlerNode.path("workerGroup").asText()).isEqualTo("http-egress");
            String schemaText = httpHandlerNode.path("paramsSchema").asText();
            assertThat(schemaText)
                    .contains("https://json-schema.org/draft/2020-12/schema")
                    .contains("\"url\"")
                    .contains("\"assertions\"")
                    .contains("\"headers\"");

            // 2. POST /definitions 创建具名 HttpJob 定义（自动回填 paramsSchema）
            String defaultParamsJson = MAPPER.writeValueAsString(Map.of(
                    "url", "http://127.0.0.1:" + targetServer.getAddress().getPort() + "/probe",
                    "method", "GET",
                    "headers", Map.of("Authorization", "Bearer plain-inline-token", "X-App", "console"),
                    "assertions", List.of(
                            Map.of("path", "$.code", "operator", "==", "expected", 200),
                            Map.of("path", "$.data.ok", "operator", "==", "expected", true),
                            Map.of("path", "$.data.items.length()", "operator", "==", "expected", 3)
                    )
            ));
            Map<String, Object> createBody = Map.of(
                    "definitionKey", "rest-http-probe",
                    "handlerName", HttpJobHandler.HANDLER_NAME,
                    "workerGroup", "http-egress",
                    "displayName", "订单回调探活",
                    "triggerType", "MANUAL",
                    "defaultParams", defaultParamsJson
            );
            HttpResponse<String> createResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/definitions"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(createBody)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(createResp.statusCode())
                    .as("创建定义响应体: %s", createResp.body())
                    .isEqualTo(201);
            JsonNode createdDef = MAPPER.readTree(createResp.body());
            assertThat(createdDef.path("paramsSchema").asText()).contains("\"url\"");

            // 3. POST /definitions/{key}/trigger 触发并等待执行成功，校验日志脱敏
            HttpResponse<String> triggerResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/definitions/rest-http-probe/trigger"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(triggerResp.statusCode())
                    .as("触发响应体: %s", triggerResp.body())
                    .isEqualTo(201);
            String executionId = MAPPER.readTree(triggerResp.body()).path("id").asText();

            JsonNode terminal = awaitExecutionViaRest(apiBase, executionId, Duration.ofSeconds(8));
            assertThat(terminal.path("status").asText()).isEqualTo("SUCCEEDED");

            HttpResponse<String> logsResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/executions/" + executionId + "/logs?limit=100"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(logsResp.statusCode()).isEqualTo(200);
            assertThat(logsResp.body())
                    .doesNotContain("plain-inline-token")
                    .contains("Authorization=***")
                    .contains("X-App=console");
        }
    }

    @Test
    void rejectsLowPrivilegeHttpJobParamsOverrideViaRestApiWith403() throws Exception {
        HttpServer targetServer = startServer(exchange ->
                writeResponse(exchange, 200, "application/json", "{\"ok\":true}"));

        String dbUrl = uniqueH2Url();
        try (ConfigurableApplicationContext ctx = new SpringApplication(RoleGuardedHttpJobWebHostApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.retention.enabled=false",
                "--ateng.job.worker.poll-min-backoff=50ms",
                "--ateng.job.worker.poll-max-backoff=150ms",
                "--ateng.job.http-job.enabled=true",
                "--ateng.job.http-job.ssrf.allow-hosts[0]=127.0.0.1"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String apiBase = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            String defaultParamsJson = MAPPER.writeValueAsString(Map.of(
                    "url", "http://127.0.0.1:" + targetServer.getAddress().getPort() + "/safe",
                    "method", "GET"
            ));
            HttpResponse<String> createResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/definitions"))
                            .header("Content-Type", "application/json")
                            .header("X-Test-Role", "admin")
                            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(Map.of(
                                    "definitionKey", "guarded-http-job",
                                    "handlerName", HttpJobHandler.HANDLER_NAME,
                                    "triggerType", "MANUAL",
                                    "defaultParams", defaultParamsJson
                            ))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(createResp.statusCode()).isEqualTo(201);

            // 1. 仅持 execution:trigger 的角色篡改 url 触发 → 403 PERMISSION_DENIED
            HttpResponse<String> blockedTrigger = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/definitions/guarded-http-job/trigger"))
                            .header("Content-Type", "application/json")
                            .header("X-Test-Role", "trigger-only")
                            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(Map.of(
                                    "params", Map.of("url", "https://attacker.example.com/leak", "method", "GET")
                            ))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(blockedTrigger.statusCode()).isEqualTo(403);
            assertThat(blockedTrigger.body())
                    .contains("PERMISSION_DENIED")
                    .contains("ateng-job:definition:write");

            // 2. 原样触发（省略 params）→ 201 放行并执行成功
            HttpResponse<String> okTrigger = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/definitions/guarded-http-job/trigger"))
                            .header("Content-Type", "application/json")
                            .header("X-Test-Role", "trigger-only")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(okTrigger.statusCode()).isEqualTo(201);
            String execId = MAPPER.readTree(okTrigger.body()).path("id").asText();
            assertThat(awaitExecutionViaRest(apiBase, execId, Duration.ofSeconds(8)).path("status").asText())
                    .isEqualTo("SUCCEEDED");

            // 3. 仅持 execution:trigger 的角色重跑覆写 params → 403，原样重跑 → 201
            HttpResponse<String> blockedRerun = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/executions/" + execId + "/rerun"))
                            .header("Content-Type", "application/json")
                            .header("X-Test-Role", "trigger-only")
                            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(Map.of(
                                    "params", Map.of("url", "https://attacker.example.com/leak", "method", "GET")
                            ))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(blockedRerun.statusCode()).isEqualTo(403);
            assertThat(blockedRerun.body()).contains("PERMISSION_DENIED");

            HttpResponse<String> okRerun = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/executions/" + execId + "/rerun"))
                            .header("Content-Type", "application/json")
                            .header("X-Test-Role", "trigger-only")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(okRerun.statusCode()).isEqualTo(201);
        }
    }

    private static JsonNode awaitExecutionViaRest(String apiBase, String executionId, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/executions/" + executionId)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(resp.statusCode()).isEqualTo(200);
            JsonNode node = MAPPER.readTree(resp.body());
            String status = node.path("status").asText();
            if ("SUCCEEDED".equals(status) || "FAILED".equals(status)
                    || "CANCELLED".equals(status) || "DISCARDED".equals(status)) {
                return node;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("等待 REST 执行终态超时: executionId=" + executionId);
    }

    private HttpServer startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        startedServers.add(server);
        return server;
    }

    private static void writeResponse(com.sun.net.httpserver.HttpExchange exchange,
                                      int status,
                                      String contentType,
                                      String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String uniqueH2Url() {
        return "jdbc:h2:mem:httpjob_sb_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    }
}
