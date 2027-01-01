package io.github.atengk.job.server.token;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 独立服务端托管 {@code AccessToken} 高熵密钥生成与密码学摘要辅助工具（ADR-0014）。
 *
 * <p>签发格式固定为 {@code ajk_<43位Base64URL>}（256-bit 随机熵），便于 CI/Git 密钥扫描器防误提交；
 * 数据库仅持久化前 12 字符公开前缀与 64 位小写 SHA-256 十六进制哈希，严禁落盘明文。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class ServerAccessTokenCrypto {

    /**
     * 托管访问令牌固定可识别前缀。
     */
    public static final String TOKEN_MAGIC_PREFIX = "ajk_";

    /**
     * 数据库与界面展示的公开短前缀长度（如 {@code ajk_xxxxxxxx}）。
     */
    public static final int PUBLIC_PREFIX_LENGTH = 12;

    private static final int ENTROPY_BYTES = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    private ServerAccessTokenCrypto() {
    }

    /**
     * 生成一条全新 256-bit 高熵 {@code ajk_} 托管访问令牌明文。
     *
     * @return 明文令牌（仅在创建响应返回一次，严禁写入日志或数据库）
     */
    public static String generatePlainToken() {
        byte[] randomBytes = new byte[ENTROPY_BYTES];
        SECURE_RANDOM.nextBytes(randomBytes);
        return TOKEN_MAGIC_PREFIX + BASE64_URL.encodeToString(randomBytes);
    }

    /**
     * 提取用于列表脱敏展示的公开短前缀。
     *
     * @param plainToken 明文令牌
     * @return 最多 12 字符前缀
     */
    public static String extractPublicPrefix(String plainToken) {
        if (plainToken == null || plainToken.isEmpty()) {
            return "";
        }
        return plainToken.substring(0, Math.min(PUBLIC_PREFIX_LENGTH, plainToken.length()));
    }

    /**
     * 计算令牌 UTF-8 字节的 32 字节 SHA-256 摘要。
     *
     * @param raw 令牌明文
     * @return 32 字节定长摘要
     */
    public static byte[] sha256Bytes(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(raw.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺失标准 SHA-256 算法实现", ex);
        }
    }

    /**
     * 计算令牌的 64 位小写十六进制 SHA-256 摘要（用于 {@code uk_ateng_job_access_token_hash} 唯一检索）。
     *
     * @param raw 令牌明文
     * @return 64 字符小写十六进制摘要
     */
    public static String sha256Hex(String raw) {
        return HEX.formatHex(sha256Bytes(raw));
    }

    /**
     * 常量时间比对两段字节摘要，防御时序侧信道攻击。
     *
     * @param left  左摘要
     * @param right 右摘要
     * @return 相等返回 {@code true}
     */
    public static boolean constantTimeEquals(byte[] left, byte[] right) {
        return left != null && right != null && MessageDigest.isEqual(left, right);
    }
}
