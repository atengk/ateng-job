package io.github.atengk.job.plugin.event.webhook;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WebhookEventConfig} 单元测试：校验控制字符拦截、受限头保护、异常不泄密与日志脱敏。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WebhookEventConfigTest {

    @Test
    void sanitizesUrlQuerySigningSecretAndSensitiveHeadersInToString() {
        WebhookEventConfig config = WebhookEventConfig.builder("https://hooks.example.com/events?token=TOP_SECRET_TOKEN")
                .header("Authorization", "Bearer MY_API_TOKEN")
                .header("X-Auth-Key", "MY_AUTH_KEY")
                .header("X-Access-Key", "MY_ACCESS_KEY")
                .header("X-Custom-Tenant", "tenant-a")
                .signingSecret("MY_HMAC_SECRET")
                .build();

        String text = config.toString();
        assertThat(config.sanitizedUrl()).isEqualTo("https://hooks.example.com/events");
        assertThat(text).contains("https://hooks.example.com/events")
                .contains("Authorization=***")
                .contains("X-Auth-Key=***")
                .contains("X-Access-Key=***")
                .contains("X-Custom-Tenant=tenant-a")
                .contains("signingSecret=<configured>")
                .doesNotContain("TOP_SECRET_TOKEN")
                .doesNotContain("MY_API_TOKEN")
                .doesNotContain("MY_AUTH_KEY")
                .doesNotContain("MY_ACCESS_KEY")
                .doesNotContain("MY_HMAC_SECRET");
    }

    @Test
    void rejectsInvalidUrlWithoutLeakingQuerySecretUserInfoBlankSecretOrRestrictedHeaders() {
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://hooks.example.com/bad path?token=LEAK_CHECK_999").build())
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("LEAK_CHECK_999"));
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://user:pass@hooks.example.com/events").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://hooks.example.com/a\r\n").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookEventConfig.builder("ftp://hooks.example.com/a").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://hooks.example.com/a")
                .signingSecret("   ").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://hooks.example.com/a")
                .method("DELETE").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://hooks.example.com/a")
                .header("X-Bad", "val\nInjected: 1").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookEventConfig.builder("https://hooks.example.com/a")
                .header("Host", "evil.example.com").build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
