package io.github.atengk.job.core.id;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 计算活跃态 {@code bizKey} 唯一键所需的长度定界 SHA-256 十六进制摘要。
 *
 * <p>对应 ADR-0008 单列可空 {@code active_biz_key_hash VARCHAR(64)} 唯一约束契约：
 * 当 {@code bizKey} 为空或全空白时返回 {@code null}，使全部 8 种关系库均允许多行无业务键任务共存；
 * 当 {@code bizKey} 非空时以 UTF-8 字节长度前缀定界拼接，避免不同字段间分隔符碰撞。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class BizKeyHasher {

    private static final HexFormat HEX = HexFormat.of();

    private BizKeyHasher() {
    }

    /**
     * 计算 {@code (tenantId, definitionKey, bizKey)} 的 SHA-256 小写十六进制摘要。
     *
     * @param tenantId      租户隔离域标识，不可为空
     * @param definitionKey 任务定义键，不可为空
     * @param bizKey        业务幂等键，可为空或空白
     * @return 64 位小写十六进制哈希；{@code bizKey} 为空或空白时返回 {@code null}
     */
    public static String hashOrNull(String tenantId, String definitionKey, String bizKey) {
        if (bizKey == null || bizKey.isBlank()) {
            return null;
        }
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(definitionKey, "definitionKey 不能为空");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateLengthPrefixed(digest, tenantId);
            updateLengthPrefixed(digest, definitionKey);
            updateLengthPrefixed(digest, bizKey);
            return HEX.formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺失标准 SHA-256 算法实现", e);
        }
    }

    private static void updateLengthPrefixed(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        int len = bytes.length;
        digest.update((byte) (len >>> 24));
        digest.update((byte) (len >>> 16));
        digest.update((byte) (len >>> 8));
        digest.update((byte) len);
        digest.update(bytes);
    }
}
