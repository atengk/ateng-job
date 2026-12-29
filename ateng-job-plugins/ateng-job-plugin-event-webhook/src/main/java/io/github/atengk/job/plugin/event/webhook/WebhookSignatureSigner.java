package io.github.atengk.job.plugin.event.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Webhook 旁路事件 {@code HMAC-SHA256} 防篡改签名器（纯 JDK 17，零第三方依赖）。
 *
 * <p>签名格式统一为 {@code sha256=<64 位小写十六进制摘要>}，默认写入 {@code X-Ateng-Job-Signature} 请求头；
 * 验签时采用 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对以抵御时序侧信道攻击。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WebhookSignatureSigner {

    /**
     * 默认防篡改签名请求头名称。
     */
    public static final String DEFAULT_SIGNATURE_HEADER = "X-Ateng-Job-Signature";

    /**
     * 签名头值算法前缀。
     */
    public static final String SIGNATURE_PREFIX = "sha256=";

    private static final String HMAC_SHA256_ALGORITHM = "HmacSHA256";
    private static final char[] LOWER_HEX = "0123456789abcdef".toCharArray();

    private WebhookSignatureSigner() {
    }

    /**
     * 使用指定密钥对 UTF-8 请求体字节计算 {@code sha256=<hex>} 签名。
     *
     * @param payload UTF-8 请求体字节数组（不能为空）
     * @param secret  签名密钥（不能为空或纯空白，且严禁包含控制字符）
     * @return {@code sha256=<64位小写hex>} 签名头值
     */
    public static String sign(byte[] payload, String secret) {
        Objects.requireNonNull(payload, "payload 不能为空");
        validateSecret(secret);
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256_ALGORITHM);
            SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256_ALGORITHM);
            mac.init(keySpec);
            byte[] digest = mac.doFinal(payload);
            return SIGNATURE_PREFIX + toLowerHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("初始化 HmacSHA256 签名器失败", ex);
        }
    }

    /**
     * 校验 Webhook 请求携带的签名头值是否与载荷及密钥一致（常量时间比对）。
     *
     * <p>任意参数缺失、密钥格式非法（如空串、纯空白或含控制字符）或签名不匹配均统一返回 {@code false}。</p>
     *
     * @param payload              UTF-8 请求体字节数组
     * @param secret               签名密钥
     * @param signatureHeaderValue 收到的签名头值
     * @return 签名完全一致返回 {@code true}
     */
    public static boolean verify(byte[] payload, String secret, String signatureHeaderValue) {
        if (payload == null || !isValidSecret(secret) || signatureHeaderValue == null) {
            return false;
        }
        String trimmedHeader = signatureHeaderValue.trim();
        if (!trimmedHeader.startsWith(SIGNATURE_PREFIX)) {
            return false;
        }
        String expected = sign(payload, secret);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                trimmedHeader.getBytes(StandardCharsets.UTF_8)
        );
    }

    static void validateSecret(String secret) {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("signingSecret 不能为空");
        }
        for (int i = 0; i < secret.length(); i++) {
            char ch = secret.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new IllegalArgumentException("signingSecret 严禁包含换行符或控制字符");
            }
        }
        if (secret.isBlank()) {
            throw new IllegalArgumentException("signingSecret 不能为纯空白字符串");
        }
    }

    private static boolean isValidSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return false;
        }
        for (int i = 0; i < secret.length(); i++) {
            char ch = secret.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static String toLowerHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int unsigned = bytes[i] & 0xFF;
            out[i * 2] = LOWER_HEX[unsigned >>> 4];
            out[i * 2 + 1] = LOWER_HEX[unsigned & 0x0F];
        }
        return new String(out);
    }
}
