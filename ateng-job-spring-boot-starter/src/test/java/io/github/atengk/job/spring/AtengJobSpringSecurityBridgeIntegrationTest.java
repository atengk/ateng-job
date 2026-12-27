package io.github.atengk.job.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.springsecurity.SpringSecurityAtengJobAuthProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Spring Security {@code GrantedAuthority} 零代码软桥接与默认全放行模式集成测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AtengJobSpringSecurityBridgeIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @SpringBootApplication
    static class SimpleWebApp {
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void supportsZeroConfigAllowAllModeByDefault() throws Exception {
        String dbUrl = "jdbc:h2:mem:allow_all_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(SimpleWebApp.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false"
        )) {
            int port = Integer.parseInt(ctx.getBean(Environment.class).getProperty("local.server.port"));
            HttpResponse<String> resp = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ateng-job/api/v1/bootstrap"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(resp.statusCode()).isEqualTo(200);
            JsonNode json = MAPPER.readTree(resp.body());
            assertThat(json.path("authMode").asText()).isEqualTo("allow-all");
            assertThat(json.path("principal").path("permissions")).hasSize(6);
            assertThat(json.path("tenantScope").path("multiTenantEnabled").asBoolean()).isFalse();
            assertThat(json.path("tenantScope").path("current").asText()).isEqualTo("default");
        }
    }

    @Test
    void bridgesSpringSecurityAuthoritiesWithoutCustomProviderBean() throws Exception {
        String dbUrl = "jdbc:h2:mem:sec_bridge_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(SimpleWebApp.class).run(
                "--spring.main.web-application-type=servlet",
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.auth.spring-security.enabled=true",
                "--ateng.job.console.auth.spring-security.authority-prefix=PERM_",
                "--ateng.job.console.auth.spring-security.authority-mappings.ROLE_JOB_VIEWER[0]=ateng-job:read"
        )) {
            assertThat(ctx.getBean(AtengJobAuthProvider.class))
                    .isInstanceOf(SpringSecurityAtengJobAuthProvider.class);

            MockMvc mockMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) ctx).build();

            // 1. 无认证返回 401
            mockMvc.perform(get("/ateng-job/api/v1/bootstrap"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

            // 2. 注入认证主体后映射角色、前缀与工作组数据域
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("sec-user", "n/a", List.of(
                            new SimpleGrantedAuthority("ROLE_JOB_VIEWER"),
                            new SimpleGrantedAuthority("PERM_ateng-job:execution:trigger"),
                            new SimpleGrantedAuthority("ateng-job:group:orders")
                    )));
            mockMvc.perform(get("/ateng-job/api/v1/bootstrap"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.authMode").value("spring-security"))
                    .andExpect(jsonPath("$.principal.id").value("sec-user"))
                    .andExpect(jsonPath("$.principal.allowedWorkerGroups[0]").value("orders"));

            // 3. 拥有 READ 权限可查定义列表，但缺 DEFINITION_WRITE 创建定义返回 403，越权工作组返回 403
            mockMvc.perform(get("/ateng-job/api/v1/definitions"))
                    .andExpect(status().isOk());
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post("/ateng-job/api/v1/definitions")
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"definitionKey\":\"denied-def\",\"handlerName\":\"h\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("PERMISSION_DENIED"))
                    .andExpect(jsonPath("$.requiredPermission").value("ateng-job:definition:write"));
            mockMvc.perform(get("/ateng-job/api/v1/definitions").param("workerGroup", "billing"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("WORKER_GROUP_FORBIDDEN"));
        }
    }
}
