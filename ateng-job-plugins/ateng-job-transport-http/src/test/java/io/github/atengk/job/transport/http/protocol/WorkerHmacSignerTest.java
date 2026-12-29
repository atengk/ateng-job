package io.github.atengk.job.transport.http.protocol;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 纯 JDK 机器鉴权 HMAC-SHA256 签名契约测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class WorkerHmacSignerTest {

    @Test
    void computesDeterministicSha256AndSignsVerifiesCanonicalRequest() {
        byte[] emptyBody = new byte[0];
        // NIST 空串 SHA-256 已知真值矢量，非自指计算
        assertThat(WorkerHmacSigner.sha256Hex(emptyBody))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");

        byte[] body = "{\"nodeId\":\"worker-1\",\"workerGroup\":\"orders\"}".getBytes(StandardCharsets.UTF_8);
        String secret = "YOUR_HMAC_TEST_SECRET_1234567890";
        long timestampMs = 1_767_000_000_000L;
        String nonce = "nonce-abc-123";

        String signature = WorkerHmacSigner.sign(
                secret, "post", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders", body);

        assertThat(signature).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders", body, signature))
                .isTrue();
    }

    @Test
    void rejectsTamperedMethodPathTimestampNonceGroupBodyOrSecret() {
        byte[] body = "{\"workerGroup\":\"orders\"}".getBytes(StandardCharsets.UTF_8);
        String secret = "YOUR_GROUP_A_SECRET_1234567890";
        long timestampMs = 1_767_000_000_000L;
        String nonce = "nonce-xyz-987";

        String signature = WorkerHmacSigner.sign(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders", body);

        assertThat(WorkerHmacSigner.verify(
                secret, "PUT", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders", body, signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.COMPLETE, timestampMs, nonce, "orders", body, signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs + 1L, nonce, "orders", body, signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, "other-nonce", "orders", body, signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "billing", body, signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders",
                "{\"workerGroup\":\"billing\"}".getBytes(StandardCharsets.UTF_8), signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                "YOUR_OTHER_SECRET_1234567890", "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders",
                body, signature)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders", body, null)).isFalse();
        assertThat(WorkerHmacSigner.verify(
                secret, "POST", WorkerProtocolPaths.CLAIM, timestampMs, nonce, "orders", body, "deadbeef")).isFalse();
    }

    @Test
    void rejectsBlankSecretAndProvidesConstantTimeEquals() {
        assertThatThrownBy(() -> WorkerHmacSigner.sign(
                "   ", "POST", WorkerProtocolPaths.CLAIM, 1L, "n1", "orders", new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(WorkerHmacSigner.constantTimeEquals("abc-123", "abc-123")).isTrue();
        assertThat(WorkerHmacSigner.constantTimeEquals("abc-123", "abc-124")).isFalse();
        assertThat(WorkerHmacSigner.constantTimeEquals(null, "abc-123")).isFalse();
        assertThat(WorkerHmacSigner.constantTimeEquals("abc-123", null)).isFalse();
    }
}
