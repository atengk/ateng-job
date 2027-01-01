package io.github.atengk.job.admin.web;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AdminConsoleUiController} 尾斜杠重定向（保障 {@code base: './'} 相对资源解析）、
 * 缺失产物提示与服务端权威起源白名单注入测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class AdminConsoleUiControllerTest {

    @Test
    void redirectsBasePathWithoutTrailingSlashPreservingContextPrefixAndQuery() {
        AdminConsoleUiController controller = new AdminConsoleUiController("/ops-job");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/biz-app/ops-job");
        request.setContextPath("/biz-app");
        request.addHeader(AdminPathHelper.FORWARDED_PREFIX_HEADER, "/gw");
        request.setQueryString("theme=dark&embed=1");

        ResponseEntity<?> response = controller.serveIndex(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
                .isEqualTo("/gw/biz-app/ops-job/?theme=dark&embed=1");
    }

    @Test
    void returnsHelpful404WhenUiBundleIsNotBuilt() {
        AdminConsoleUiController controller = new AdminConsoleUiController("/ops-job");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/biz-app/ops-job/");
        request.setContextPath("/biz-app");

        ResponseEntity<?> response = controller.serveIndex(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).asString().contains("-Pbuild-ui");
    }

    @Test
    void stripsMatrixParametersBeforeMatchingBasePathRedirect() {
        AdminConsoleUiController controller = new AdminConsoleUiController("/ops-job");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/biz-app/ops-job;jsessionid=abc");
        request.setContextPath("/biz-app");

        ResponseEntity<?> response = controller.serveIndex(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
                .isEqualTo("/biz-app/ops-job/");
    }

    @Test
    void dropsQueryStringContainingCrlfCharacters() {
        AdminConsoleUiController controller = new AdminConsoleUiController("/ops-job");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ops-job");
        request.setQueryString("theme=dark\r\nSet-Cookie: evil=1");

        ResponseEntity<?> response = controller.serveIndex(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
                .isEqualTo("/ops-job/");
    }

    @Test
    void injectsValidatedAllowedOriginsMetaAndEscapesAttributes() {
        String template = "<!doctype html><html><head>"
                + "<meta name=\"ateng-job-allowed-origins\" content=\"\" />"
                + "</head><body></body></html>";

        String injected = AdminConsoleUiController.injectAllowedOriginsMeta(
                template, "'self' https://portal.example:8443");
        assertThat(injected).contains(
                "<meta name=\"ateng-job-allowed-origins\" content=\"&#39;self&#39; https://portal.example:8443\" />");

        String noneInjected = AdminConsoleUiController.injectAllowedOriginsMeta(
                template.replace("content=\"\" />", "content=\"\">"), "");
        assertThat(noneInjected).contains(
                "<meta name=\"ateng-job-allowed-origins\" content=\"\" />");

        String escaped = AdminConsoleUiController.injectAllowedOriginsMeta(
                template, "a&b\"c<d>e'f");
        assertThat(escaped).contains("content=\"a&amp;b&quot;c&lt;d&gt;e&#39;f\"");
    }

    @Test
    void rejectsWildcardOrNullFrameAncestorsInConstructor() {
        assertThatThrownBy(() -> new AdminConsoleUiController("/ops-job", List.of("*")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminConsoleUiController("/ops-job", List.of("null")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void formatsAllowedOriginsMetaValueOmittingNoneOnly() {
        AdminConsoleUiController noneOnly = new AdminConsoleUiController("/ops-job", List.of("'none'"));
        assertThat(noneOnly.allowedOriginsMetaValue()).isEmpty();

        AdminConsoleUiController mixed = new AdminConsoleUiController(
                "/ops-job", List.of("'self'", "https://portal.example:8443", "'self'"));
        assertThat(mixed.allowedOriginsMetaValue()).isEqualTo("'self' https://portal.example:8443");
    }

    @Test
    void injectsAuthModeMetaReplacingPlaceholderOrBeforeHeadClose() {
        String withPlaceholder = "<!doctype html><html><head>"
                + "<meta name=\"ateng-job-auth-mode\" content=\"\" />"
                + "</head><body></body></html>";
        assertThat(AdminConsoleUiController.injectAuthModeMeta(withPlaceholder, "server-static-token"))
                .contains("<meta name=\"ateng-job-auth-mode\" content=\"server-static-token\" />");

        String withoutPlaceholder = "<!doctype html><html><head><title>App</title></head><body></body></html>";
        assertThat(AdminConsoleUiController.injectAuthModeMeta(withoutPlaceholder, "server-static-token"))
                .contains("<meta name=\"ateng-job-auth-mode\" content=\"server-static-token\" />")
                .contains("</head>");
    }

    @Test
    void injectsTenantHeaderMetaAndRejectsForbiddenHeaderNames() {
        String withPlaceholder = "<!doctype html><html><head>"
                + "<meta name=\"ateng-job-tenant-header\" content=\"\" />"
                + "</head><body></body></html>";
        assertThat(AdminConsoleUiController.injectTenantHeaderMeta(withPlaceholder, "X-Ateng-Job-Tenant"))
                .contains("<meta name=\"ateng-job-tenant-header\" content=\"X-Ateng-Job-Tenant\" />");

        String withoutPlaceholder = "<!doctype html><html><head><title>App</title></head><body></body></html>";
        assertThat(AdminConsoleUiController.injectTenantHeaderMeta(withoutPlaceholder, "X-Ateng-Job-Tenant"))
                .contains("<meta name=\"ateng-job-tenant-header\" content=\"X-Ateng-Job-Tenant\" />")
                .contains("</head>");

        AdminConsoleUiController custom = new AdminConsoleUiController(
                "/ops-job", List.of("'self'"), "server-access-token", "X-Ateng-Job-Tenant");
        assertThat(custom.tenantHeaderMetaValue()).isEqualTo("X-Ateng-Job-Tenant");

        for (String forbidden : List.of("Host", "Cookie", "Authorization", "X-Forwarded-Tenant",
                "X-Ateng-Job-Proxy-Secret", "Proxy-Auth", "Sec-Fetch-Site", "Bad Header",
                "X-Bad\r\nHeader", "X-Tenant-Leading\n", "\rX-Tenant-Trailing")) {
            assertThatThrownBy(() -> new AdminConsoleUiController("/ops-job", List.of("'self'"), "", forbidden))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
