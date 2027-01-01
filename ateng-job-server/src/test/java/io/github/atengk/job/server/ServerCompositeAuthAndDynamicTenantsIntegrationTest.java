package io.github.atengk.job.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code TRUSTED_HEADER_OR_ACCESS_TOKEN} 五态复合鉴权与 {@code X-Forwarded-Available-Tenants}
 * 动态可用租户清单全链路集成测试（#167 / #168 / ADR-0014）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class ServerCompositeAuthAndDynamicTenantsIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ROOT_TOKEN = "YOUR_COMPOSITE_ROOT_TOKEN_123456";
    private static final String PROXY_SECRET = "YOUR_COMPOSITE_PROXY_SECRET_123456";

    @Test
    void compositeModeFailsFastWhenStaticTokenOrSharedSecretMissing() {
        String dbUrl1 = "jdbc:h2:mem:comp_fail1_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        assertThatThrownBy(() -> new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl1,
                "--ateng.job.server.auth.mode=TRUSTED_HEADER_OR_ACCESS_TOKEN",
                "--ateng.job.server.auth.static-token=" + ROOT_TOKEN
        )).rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shared-secret");

        String dbUrl2 = "jdbc:h2:mem:comp_fail2_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        assertThatThrownBy(() -> new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl2,
                "--ateng.job.server.auth.mode=TRUSTED_HEADER_OR_ACCESS_TOKEN",
                "--ateng.job.server.auth.trusted-header.shared-secret=" + PROXY_SECRET
        )).rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("static-token");
    }

    @Test
    void compositeModeRoutesUnambiguouslyAndIsolatesProxyHeadersAndTokenManagement() throws Exception {
        String dbUrl = "jdbc:h2:mem:comp_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.server.auth.mode=TRUSTED_HEADER_OR_ACCESS_TOKEN",
                "--ateng.job.server.auth.static-token=" + ROOT_TOKEN,
                "--ateng.job.server.auth.trusted-header.shared-secret=" + PROXY_SECRET,
                "--ateng.job.server.multi-tenant.enabled=true",
                "--ateng.job.server.multi-tenant.available-tenants[0]=tenant-static"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. 无任何凭据访问 /bootstrap 返回 401
            HttpResponse<String> unauth = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(unauth.statusCode()).isEqualTo(401);

            // 2. 可信代理分支：完整解析 X-Forwarded-* 与动态可用租户清单，但 canManageAccessTokens 恒为 false
            HttpResponse<String> proxyAdminBoot = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", PROXY_SECRET)
                            .header("X-Forwarded-User", "bff-admin")
                            .header("X-Forwarded-User-Name", "Host Platform Admin")
                            .header("X-Forwarded-Permissions", "*")
                            .header("X-Forwarded-Tenant", "tenant-bff")
                            .header("X-Forwarded-Available-Tenants", "tenant-dyn-1, tenant-dyn-2")
                            // 即便同时附带引导根令牌，也严格锁定在 TRUSTED_HEADER 分支
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(proxyAdminBoot.statusCode()).isEqualTo(200);
            JsonNode proxyAdminJson = MAPPER.readTree(proxyAdminBoot.body());
            assertThat(proxyAdminJson.path("authMode").asText()).isEqualTo("server-trusted-header-or-access-token");
            assertThat(proxyAdminJson.path("principal").path("id").asText()).isEqualTo("bff-admin");
            assertThat(proxyAdminJson.path("capabilities").path("accessTokens").asBoolean()).isFalse();
            assertThat(proxyAdminJson.path("tenantScope").path("current").asText()).isEqualTo("tenant-bff");
            assertThat(proxyAdminJson.path("tenantScope").path("availableTenants").toString())
                    .contains("tenant-bff", "tenant-static", "tenant-dyn-1", "tenant-dyn-2", "global");

            // 代理分支调用 /access-tokens 管理接口必须返回 403 ACCESS_TOKEN_MANAGE_FORBIDDEN
            HttpResponse<String> proxyManageDenied = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/access-tokens"))
                            .header("X-Ateng-Job-Proxy-Secret", PROXY_SECRET)
                            .header("X-Forwarded-User", "bff-admin")
                            .header("X-Forwarded-Permissions", "*")
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(proxyManageDenied.statusCode()).isEqualTo(403);
            assertThat(proxyManageDenied.body()).contains("ACCESS_TOKEN_MANAGE_FORBIDDEN");

            // 3. 代理分支普通用户忽略 X-Forwarded-Available-Tenants
            HttpResponse<String> proxyNormalBoot = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", PROXY_SECRET)
                            .header("X-Forwarded-User", "bff-viewer")
                            .header("X-Forwarded-Permissions", "ateng-job:read")
                            .header("X-Forwarded-Tenant", "tenant-bff")
                            .header("X-Forwarded-Available-Tenants", "tenant-dyn-1,tenant-dyn-2")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(proxyNormalBoot.statusCode()).isEqualTo(200);
            JsonNode proxyNormalJson = MAPPER.readTree(proxyNormalBoot.body());
            assertThat(proxyNormalJson.path("tenantScope").path("availableTenants").toString())
                    .isEqualTo("[\"tenant-bff\"]");

            // 4. 错误代理密钥、空白代理密钥、或密钥正确但缺 X-Forwarded-User -> 硬拒 401，绝不降级到 ACCESS_TOKEN
            HttpResponse<String> wrongSecret = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", "WRONG_SECRET")
                            .header("X-Forwarded-User", "bff-admin")
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(wrongSecret.statusCode()).isEqualTo(401);

            HttpResponse<String> blankSecret = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", "   ")
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(blankSecret.statusCode()).isEqualTo(401);

            HttpResponse<String> missingUser = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Ateng-Job-Proxy-Secret", PROXY_SECRET)
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(missingUser.statusCode()).isEqualTo(401);

            // 5. 未带代理密钥头 -> 走 ACCESS_TOKEN 分支：根令牌拥有令牌管理权，且强制忽略伪造的代理租户头
            HttpResponse<String> rootBoot = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .header("X-Forwarded-Tenant", "tenant-forged")
                            .header("X-Forwarded-Available-Tenants", "tenant-forged-list")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(rootBoot.statusCode()).isEqualTo(200);
            JsonNode rootJson = MAPPER.readTree(rootBoot.body());
            assertThat(rootJson.path("capabilities").path("accessTokens").asBoolean()).isTrue();
            assertThat(rootJson.path("tenantScope").path("current").asText()).isEqualTo("default");
            assertThat(rootJson.path("tenantScope").path("availableTenants").toString())
                    .contains("default", "tenant-static", "global")
                    .doesNotContain("tenant-forged");

            // 持有 TENANT_ADMIN 的令牌仍可通过控制面租户覆盖头 X-Tenant-Id 切换租户
            HttpResponse<String> rootSwitch = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .header("X-Tenant-Id", "tenant-static")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(rootSwitch.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(rootSwitch.body()).path("tenantScope").path("current").asText())
                    .isEqualTo("tenant-static");

            // 6. 签发普通只读 ajk_ 令牌，验证直连伪造 X-Forwarded-Tenant 无法越权跨租户
            String createBody = """
                    {
                      "principalId": "oncall-viewer",
                      "displayName": "值班只读",
                      "permissions": ["ateng-job:read"],
                      "canManageTokens": false
                    }
                    """;
            HttpResponse<String> createResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/access-tokens"))
                            .header("Authorization", "Bearer " + ROOT_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(createBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(createResp.statusCode()).isEqualTo(201);
            String viewerToken = MAPPER.readTree(createResp.body()).path("plainTextToken").asText();

            HttpResponse<String> viewerSpoof = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("Authorization", "Bearer " + viewerToken)
                            .header("X-Forwarded-Tenant", "tenant-bff")
                            .header("X-Forwarded-Available-Tenants", "tenant-bff")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(viewerSpoof.statusCode()).isEqualTo(200);
            JsonNode viewerJson = MAPPER.readTree(viewerSpoof.body());
            assertThat(viewerJson.path("tenantScope").path("current").asText()).isEqualTo("default");
            assertThat(viewerJson.path("tenantScope").path("availableTenants").toString()).isEqualTo("[\"default\"]");
        }
    }
}
