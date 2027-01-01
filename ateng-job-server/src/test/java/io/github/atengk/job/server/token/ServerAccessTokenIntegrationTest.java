package io.github.atengk.job.server.token;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.server.AtengJobServerApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code ateng-job-server} {@code ACCESS_TOKEN} 模式端到端 HTTP 集成测试（ADR-0014）。
 *
 * <p>覆盖：空引导根令牌启动快失败、多租户联用告警、根令牌与托管令牌能力位与 {@code ?embed=true} 隐藏、
 * 只读权限 403 拦截、{@code allowedWorkerGroups} 隔离、吊销即时生效，以及非 {@code ACCESS_TOKEN} 模式零建表零端点隔离。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
@ExtendWith(OutputCaptureExtension.class)
class ServerAccessTokenIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ROOT_TOKEN = "YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS";

    @Test
    void accessTokenModeFailsFastWhenBootstrapTokenBlank() {
        String dbUrl = "jdbc:h2:mem:server_at_blank_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        assertThatThrownBy(() -> new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=ACCESS_TOKEN",
                "--ateng.job.server.auth.static-token="
        )).hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void staticTokenModeDoesNotCreateAccessTokenTableOrExposeEndpoints() throws Exception {
        String dbUrl = "jdbc:h2:mem:server_st_iso_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=STATIC_TOKEN",
                "--ateng.job.server.auth.static-token=" + ROOT_TOKEN
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            HttpResponse<String> bootstrap = get(port, "/ateng-job/api/v1/bootstrap", ROOT_TOKEN);
            assertThat(bootstrap.statusCode()).isEqualTo(200);
            JsonNode bootJson = MAPPER.readTree(bootstrap.body());
            assertThat(bootJson.path("authMode").asText()).isEqualTo("server-static-token");
            assertThat(bootJson.path("capabilities").path("accessTokens").asBoolean()).isFalse();

            // STATIC_TOKEN 模式未注册令牌管理 Controller，访问返回 404
            HttpResponse<String> tokensResp = get(port, "/ateng-job/api/v1/access-tokens", ROOT_TOKEN);
            assertThat(tokensResp.statusCode()).isEqualTo(404);

            // 数据库严禁建出 ateng_job_access_token 表
            try (Connection conn = DriverManager.getConnection(dbUrl, "sa", "");
                 ResultSet rs = conn.getMetaData().getTables(null, null, "ATENG_JOB_ACCESS_TOKEN", null)) {
                assertThat(rs.next()).isFalse();
            }
        }
    }

    @Test
    void accessTokenEndToEndLifecyclePermissionsWorkerGroupsEmbedAndMultiTenantWarning(CapturedOutput output)
            throws Exception {
        String dbUrl = "jdbc:h2:mem:server_at_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=ACCESS_TOKEN",
                "--ateng.job.server.auth.static-token=" + ROOT_TOKEN,
                "--ateng.job.server.multi-tenant.enabled=true"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));

            // 1. 验证 ACCESS_TOKEN + multi-tenant.enabled=true 输出准确隔离提示日志，且不再存在 X-Forwarded-Tenant 伪造面
            assertThat(output.getAll())
                    .contains("ACCESS_TOKEN")
                    .contains("X-Forwarded-Tenant")
                    .doesNotContain("请求方可能直接伪造");

            // 2. 引导根令牌：非嵌入态 accessTokens=true，?embed=true 隐藏能力位
            HttpResponse<String> rootBoot = get(port, "/ateng-job/api/v1/bootstrap", ROOT_TOKEN);
            assertThat(rootBoot.statusCode()).isEqualTo(200);
            JsonNode rootBootJson = MAPPER.readTree(rootBoot.body());
            assertThat(rootBootJson.path("authMode").asText()).isEqualTo("server-access-token");
            assertThat(rootBootJson.path("capabilities").path("accessTokens").asBoolean()).isTrue();

            HttpResponse<String> embedBoot = get(port, "/ateng-job/api/v1/bootstrap?embed=true", ROOT_TOKEN);
            assertThat(embedBoot.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(embedBoot.body()).path("capabilities").path("accessTokens").asBoolean())
                    .isFalse();

            // 3. 根令牌签发只读 + demo 工作组体验令牌
            String createBody = """
                    {
                      "principalId": "demo-viewer",
                      "displayName": "Public Demo Viewer",
                      "permissions": ["ateng-job:read", "ateng-job:log:read"],
                      "allowedWorkerGroups": ["demo"],
                      "canManageTokens": false,
                      "description": "公网只读体验"
                    }
                    """;
            HttpResponse<String> createdResp = postJson(port, "/ateng-job/api/v1/access-tokens", ROOT_TOKEN, createBody);
            assertThat(createdResp.statusCode()).isEqualTo(201);
            JsonNode createdJson = MAPPER.readTree(createdResp.body());
            String tokenId = createdJson.path("token").path("id").asText();
            String plainToken = createdJson.path("plainTextToken").asText();
            assertThat(plainToken).startsWith("ajk_");
            // 严禁在服务端日志中输出明文令牌
            assertThat(output.getAll()).doesNotContain(plainToken);

            // 4. 只读令牌访问 /bootstrap 返回精确权限且 capabilities.accessTokens=false；且强制忽略伪造的 X-Forwarded-Tenant
            HttpResponse<String> viewerBoot = HTTP.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/bootstrap"))
                            .header("Authorization", "Bearer " + plainToken)
                            .header("X-Forwarded-Tenant", "tenant-spoofed")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(viewerBoot.statusCode()).isEqualTo(200);
            JsonNode viewerBootJson = MAPPER.readTree(viewerBoot.body());
            assertThat(viewerBootJson.path("principal").path("id").asText()).isEqualTo("demo-viewer");
            assertThat(viewerBootJson.path("tenantScope").path("current").asText()).isEqualTo("default");
            assertThat(viewerBootJson.path("principal").path("permissions").toString())
                    .isEqualTo("[\"ateng-job:log:read\",\"ateng-job:read\"]");
            assertThat(viewerBootJson.path("principal").path("allowedWorkerGroups").toString())
                    .isEqualTo("[\"demo\"]");
            assertThat(viewerBootJson.path("capabilities").path("accessTokens").asBoolean()).isFalse();

            // 5. 只读令牌调管理接口 403、调写接口 403、越权工作组 403、授权工作组 200
            HttpResponse<String> viewerListTokens = get(port, "/ateng-job/api/v1/access-tokens", plainToken);
            assertThat(viewerListTokens.statusCode()).isEqualTo(403);
            assertThat(viewerListTokens.body()).contains("ACCESS_TOKEN_MANAGE_FORBIDDEN");

            HttpResponse<String> viewerWriteDef = postJson(
                    port,
                    "/ateng-job/api/v1/definitions",
                    plainToken,
                    "{\"definitionKey\":\"d1\",\"handlerName\":\"h1\",\"workerGroup\":\"demo\"}"
            );
            assertThat(viewerWriteDef.statusCode()).isEqualTo(403);
            assertThat(viewerWriteDef.body()).contains("PERMISSION_DENIED");

            HttpResponse<String> viewerWrongGroup = get(
                    port, "/ateng-job/api/v1/definitions?workerGroup=billing", plainToken);
            assertThat(viewerWrongGroup.statusCode()).isEqualTo(403);
            assertThat(viewerWrongGroup.body()).contains("WORKER_GROUP_FORBIDDEN");

            HttpResponse<String> viewerAllowedGroup = get(
                    port, "/ateng-job/api/v1/definitions?workerGroup=demo", plainToken);
            assertThat(viewerAllowedGroup.statusCode()).isEqualTo(200);

            // 验证执行列表与工作流列表同样遵守 allowedWorkerGroups 隔离
            HttpResponse<String> viewerWrongExecGroup = get(
                    port, "/ateng-job/api/v1/executions?workerGroup=billing", plainToken);
            assertThat(viewerWrongExecGroup.statusCode()).isEqualTo(403);
            assertThat(viewerWrongExecGroup.body()).contains("WORKER_GROUP_FORBIDDEN");

            HttpResponse<String> viewerAllowedExecGroup = get(
                    port, "/ateng-job/api/v1/executions?workerGroup=demo", plainToken);
            assertThat(viewerAllowedExecGroup.statusCode()).isEqualTo(200);

            HttpResponse<String> viewerWorkflows = get(
                    port, "/ateng-job/api/v1/workflows", plainToken);
            assertThat(viewerWorkflows.statusCode()).isEqualTo(200);

            // 6. 验证已过期令牌认证返回 401（创建一个短命令牌并等待过期）
            long soonExpireAt = System.currentTimeMillis() + 300L;
            HttpResponse<String> shortResp = postJson(port, "/ateng-job/api/v1/access-tokens", ROOT_TOKEN,
                    """
                    {
                      "principalId": "short-lived",
                      "displayName": "Short Lived",
                      "permissions": ["ateng-job:read"],
                      "expiresAt": %d
                    }
                    """.formatted(soonExpireAt));
            assertThat(shortResp.statusCode()).isEqualTo(201);
            String shortPlain = MAPPER.readTree(shortResp.body()).path("plainTextToken").asText();
            Thread.sleep(450L);
            assertThat(get(port, "/ateng-job/api/v1/bootstrap", shortPlain).statusCode()).isEqualTo(401);

            // 7. 根令牌一键吊销后，只读令牌立刻返回 401 UNAUTHORIZED
            HttpResponse<String> revokeResp = postJson(
                    port, "/ateng-job/api/v1/access-tokens/" + tokenId + "/revoke", ROOT_TOKEN, "");
            assertThat(revokeResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(revokeResp.body()).path("status").asText()).isEqualTo("REVOKED");

            HttpResponse<String> afterRevoke = get(port, "/ateng-job/api/v1/bootstrap", plainToken);
            assertThat(afterRevoke.statusCode()).isEqualTo(401);
        }
    }

    private static HttpResponse<String> get(int port, String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postJson(int port, String path, String bearerToken, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
