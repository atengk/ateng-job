package io.github.atengk.job.plugin.event.webhook;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WebhookSignatureSigner} 单元测试：验证 HMAC-SHA256 签名确定性、常量时间验签与非法密钥处理一致性。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WebhookSignatureSignerTest {

    @Test
    void signsAndVerifiesPayloadDeterministically() {
        byte[] payload = "{\"type\":\"ALERT_TRIGGERED\",\"executionId\":\"exec-1\"}".getBytes(StandardCharsets.UTF_8);
        String secret = "webhook-test-secret-01";

        String sig1 = WebhookSignatureSigner.sign(payload, secret);
        String sig2 = WebhookSignatureSigner.sign(payload, secret);

        assertThat(sig1).startsWith("sha256=").hasSize(7 + 64);
        assertThat(sig1).isEqualTo(sig2);
        assertThat(WebhookSignatureSigner.verify(payload, secret, sig1)).isTrue();
        assertThat(WebhookSignatureSigner.verify(payload, "wrong-secret", sig1)).isFalse();
        assertThat(WebhookSignatureSigner.verify("{\"tampered\":true}".getBytes(StandardCharsets.UTF_8), secret, sig1)).isFalse();
        assertThat(WebhookSignatureSigner.verify(payload, secret, sig1.substring(7))).isFalse();
        // 非法密钥在 verify 中统一返回 false 不抛异常
        assertThat(WebhookSignatureSigner.verify(payload, "secret\r\n", sig1)).isFalse();
        assertThat(WebhookSignatureSigner.verify(payload, "   ", sig1)).isFalse();
    }

    @Test
    void rejectsEmptyBlankOrControlCharacterSecretsWhenSigning() {
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WebhookSignatureSigner.sign(payload, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookSignatureSigner.sign(payload, "   "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookSignatureSigner.sign(payload, "secret-with-crlf\r\n"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
