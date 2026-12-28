package io.github.atengk.job.admin.web;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AdminConsoleUiController} 尾斜杠重定向（保障 {@code base: './'} 相对资源解析）与缺失产物提示测试。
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
}
