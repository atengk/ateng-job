package io.github.atengk.job.sample.host;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Security 零代码软桥接宿主集成测试：验证 401/403、{@code allowedWorkerGroups}、
 * {@code TenantScope} 三域隔离、{@code CSP: frame-ancestors} 与宿主页可达性。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SpringSecurityHostIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void enforcesSpringSecurityBridgePermissionsWorkerGroupsTenantScopeAndCsp() throws Exception {
        // 1. 宿主门户静态页可达且未输出 X-Frame-Options 冲突头
        ResponseEntity<String> hostPage = restTemplate.getForEntity("/host/index.html", String.class);
        assertThat(hostPage.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(hostPage.getBody()).contains("embed-sdk.js");
        assertThat(hostPage.getHeaders().getFirst("X-Frame-Options")).isNull();

        // 2. 未携带令牌访问控制面 API 返回 401 + CSP frame-ancestors
        ResponseEntity<String> unauth = restTemplate.getForEntity("/ateng-job/api/v1/bootstrap", String.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unauth.getHeaders().getFirst("Content-Security-Policy"))
                .isEqualTo("frame-ancestors 'self'");
        assertThat(unauth.getHeaders().getFirst("X-Frame-Options")).isNull();

        // 3. orders-operator（tenant-alpha + orders 工作组 + 触发/取消/读日志）
        String opsToken = issueToken("orders-operator");
        JsonNode opsBootstrap = MAPPER.readTree(
                getWithToken("/ateng-job/api/v1/bootstrap", opsToken, null).getBody());
        assertThat(opsBootstrap.path("authMode").asText()).isEqualTo("spring-security");
        assertThat(opsBootstrap.path("tenantScope").path("multiTenantEnabled").asBoolean()).isTrue();
        assertThat(opsBootstrap.path("tenantScope").path("current").asText()).isEqualTo("tenant-alpha");
        assertThat(opsBootstrap.path("principal").path("allowedWorkerGroups").get(0).asText()).isEqualTo("orders");

        ResponseEntity<String> opsDefs = getWithToken("/ateng-job/api/v1/definitions", opsToken, null);
        assertThat(opsDefs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(opsDefs.getBody()).contains("alpha-orders-sync").doesNotContain("alpha-billing-reconcile");

        ResponseEntity<String> crossGroup = getWithToken(
                "/ateng-job/api/v1/definitions?workerGroup=billing", opsToken, null);
        assertThat(crossGroup.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(crossGroup.getBody()).contains("WORKER_GROUP_FORBIDDEN");

        ResponseEntity<String> deniedWrite = postJsonWithToken(
                "/ateng-job/api/v1/definitions", opsToken, null,
                "{\"definitionKey\":\"denied-by-sec\",\"handlerName\":\"orders-sync\"}");
        assertThat(deniedWrite.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(deniedWrite.getBody()).contains("PERMISSION_DENIED");

        // 4. 普通租户试图通过 X-Tenant-Id 越权切至 tenant-beta 返回 403
        ResponseEntity<String> crossTenant = getWithToken(
                "/ateng-job/api/v1/definitions", opsToken, "tenant-beta");
        assertThat(crossTenant.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 5. platform-admin 可切换至 tenant-beta 与平台级 global 域
        String adminToken = issueToken("platform-admin");
        ResponseEntity<String> betaDefs = getWithToken(
                "/ateng-job/api/v1/definitions", adminToken, "tenant-beta");
        assertThat(betaDefs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(betaDefs.getBody()).contains("beta-billing-reconcile").doesNotContain("alpha-orders-sync");

        ResponseEntity<String> globalDefs = getWithToken(
                "/ateng-job/api/v1/definitions", adminToken, "global");
        assertThat(globalDefs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(globalDefs.getBody()).contains("global-platform-audit");
    }

    private String issueToken(String userId) {
        ResponseEntity<Map> resp = restTemplate.postForEntity(
                "/host/api/auth/token", Map.of("userId", userId, "ttlSeconds", 120), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return String.valueOf(resp.getBody().get("accessToken"));
    }

    private ResponseEntity<String> getWithToken(String url, String token, String tenantId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        if (tenantId != null) {
            headers.set("X-Tenant-Id", tenantId);
        }
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> postJsonWithToken(String url, String token, String tenantId, String json) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (tenantId != null) {
            headers.set("X-Tenant-Id", tenantId);
        }
        return restTemplate.exchange(url, HttpMethod.POST, new HttpEntity<>(json, headers), String.class);
    }
}
