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
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sa-Token 自定义 {@code AtengJobAuthProvider} 集成测试：验证 Bearer 与同源 Cookie 鉴权、
 * 权限映射、{@code allowedWorkerGroups} 隔离、{@code TenantScope} 与令牌吊销立即失效。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("sa-token")
class SaTokenHostIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void enforcesSaTokenBearerAndCookieAuthPermissionsWorkerGroupsAndRevocation() throws Exception {
        // 1. 未认证返回 401
        ResponseEntity<String> unauth = restTemplate.getForEntity("/ateng-job/api/v1/bootstrap", String.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 2. Bearer 令牌签发（billing-viewer：tenant-beta + billing 只读）
        String viewerToken = issueToken("billing-viewer", false);
        JsonNode boot = MAPPER.readTree(
                getWithHeaders("/ateng-job/api/v1/bootstrap", viewerToken, null, null).getBody());
        assertThat(boot.path("authMode").asText()).isEqualTo("sa-token");
        assertThat(boot.path("tenantScope").path("current").asText()).isEqualTo("tenant-beta");
        assertThat(boot.path("principal").path("permissions")).hasSize(1);
        assertThat(boot.path("principal").path("permissions").get(0).asText()).isEqualTo("ateng-job:read");
        assertThat(boot.path("principal").path("allowedWorkerGroups").get(0).asText()).isEqualTo("billing");

        // 3. 可查本组本租户，跨组 orders 返回 403 WORKER_GROUP_FORBIDDEN
        ResponseEntity<String> allowedDefs = getWithHeaders("/ateng-job/api/v1/definitions", viewerToken, null, null);
        assertThat(allowedDefs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(allowedDefs.getBody()).contains("beta-billing-reconcile").doesNotContain("alpha-orders-sync");

        ResponseEntity<String> deniedGroup = getWithHeaders(
                "/ateng-job/api/v1/definitions?workerGroup=orders", viewerToken, null, null);
        assertThat(deniedGroup.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(deniedGroup.getBody()).contains("WORKER_GROUP_FORBIDDEN");

        // 4. 兼容同源 satoken Cookie 透传鉴权
        String adminCookieToken = issueToken("platform-admin", true);
        ResponseEntity<String> cookieGlobal = getWithHeaders(
                "/ateng-job/api/v1/definitions", null, "satoken=" + adminCookieToken, "global");
        assertThat(cookieGlobal.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cookieGlobal.getBody()).contains("global-platform-audit");

        // 5. 吊销令牌后立刻返回 401
        ResponseEntity<Map> revoked = restTemplate.postForEntity(
                "/host/api/auth/revoke", Map.of("token", viewerToken), Map.class);
        assertThat(revoked.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> afterRevoke = getWithHeaders("/ateng-job/api/v1/bootstrap", viewerToken, null, null);
        assertThat(afterRevoke.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private String issueToken(String userId, boolean writeCookie) {
        ResponseEntity<Map> resp = restTemplate.postForEntity(
                "/host/api/auth/token",
                Map.of("userId", userId, "ttlSeconds", 120, "writeCookie", writeCookie),
                Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return String.valueOf(resp.getBody().get("accessToken"));
    }

    private ResponseEntity<String> getWithHeaders(String url, String token, String cookie, String tenantId) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (cookie != null) {
            headers.set(HttpHeaders.COOKIE, cookie);
        }
        if (tenantId != null) {
            headers.set("X-Tenant-Id", tenantId);
        }
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }
}
