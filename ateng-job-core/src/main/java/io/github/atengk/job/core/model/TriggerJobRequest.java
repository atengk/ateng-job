package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 手动触发一次 {@link JobDefinition} 并生成 {@link TriggerSource#MANUAL} 执行实例的强类型请求。
 *
 * @param tenantId       租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
 * @param definitionKey  目标定义键（非空，最长 128 字符）
 * @param params         可选覆盖入参（支持强类型 DTO、{@link RawJson} 或 JSON 字符串）
 * @param scheduledAt    计划触发 UTC 毫秒时间戳，与 {@code delay} 互斥
 * @param delay          相对当前时钟的非负延迟时长，与 {@code scheduledAt} 互斥
 * @param bizKey         可选业务幂等键（最长 255 字符）
 * @param triggeredBy    触发操作人标识（最长 128 字符）
 * @param conflictPolicy 活跃 {@code bizKey} 冲突策略，为空时默认 {@link BizKeyConflictPolicy#IGNORE_EXISTING}
 * @param traceParent    可选 W3C {@code traceparent} 上下文（最长 128 字符）
 * @author Ateng
 * @since 2026-12-28
 */
public record TriggerJobRequest(
        String tenantId,
        String definitionKey,
        Object params,
        Long scheduledAt,
        Duration delay,
        String bizKey,
        String triggeredBy,
        BizKeyConflictPolicy conflictPolicy,
        String traceParent
) {

    public TriggerJobRequest {
        definitionKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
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
        conflictPolicy = conflictPolicy == null ? BizKeyConflictPolicy.IGNORE_EXISTING : conflictPolicy;
    }

    /**
     * 创建流式构建器。
     *
     * @param definitionKey 目标定义键
     * @return 构建器实例
     */
    public static Builder builder(String definitionKey) {
        return new Builder(definitionKey);
    }

    /**
     * {@link TriggerJobRequest} 流式构建器。
     */
    public static final class Builder {
        private final String definitionKey;
        private String tenantId = TenantScope.DEFAULT_ID;
        private Object params;
        private Long scheduledAt;
        private Duration delay;
        private String bizKey;
        private String triggeredBy;
        private BizKeyConflictPolicy conflictPolicy = BizKeyConflictPolicy.IGNORE_EXISTING;
        private String traceParent;

        private Builder(String definitionKey) {
            this.definitionKey = definitionKey;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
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

        public Builder conflictPolicy(BizKeyConflictPolicy conflictPolicy) {
            this.conflictPolicy = conflictPolicy;
            return this;
        }

        public Builder traceParent(String traceParent) {
            this.traceParent = traceParent;
            return this;
        }

        public TriggerJobRequest build() {
            return new TriggerJobRequest(
                    tenantId, definitionKey, params, scheduledAt, delay,
                    bizKey, triggeredBy, conflictPolicy, traceParent
            );
        }
    }
}
