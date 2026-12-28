package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 向 {@code JobClient} 提交一次 {@code JobExecution} 的入队请求。
 *
 * @param tenantId       租户隔离域标识，为空时默认 {@link TenantScope#DEFAULT_ID}
 * @param definitionKey  目标 {@code JobDefinition} 键
 * @param params         任务入参对象，可为空（由 {@code JobJsonCodec} 序列化为快照）
 * @param scheduledAt    计划触发 UTC 毫秒时间戳，与 {@code delay} 互斥；两者皆空时取当前注入 {@code Clock} 时刻
 * @param delay          相对当前注入 {@code Clock} 的非负延迟时长，与 {@code scheduledAt} 互斥
 * @param bizKey         可选业务幂等键，为空或全空白时不施加活跃唯一约束
 * @param triggeredBy    触发操作人标识，可为空
 * @param triggerSource  触发来源，为空时默认 {@link TriggerSource#MANUAL}
 * @param conflictPolicy 活跃态 {@code bizKey} 冲突策略，为空时默认 {@link BizKeyConflictPolicy#IGNORE_EXISTING}
 * @param traceParent    可选 W3C {@code traceparent} 链路上下文，为空时由 {@code TraceContextProvider} 自动提取
 * @author Ateng
 * @since 2026-12-27
 */
public record EnqueueRequest(
        String tenantId,
        String definitionKey,
        Object params,
        Long scheduledAt,
        Duration delay,
        String bizKey,
        String triggeredBy,
        TriggerSource triggerSource,
        BizKeyConflictPolicy conflictPolicy,
        String traceParent
) {

    public EnqueueRequest {
        definitionKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        if (scheduledAt != null && delay != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "EnqueueRequest 的 scheduledAt 与 delay 不能同时指定");
        }
        if (delay != null && delay.isNegative()) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "EnqueueRequest.delay 不能为负数");
        }
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        bizKey = JobInputValidator.validateOptionalWithinLength(
                bizKey, "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);
        triggeredBy = JobInputValidator.validateOptionalWithinLength(
                triggeredBy, "triggeredBy", JobInputValidator.MAX_ACTOR_LENGTH);
        traceParent = JobInputValidator.validateOptionalWithinLength(
                traceParent, "traceParent", JobInputValidator.MAX_TRACE_PARENT_LENGTH);
        triggerSource = triggerSource == null ? TriggerSource.MANUAL : triggerSource;
        conflictPolicy = conflictPolicy == null ? BizKeyConflictPolicy.IGNORE_EXISTING : conflictPolicy;
    }

    /**
     * 兼容历史 9 参构造器（无显式 {@code traceParent}）。
     */
    public EnqueueRequest(String tenantId,
                          String definitionKey,
                          Object params,
                          Long scheduledAt,
                          Duration delay,
                          String bizKey,
                          String triggeredBy,
                          TriggerSource triggerSource,
                          BizKeyConflictPolicy conflictPolicy) {
        this(tenantId, definitionKey, params, scheduledAt, delay, bizKey, triggeredBy,
                triggerSource, conflictPolicy, null);
    }

    /**
     * 兼容历史 7 参构造器（无相对延迟，默认 {@link BizKeyConflictPolicy#IGNORE_EXISTING}）。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 目标定义键
     * @param params        任务入参对象，可为空
     * @param scheduledAt   计划触发 UTC 毫秒时间戳，可为空
     * @param bizKey        可选业务幂等键，可为空
     * @param triggeredBy   触发操作人标识，可为空
     * @param triggerSource 触发来源，可为空
     */
    public EnqueueRequest(String tenantId,
                          String definitionKey,
                          Object params,
                          Long scheduledAt,
                          String bizKey,
                          String triggeredBy,
                          TriggerSource triggerSource) {
        this(tenantId, definitionKey, params, scheduledAt, null, bizKey, triggeredBy,
                triggerSource, BizKeyConflictPolicy.IGNORE_EXISTING);
    }

    /**
     * 构造立即执行的缺省租户入队请求。
     *
     * @param definitionKey 目标定义键
     * @param params        任务入参对象，可为空
     * @return 立即就绪的入队请求
     */
    public static EnqueueRequest immediate(String definitionKey, Object params) {
        return new EnqueueRequest(TenantScope.DEFAULT_ID, definitionKey, params, null, null, null,
                null, TriggerSource.MANUAL, BizKeyConflictPolicy.IGNORE_EXISTING);
    }

    /**
     * 构造来源为 {@link TriggerSource#ONE_SHOT} 的一次性任务入队请求。
     *
     * @param definitionKey 目标定义键
     * @param params        任务入参对象，可为空
     * @return 一次性入队请求
     */
    public static EnqueueRequest oneShot(String definitionKey, Object params) {
        return builder(definitionKey)
                .params(params)
                .triggerSource(TriggerSource.ONE_SHOT)
                .build();
    }

    /**
     * 创建流式构建器，默认触发来源为 {@link TriggerSource#ONE_SHOT}。
     *
     * @param definitionKey 目标定义键
     * @return 入队请求构建器
     */
    public static Builder builder(String definitionKey) {
        return new Builder(definitionKey);
    }

    /**
     * {@link EnqueueRequest} 流式构建器。
     */
    public static final class Builder {
        private final String definitionKey;
        private String tenantId = TenantScope.DEFAULT_ID;
        private Object params;
        private Long scheduledAt;
        private Duration delay;
        private String bizKey;
        private String triggeredBy;
        private TriggerSource triggerSource = TriggerSource.ONE_SHOT;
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

        public Builder bizKey(String bizKey) {
            this.bizKey = bizKey;
            return this;
        }

        public Builder triggeredBy(String triggeredBy) {
            this.triggeredBy = triggeredBy;
            return this;
        }

        public Builder triggerSource(TriggerSource triggerSource) {
            this.triggerSource = triggerSource;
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

        public EnqueueRequest build() {
            return new EnqueueRequest(tenantId, definitionKey, params, scheduledAt, delay,
                    bizKey, triggeredBy, triggerSource, conflictPolicy, traceParent);
        }
    }
}
