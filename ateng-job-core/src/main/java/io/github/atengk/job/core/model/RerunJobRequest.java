package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 基于既有 {@link JobExecution} 派生全新不可变重跑实例（{@link TriggerSource#RERUN}）的强类型请求。
 *
 * @param executionId 原执行实例 ID（非空）
 * @param params      可选覆盖入参；为空时严格沿用原执行实例 {@code paramsSnapshot}
 * @param scheduledAt 计划触发 UTC 毫秒时间戳，与 {@code delay} 互斥
 * @param delay       相对当前时钟的非负延迟时长，与 {@code scheduledAt} 互斥
 * @param bizKey      可选新业务幂等键（最长 255 字符）
 * @param triggeredBy 触发操作人标识（最长 128 字符）
 * @param traceParent 可选 W3C {@code traceparent} 上下文（最长 128 字符）
 * @author Ateng
 * @since 2026-12-28
 */
public record RerunJobRequest(
        String executionId,
        Object params,
        Long scheduledAt,
        Duration delay,
        String bizKey,
        String triggeredBy,
        String traceParent
) {

    public RerunJobRequest {
        executionId = JobInputValidator.requireNonBlankWithinLength(
                executionId, "executionId", JobInputValidator.MAX_ID_LENGTH);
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
     *
     * @param executionId 原执行实例 ID
     * @return 构建器实例
     */
    public static Builder builder(String executionId) {
        return new Builder(executionId);
    }

    /**
     * {@link RerunJobRequest} 流式构建器。
     */
    public static final class Builder {
        private final String executionId;
        private Object params;
        private Long scheduledAt;
        private Duration delay;
        private String bizKey;
        private String triggeredBy;
        private String traceParent;

        private Builder(String executionId) {
            this.executionId = executionId;
        }

        public Builder params(Object params) {
            this.params = params;
            return this;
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

        public RerunJobRequest build() {
            return new RerunJobRequest(
                    executionId, params, scheduledAt, delay, bizKey, triggeredBy, traceParent
            );
        }
    }
}
