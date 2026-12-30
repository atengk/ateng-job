package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 面向已终态（{@code FAILED} / {@code CANCELLED}）动态切片父汇总实例（{@code SHARD_PARENT}）
 * 的不可变「续跑失败分片」请求。
 *
 * <p>严格遵守终态不可变契约：派生 1 条全新 {@code SHARD_PARENT}（记录 {@code resumedFromExecutionId}），
 * 跳过 {@code SHARD_MAP}，继承原父实例全部已 {@code SUCCEEDED} 分片的 {@code output_json} 快照，
 * 仅对原非成功分片派发新 {@code SHARD_TASK}，全部收敛后自动按原拆片元数据决定是否派发 {@code SHARD_REDUCE}。</p>
 *
 * @param parentExecutionId 原终态动态切片父汇总执行实例 ID（非空）
 * @param scheduledAt       计划触发 UTC 毫秒时间戳，与 {@code delay} 互斥
 * @param delay             相对当前时钟的非负延迟时长，与 {@code scheduledAt} 互斥
 * @param bizKey            可选新父执行实例业务幂等键（最长 255 字符）
 * @param triggeredBy       触发操作人标识（最长 128 字符）
 * @param traceParent       可选 W3C {@code traceparent} 上下文（最长 128 字符）
 * @author Ateng
 * @since 2026-12-30
 */
public record ResumeShardingRequest(
        String parentExecutionId,
        Long scheduledAt,
        Duration delay,
        String bizKey,
        String triggeredBy,
        String traceParent
) {

    public ResumeShardingRequest {
        parentExecutionId = JobInputValidator.requireNonBlankWithinLength(
                parentExecutionId, "parentExecutionId", JobInputValidator.MAX_ID_LENGTH);
        if (scheduledAt != null && delay != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "delay 与 scheduledAt 不能同时指定"
            );
        }
        if (delay != null && delay.isNegative()) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "delay 不能为负数"
            );
        }
        bizKey = JobInputValidator.validateOptionalWithinLength(
                bizKey, "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);
        triggeredBy = JobInputValidator.validateOptionalWithinLength(
                triggeredBy, "triggeredBy", JobInputValidator.MAX_ACTOR_LENGTH);
        traceParent = JobInputValidator.validateOptionalWithinLength(
                traceParent, "traceParent", JobInputValidator.MAX_TRACE_PARENT_LENGTH);
    }

    /**
     * 创建流式构建器。
     */
    public static Builder builder(String parentExecutionId) {
        return new Builder(parentExecutionId);
    }

    /**
     * {@link ResumeShardingRequest} 流式构建器。
     */
    public static final class Builder {
        private final String parentExecutionId;
        private Long scheduledAt;
        private Duration delay;
        private String bizKey;
        private String triggeredBy;
        private String traceParent;

        private Builder(String parentExecutionId) {
            this.parentExecutionId = parentExecutionId;
        }

        public Builder scheduledAt(long scheduledAtMs) {
            this.scheduledAt = scheduledAtMs;
            return this;
        }

        public Builder scheduledAt(Instant scheduledAtInstant) {
            this.scheduledAt = Objects.requireNonNull(scheduledAtInstant, "scheduledAt 不能为空").toEpochMilli();
            return this;
        }

        public Builder delay(Duration delay) {
            this.delay = delay;
            return this;
        }

        public Builder delayMs(long delayMs) {
            this.delay = Duration.ofMillis(delayMs);
            return this;
        }

        public Builder bizKey(String bizKey) {
            this.bizKey = bizKey;
            return this;
        }

        public Builder triggeredBy(String triggeredBy) {
            this.triggeredBy = triggeredBy;
            return this;
        }

        public Builder traceParent(String traceParent) {
            this.traceParent = traceParent;
            return this;
        }

        public ResumeShardingRequest build() {
            return new ResumeShardingRequest(
                    parentExecutionId, scheduledAt, delay, bizKey, triggeredBy, traceParent);
        }
    }
}
