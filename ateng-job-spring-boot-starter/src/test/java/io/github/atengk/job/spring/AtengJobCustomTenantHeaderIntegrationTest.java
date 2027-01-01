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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证控制面配置 {@code ateng.job.console.tenant-header} 时，{@code AdminContextResolver}、
 * 运行时 {@code GET /api/v1/openapi.json} 与租户切换链路完整使用自定义头名（#166）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class AtengJobCustomTenantHeaderIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @SpringBootApplication
    static class CustomTenantHeaderHostApp {
        @Bean
        AtengJobAuthProvider authProvider() {
            return request -> Optional.of(new JobPrincipal(
                    "super-admin", "平台超管", JobPermission.all(), Set.of()));
        }

        @Bean
        TenantScopeResolver tenantScopeResolver() {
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
    void respectsConfiguredTenantHeaderInAdminApiAndRuntimeOpenApi() throws Exception {
        String dbUrl = "jdbc:h2:mem:custom_th_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(CustomTenantHeaderHostApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.tenant-header=X-Ateng-Job-Tenant"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. 携带自定义租户头成功切换至 tenant-b
            HttpResponse<String> customResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Ateng-Job-Tenant", "tenant-b")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(customResp.statusCode()).isEqualTo(200);
            JsonNode customJson = MAPPER.readTree(customResp.body());
            assertThat(customJson.path("tenantScope").path("current").asText()).isEqualTo("tenant-b");

            // 2. 携带旧默认 X-Tenant-Id 时不再覆盖，保持宿主默认 tenant-a
            HttpResponse<String> legacyResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/bootstrap"))
                            .header("X-Tenant-Id", "tenant-b")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(legacyResp.statusCode()).isEqualTo(200);
            JsonNode legacyJson = MAPPER.readTree(legacyResp.body());
            assertThat(legacyJson.path("tenantScope").path("current").asText()).isEqualTo("tenant-a");

            // 3. 运行时 OpenAPI 文档反映实际配置的 X-Ateng-Job-Tenant
            HttpResponse<String> openApiResp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/openapi.json")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(openApiResp.statusCode()).isEqualTo(200);
            assertThat(openApiResp.body())
                    .contains("\"name\" : \"X-Ateng-Job-Tenant\"")
                    .doesNotContain("\"name\" : \"X-Tenant-Id\"");
        }
    }
}
