package io.github.atengk.job.core.model;

import io.github.atengk.job.core.exception.JobValidationException;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 面向 {@link io.github.atengk.job.core.client.WorkflowClient#triggerWorkflow} 的触发 {@link WorkflowRun} 请求参数。
 *
 * <p>支持立即触发、绝对时间/相对延迟触发、活跃 {@code bizKey} 幂等去重与全局入参覆写；
 * 未显式指定 {@code input} 时继承 {@link WorkflowDefinition#defaultInput()}。</p>
 *
 * @param tenantId       租户隔离域标识，缺省 {@link TenantScope#DEFAULT_ID}
 * @param workflowKey    目标 {@link WorkflowDefinition} 键（非空）
 * @param input          可选本次运行全局入参（支持 POJO/Map/List 或 {@link RawJson}；为空继承定义默认入参）
 * @param scheduledAt    可选计划触发 UTC 毫秒时间戳，与 {@code delay} 互斥
 * @param delay          可选相对当前时钟的非负延迟时长，与 {@code scheduledAt} 互斥
 * @param bizKey         可选活跃态业务幂等键（最长 255 字符）
 * @param conflictPolicy 活跃 {@code bizKey} 冲突策略，缺省 {@link BizKeyConflictPolicy#IGNORE_EXISTING}
 * @param triggerSource  触发来源，缺省 {@link TriggerSource#MANUAL}
 * @param triggeredBy    可选触发操作人标识（最长 128 字符）
 * @author Ateng
 * @since 2026-12-30
 */
public record TriggerWorkflowRequest(
        String tenantId,
        String workflowKey,
        Object input,
        Long scheduledAt,
        Duration delay,
        String bizKey,
        BizKeyConflictPolicy conflictPolicy,
        TriggerSource triggerSource,
        String triggeredBy
) {

    public TriggerWorkflowRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        workflowKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
        if (scheduledAt != null && delay != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "scheduledAt 与 delay 不能同时指定"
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
        conflictPolicy = conflictPolicy != null ? conflictPolicy : BizKeyConflictPolicy.IGNORE_EXISTING;
        triggerSource = triggerSource != null ? triggerSource : TriggerSource.MANUAL;
        triggeredBy = JobInputValidator.validateOptionalWithinLength(
                triggeredBy, "triggeredBy", JobInputValidator.MAX_ACTOR_LENGTH);
    }

    /**
     * 创建流式构建器（默认归属 {@code default} 租户）。
     */
    public static Builder builder(String workflowKey) {
        return new Builder(workflowKey);
    }

    /**
     * {@link TriggerWorkflowRequest} 流式构建器。
     */
    public static final class Builder {
        private String tenantId = TenantScope.DEFAULT_ID;
        private final String workflowKey;
        private Object input;
        private Long scheduledAt;
        private Duration delay;
        private String bizKey;
        private BizKeyConflictPolicy conflictPolicy = BizKeyConflictPolicy.IGNORE_EXISTING;
        private TriggerSource triggerSource = TriggerSource.MANUAL;
        private String triggeredBy;

        private Builder(String workflowKey) {
            this.workflowKey = workflowKey;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder input(Object input) {
            this.input = input;
            return this;
        }

        public Builder inputJson(String rawJson) {
            this.input = rawJson == null ? null : new RawJson(rawJson);
            return this;
        }

        public Builder scheduledAt(long scheduledAtMs) {
            this.scheduledAt = scheduledAtMs;
            return this;
        }

        public Builder scheduledAt(Instant instant) {
            this.scheduledAt = Objects.requireNonNull(instant, "scheduledAt 不能为空").toEpochMilli();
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

        public Builder conflictPolicy(BizKeyConflictPolicy conflictPolicy) {
            this.conflictPolicy = conflictPolicy;
            return this;
        }

        public Builder triggerSource(TriggerSource triggerSource) {
            this.triggerSource = triggerSource;
            return this;
        }

        public Builder triggeredBy(String triggeredBy) {
            this.triggeredBy = triggeredBy;
            return this;
        }

        public TriggerWorkflowRequest build() {
            return new TriggerWorkflowRequest(
                    tenantId, workflowKey, input, scheduledAt, delay, bizKey,
                    conflictPolicy, triggerSource, triggeredBy
            );
        }
    }
}
