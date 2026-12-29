package io.github.atengk.job.transport.http.protocol;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * 纯 JDK 17 零第三方依赖的 {@code /internal/worker/*} 机器鉴权 HMAC-SHA256 签发与验签工具。
 *
 * <p>规范签名串（Canonical Request）按固定 6 行拼接，严格绑定 HTTP 方法、请求路径、UTC 毫秒时间戳、
 * 随机 Nonce、工作组标识与原始网络请求体 SHA-256 十六进制摘要，确保客户端与服务端双端零漂移；
 * 签名与静态令牌校验均采用 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对以防御时序攻击。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerHmacSigner {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String SHA256_ALGORITHM = "SHA-256";
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private WorkerHmacSigner() {
    }

    /**
     * 计算原始请求体字节数组的 SHA-256 小写十六进制摘要。
     *
     * @param body 原始网络请求体字节（为 {@code null} 时视为空数组）
     * @return 64 位小写十六进制 SHA-256 摘要
     */
    public static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance(SHA256_ALGORITHM);
            byte[] hash = digest.digest(body == null ? new byte[0] : body);
            return toLowerHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前 JVM 缺少标准 SHA-256 算法实现", ex);
        }
    }

    /**
     * 按固定 6 行规范拼接待签名字符串，杜绝不同字段拼接歧义。
     *
     * @param method        HTTP 方法（统一归一化为大写）
     * @param path          请求路径（如 {@code /internal/worker/claim}）
     * @param timestampMs   UTC 纪元毫秒时间戳
     * @param nonce         防重放随机 Nonce
     * @param workerGroup   签名绑定的 {@code WorkerGroup}
     * @param bodySha256Hex 原始请求体 SHA-256 小写十六进制摘要
     * @return 规范化待签名文本
     */
    public static String canonicalRequest(String method,
                                          String path,
                                          long timestampMs,
                                          String nonce,
                                          String workerGroup,
                                          String bodySha256Hex) {
        String normalizedMethod = requireNonBlank(method, "method").toUpperCase(Locale.ROOT);
        String normalizedPath = requireNonBlank(path, "path");
        String normalizedNonce = requireNonBlank(nonce, "nonce");
        String normalizedGroup = requireNonBlank(workerGroup, "workerGroup");
        String normalizedHash = requireNonBlank(bodySha256Hex, "bodySha256Hex").toLowerCase(Locale.ROOT);
        return normalizedMethod + "\n"
                + normalizedPath + "\n"
                + timestampMs + "\n"
                + normalizedNonce + "\n"
                + normalizedGroup + "\n"
                + normalizedHash;
    }

    /**
     * 使用指定密钥对完整机器请求生成 64 位小写十六进制 HMAC-SHA256 签名。
     *
     * @param secret      HMAC 密钥（不可为空白）
     * @param method      HTTP 方法
     * @param path        请求路径
     * @param timestampMs UTC 纪元毫秒时间戳
     * @param nonce       防重放随机 Nonce
     * @param workerGroup 绑定工作组
     * @param rawBody     网络层实际传输的原始请求体字节（含 gzip 压缩态）
     * @return 64 位小写十六进制签名
     */
    public static String sign(String secret,
                              String method,
                              String path,
                              long timestampMs,
                              String nonce,
                              String workerGroup,
                              byte[] rawBody) {
        String validSecret = requireNonBlank(secret, "secret");
        String canonical = canonicalRequest(method, path, timestampMs, nonce, workerGroup, sha256Hex(rawBody));
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(validSecret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            byte[] signatureBytes = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return toLowerHex(signatureBytes);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("计算 HMAC-SHA256 签名失败", ex);
        }
    }

    /**
     * 以常量时间校验客户端提供的 HMAC-SHA256 签名是否与预期匹配。
     *
     * @param secret            预期密钥
     * @param method            HTTP 方法
     * @param path              请求路径
     * @param timestampMs       请求头时间戳
     * @param nonce             请求头 Nonce
     * @param workerGroup       请求头工作组
     * @param rawBody           网络层原始请求体字节
     * @param providedSignature 请求头携带的十六进制签名
     * @return 签名完全一致返回 {@code true}
     */
    public static boolean verify(String secret,
                                 String method,
                                 String path,
                                 long timestampMs,
                                 String nonce,
                                 String workerGroup,
                                 byte[] rawBody,
                                 String providedSignature) {
        if (secret == null || secret.isBlank() || providedSignature == null || providedSignature.isBlank()) {
            return false;
        }
        String expected = sign(secret, method, path, timestampMs, nonce, workerGroup, rawBody);
        return constantTimeEquals(expected, providedSignature.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 常量时间 UTF-8 字符串比对，用于防御静态令牌与 HMAC 签名比对时的时序侧信道攻击。
     *
     * @param expected 预期值
     * @param actual   实际值
     * @return 非空且字节完全一致返回 {@code true}
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 不能为空白");
        }
        return value.trim();
    }

    private static String toLowerHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int unsigned = bytes[i] & 0xFF;
            out[i * 2] = HEX_DIGITS[unsigned >>> 4];
            out[i * 2 + 1] = HEX_DIGITS[unsigned & 0x0F];
        }
        return new String(out);
    }
}
