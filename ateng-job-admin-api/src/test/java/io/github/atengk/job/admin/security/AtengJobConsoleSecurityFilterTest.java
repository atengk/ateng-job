package io.github.atengk.job.admin.security;

import io.github.atengk.job.admin.web.AdminPathHelper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AtengJobConsoleSecurityFilter} 与 {@link AdminPathHelper} 安全边界单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AtengJobConsoleSecurityFilterTest {

    @Test
    void rejectsWildcardAndNullFrameAncestors() {
        assertThatThrownBy(() -> new AtengJobConsoleSecurityFilter("/ateng-job", List.of("*")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("*");
        assertThatThrownBy(() -> new AtengJobConsoleSecurityFilter("/ateng-job", List.of("null")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AtengJobConsoleSecurityFilter("/ateng-job", List.of("'null'")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AtengJobConsoleSecurityFilter("/ateng-job", List.of("https://host.example/sub")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AtengJobConsoleSecurityFilter("/ateng-job", List.of("https://user:pass@portal.example")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizesTrailingSlashAndSupportsRootBasePathAndMatrixParams() throws Exception {
        AtengJobConsoleSecurityFilter rootFilter = new AtengJobConsoleSecurityFilter(
                "/", List.of("'self'", "https://portal.example/"));

        MockHttpServletRequest apiWithMatrix = new MockHttpServletRequest(
                "GET", "/biz/api/v1;jsessionid=ABC123/bootstrap");
        apiWithMatrix.setContextPath("/biz");
        MockHttpServletResponse apiResp = new MockHttpServletResponse();
        rootFilter.doFilter(apiWithMatrix, apiResp, new MockFilterChain());
        assertThat(apiResp.getHeader("Content-Security-Policy"))
                .isEqualTo("frame-ancestors 'self' https://portal.example");
        assertThat(apiResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(apiResp.getHeader("Cache-Control")).isEqualTo("no-store");

        MockHttpServletRequest rootBaseReq = new MockHttpServletRequest("GET", "/api/v1/bootstrap");
        assertThat(AdminPathHelper.resolvePublicBasePath(rootBaseReq, "/")).isEqualTo("/");
        assertThat(AdminPathHelper.resolvePublicApiPrefix(rootBaseReq, "/")).isEqualTo("/api/v1");
    }

    @Test
    void writesCspAndApiSecurityHeadersOnlyWithinConsoleScope() throws Exception {
        AtengJobConsoleSecurityFilter filter = new AtengJobConsoleSecurityFilter(
                "/ops-job/", List.of("'self'", "https://portal.example:8443"));

        // 1. 非控制台路径不附加头
        MockHttpServletRequest bizReq = new MockHttpServletRequest("GET", "/biz-app/orders");
        bizReq.setContextPath("/biz-app");
        MockHttpServletResponse bizResp = new MockHttpServletResponse();
        filter.doFilter(bizReq, bizResp, new MockFilterChain());
        assertThat(bizResp.getHeader("Content-Security-Policy")).isNull();

        // 2. 控制台页面路径输出 CSP frame-ancestors
        MockHttpServletRequest uiReq = new MockHttpServletRequest("GET", "/biz-app/ops-job/");
        uiReq.setContextPath("/biz-app");
        MockHttpServletResponse uiResp = new MockHttpServletResponse();
        filter.doFilter(uiReq, uiResp, new MockFilterChain());
        assertThat(uiResp.getHeader("Content-Security-Policy"))
                .isEqualTo("frame-ancestors 'self' https://portal.example:8443");
        assertThat(uiResp.getHeader("X-Content-Type-Options")).isNull();

        // 2b. embed-sdk.js 同样附带精确 CSP frame-ancestors 响应头
        MockHttpServletRequest sdkReq = new MockHttpServletRequest("GET", "/biz-app/ops-job/embed-sdk.js");
        sdkReq.setContextPath("/biz-app");
        MockHttpServletResponse sdkResp = new MockHttpServletResponse();
        filter.doFilter(sdkReq, sdkResp, new MockFilterChain());
        assertThat(sdkResp.getHeader("Content-Security-Policy"))
                .isEqualTo("frame-ancestors 'self' https://portal.example:8443");

        // 3. API 路径同时输出 CSP、nosniff 与 no-store
        MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/biz-app/ops-job/api/v1/bootstrap");
        apiReq.setContextPath("/biz-app");
        MockHttpServletResponse apiResp = new MockHttpServletResponse();
        filter.doFilter(apiReq, apiResp, new MockFilterChain());
        assertThat(apiResp.getHeader("Content-Security-Policy"))
                .isEqualTo("frame-ancestors 'self' https://portal.example:8443");
        assertThat(apiResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(apiResp.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void sanitizesForwardedPrefixAgainstInjection() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/biz/ateng-job/api/v1/bootstrap");
        req.setContextPath("/biz");
        req.addHeader(AdminPathHelper.FORWARDED_PREFIX_HEADER, "/gw/, /inner");
        assertThat(AdminPathHelper.resolvePublicBasePath(req, "/ateng-job/")).isEqualTo("/gw/biz/ateng-job");
        assertThat(AdminPathHelper.resolvePublicApiPrefix(req, "/ateng-job")).isEqualTo("/gw/biz/ateng-job/api/v1");

        MockHttpServletRequest evil = new MockHttpServletRequest("GET", "/biz/ateng-job/api/v1/bootstrap");
        evil.setContextPath("/biz");
        evil.addHeader(AdminPathHelper.FORWARDED_PREFIX_HEADER, "https://evil.example/x");
        assertThat(AdminPathHelper.resolvePublicBasePath(evil, "/ateng-job")).isEqualTo("/biz/ateng-job");

        MockHttpServletRequest traversal = new MockHttpServletRequest("GET", "/biz/ateng-job/api/v1/bootstrap");
        traversal.setContextPath("/biz");
        traversal.addHeader(AdminPathHelper.FORWARDED_PREFIX_HEADER, "/a/../b");
        assertThat(AdminPathHelper.resolvePublicBasePath(traversal, "/ateng-job")).isEqualTo("/biz/ateng-job");

        for (String badPrefix : List.of("//evil.example", "/gw?x=1", "/gw/%2e%2e", "/gw;jsessionid=1")) {
            MockHttpServletRequest badReq = new MockHttpServletRequest("GET", "/biz/ateng-job/api/v1/bootstrap");
            badReq.setContextPath("/biz");
            badReq.addHeader(AdminPathHelper.FORWARDED_PREFIX_HEADER, badPrefix);
            assertThat(AdminPathHelper.resolvePublicBasePath(badReq, "/ateng-job"))
                    .as("非法 X-Forwarded-Prefix 必须被丢弃: %s", badPrefix)
                    .isEqualTo("/biz/ateng-job");
        }
    }
}
