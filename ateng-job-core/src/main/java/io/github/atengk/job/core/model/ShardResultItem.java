package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.JobJsonCodec;

import java.lang.reflect.Type;
import java.util.Objects;

/**
 * {@code SHARD_REDUCE} 游标分页消费到的单个 {@code SHARD_TASK} 分片终态输出项。
 *
 * @param executionId   子分片执行实例 ID
 * @param shardIndex    0-based 分片序号
 * @param status        子分片当前状态（通常为终态）
 * @param resultSummary 子分片简短摘要，可为空
 * @param outputJson    子分片受控结构化 JSON 输出，可为空
 * @param errorCode     失败错误码，可为空
 * @param errorMessage  失败原因，可为空
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardResultItem(
        String executionId,
        int shardIndex,
        JobExecutionStatus status,
        String resultSummary,
        String outputJson,
        String errorCode,
        String errorMessage
) {

    public ShardResultItem {
        Objects.requireNonNull(executionId, "executionId 不能为空");
        Objects.requireNonNull(status, "status 不能为空");
        if (shardIndex < 0) {
            throw new IllegalArgumentException("shardIndex 不能为负数");
        }
    }

    /**
     * 判断当前分片是否成功完成。
     */
    public boolean succeeded() {
        return status == JobExecutionStatus.SUCCEEDED;
    }

    /**
     * 使用指定 {@link JobJsonCodec} 将 {@code outputJson} 反序列化为目标类型；{@code outputJson} 为空时返回 {@code null}。
     */
    public <T> T parseOutput(JobJsonCodec jsonCodec, Class<T> targetType) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        Objects.requireNonNull(targetType, "targetType 不能为空");
        if (outputJson == null || outputJson.isBlank()) {
            return null;
        }
        return jsonCodec.fromJson(outputJson, targetType);
    }

    /**
     * 使用指定 {@link JobJsonCodec} 将 {@code outputJson} 反序列化为保留泛型信息的目标类型。
     */
    @SuppressWarnings("unchecked")
    public <T> T parseOutput(JobJsonCodec jsonCodec, Type targetType) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        Objects.requireNonNull(targetType, "targetType 不能为空");
        if (outputJson == null || outputJson.isBlank()) {
            return null;
        }
        return (T) jsonCodec.fromJson(outputJson, targetType);
    }
}
