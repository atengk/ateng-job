package io.github.atengk.job.plugin.log.loki;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LokiLogStoreConfig} 端点归一化、WebSocket 协议派生、鉴权头构造与全路径脱敏单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class LokiLogStoreConfigTest {

    @Test
    void buildsHttpsAndSubPathEndpointsAndDerivesWssUriSafely() {
        LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                .endpoint("https://loki.corp.internal:3100/gateway/loki///")
                .scopeOrgId("tenant-alpha")
                .bearerAuth("top-secret-bearer-token")
                .serviceLabel("ateng-job-prod")
                .defaultWorkerGroup("orders")
                .gzipEnabled(true)
                .websocketTailEnabled(true)
                .maxPushRetries(2)
                .retryInitialBackoff(Duration.ofMillis(50))
                .build();

        assertThat(config.endpoint()).isEqualTo("https://loki.corp.internal:3100/gateway/loki");
        assertThat(config.pushUri().toString())
                .isEqualTo("https://loki.corp.internal:3100/gateway/loki/loki/api/v1/push");
        assertThat(config.queryRangeUri("query=x").toString())
                .isEqualTo("https://loki.corp.internal:3100/gateway/loki/loki/api/v1/query_range?query=x");
        assertThat(config.tailWebSocketUri("query=x").toString())
                .isEqualTo("wss://loki.corp.internal:3100/gateway/loki/loki/api/v1/tail?query=x");
        assertThat(config.authorizationHeaderValue()).isEqualTo("Bearer top-secret-bearer-token");
        assertThat(config.toString()).doesNotContain("top-secret-bearer-token");
    }

    @Test
    void computesBasicAuthAndMasksCredentialsInUrlAndErrors() {
        LokiLogStoreConfig basic = LokiLogStoreConfig.builder()
                .endpoint("http://127.0.0.1:3100")
                .basicAuth("ops-user", "my-secret-pass")
                .build();

        assertThat(basic.authorizationHeaderValue()).startsWith("Basic ");
        assertThat(basic.toString())
                .doesNotContain("my-secret-pass")
                .doesNotContain("ops-user");

        assertThat(LokiLogStoreConfig.maskUrl("HTTPS://alice:p@ssword@loki.internal:3100/path"))
                .isEqualTo("HTTPS://***@loki.internal:3100/path");
        assertThat(LokiLogStoreConfig.maskUrl("https://alice:secret@loki.internal:3100/api?token=TOP_SECRET#frag"))
                .isEqualTo("https://***@loki.internal:3100/api?<redacted>");

        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .endpoint("https://alice:never-leak@loki.internal:3100")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("never-leak")
                .hasMessageContaining("***@");
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .endpoint("ftp://alice:never-leak@loki.internal:3100?token=TOP_SECRET")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("never-leak")
                .hasMessageNotContaining("TOP_SECRET")
                .hasMessageContaining("***@")
                .hasMessageContaining("?<redacted>");
    }

    @Test
    void rejectsIncompleteAuthAndInvalidBounds() {
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .authMode(LokiLogStoreConfig.AuthMode.BASIC)
                .username("only-user")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .authMode(LokiLogStoreConfig.AuthMode.BEARER)
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .endpoint("http://127.0.0.1:3100?bad=query")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .maxLinesPerExecution(0)
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .tailPollInterval(Duration.ofMillis(5))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .retryInitialBackoff(Duration.ofNanos(100))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .scopeOrgId("org-a\r\nX-Injected: bad")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .basicAuth("bad:user", "pass")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LokiLogStoreConfig.builder()
                .bearerAuth("token-with\nnewline")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
