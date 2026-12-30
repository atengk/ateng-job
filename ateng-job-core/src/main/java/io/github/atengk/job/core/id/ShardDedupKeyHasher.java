package io.github.atengk.job.core.id;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 计算 {@code DynamicSharding} 子执行（{@code SHARD_MAP} / {@code SHARD_TASK} / {@code SHARD_REDUCE}）
 * 幂等防重唯一键 {@code shard_dedup_key VARCHAR(64)} 的长度定界 SHA-256 工具类。
 *
 * <p>对应 V003 {@code uk_ateng_job_exec_shard_dedup} 唯一索引，确保同一父作业下：</p>
 * <ul>
 *   <li>{@code SHARD_MAP} 与 {@code SHARD_REDUCE} 各至多落盘 1 条；</li>
 *   <li>每个 {@code (parentExecutionId, shardIndex)} 仅落盘 1 条 {@code SHARD_TASK}，
 *       彻底免疫 {@code SHARD_MAP} 中途失败重跑或网络重试造成的重复分片。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class ShardDedupKeyHasher {

    private static final HexFormat HEX = HexFormat.of();

    private ShardDedupKeyHasher() {
    }

    /**
     * 计算父作业唯一 {@code SHARD_MAP} 阶段去重键。
     */
    public static String forMap(String parentExecutionId) {
        return hash(parentExecutionId, "SHARD_MAP", "");
    }

    /**
     * 计算父作业下指定 0-based 分片序号 {@code SHARD_TASK} 的去重键。
     */
    public static String forTask(String parentExecutionId, int shardIndex) {
        if (shardIndex < 0) {
            throw new IllegalArgumentException("shardIndex 不能为负数: " + shardIndex);
        }
        return hash(parentExecutionId, "SHARD_TASK", Integer.toString(shardIndex));
    }

    /**
     * 计算父作业唯一 {@code SHARD_REDUCE} 阶段去重键。
     */
    public static String forReduce(String parentExecutionId) {
        return hash(parentExecutionId, "SHARD_REDUCE", "");
    }

    private static String hash(String parentExecutionId, String kind, String qualifier) {
        Objects.requireNonNull(parentExecutionId, "parentExecutionId 不能为空");
        if (parentExecutionId.isBlank()) {
            throw new IllegalArgumentException("parentExecutionId 不能为空白");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateLengthPrefixed(digest, parentExecutionId);
            updateLengthPrefixed(digest, kind);
            updateLengthPrefixed(digest, qualifier);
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
