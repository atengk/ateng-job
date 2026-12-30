package io.github.atengk.job.core.model;

import java.time.ZoneId;
import java.util.Objects;

/**
 * 基于乐观锁（{@code expectedVersion}）增量更新既有 {@link WorkflowDefinition} 的请求载体。
 *
 * <p>除 {@code workflowKey} 与 {@code expectedVersion} 外，其余字段传 {@code null} 表示保留原值；
 * {@code calendarKey} 传空字符串 {@code ""} 表示显式解绑当前排除日历。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record UpdateWorkflowDefinitionRequest(
        String tenantId,
        String workflowKey,
        long expectedVersion,
        String displayName,
        String description,
        WorkflowDag dag,
        String dagJson,
        TriggerType triggerType,
        String triggerConfig,
        String defaultInput,
        OverlappingPolicy overlappingPolicy,
        MisfirePolicy misfirePolicy,
        Long misfireThresholdMs,
        WorkflowFailurePolicy failurePolicy,
        Integer maxConcurrency,
        Integer maxQueueSize,
        Boolean enabled,
        Integer alertFailureThreshold,
        Long alertCooldownMs,
        String calendarKey,
        String updatedBy,
        String reason
) {

    public UpdateWorkflowDefinitionRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        workflowKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
        if (displayName != null) {
            JobInputValidator.requireWithinLength(displayName.trim(), "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        }
        if (description != null) {
            JobInputValidator.requireWithinLength(description.trim(), "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        }
        if (calendarKey != null) {
            JobInputValidator.requireWithinLength(calendarKey.trim(), "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        }
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        reason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
    }

    /**
     * 创建流式更新构建器。
     */
    public static Builder builder(String workflowKey, long expectedVersion) {
        return new Builder(workflowKey, expectedVersion);
    }

    public static final class Builder {
        private String tenantId = TenantScope.DEFAULT_ID;
        private final String workflowKey;
        private final long expectedVersion;
        private String displayName;
        private String description;
        private WorkflowDag dag;
        private String dagJson;
        private TriggerType triggerType;
        private String triggerConfig;
        private String defaultInput;
        private OverlappingPolicy overlappingPolicy;
        private MisfirePolicy misfirePolicy;
        private Long misfireThresholdMs;
        private WorkflowFailurePolicy failurePolicy;
        private Integer maxConcurrency;
        private Integer maxQueueSize;
        private Boolean enabled;
        private Integer alertFailureThreshold;
        private Long alertCooldownMs;
        private String calendarKey;
        private String updatedBy;
        private String reason;

        private Builder(String workflowKey, long expectedVersion) {
            this.workflowKey = workflowKey;
            this.expectedVersion = expectedVersion;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder dag(WorkflowDag dag) {
            this.dag = dag;
            return this;
        }

        public Builder dagJson(String dagJson) {
            this.dagJson = dagJson;
            return this;
        }

        public Builder triggerType(TriggerType triggerType) {
            this.triggerType = triggerType;
            return this;
        }

        public Builder triggerConfig(String triggerConfig) {
            this.triggerConfig = triggerConfig;
            return this;
        }

        public Builder cron(String expression, ZoneId zoneId) {
            Objects.requireNonNull(expression, "cron 表达式不能为空");
            String zone = zoneId == null ? "UTC" : zoneId.getId();
            this.triggerType = TriggerType.CRON;
            this.triggerConfig = "{\"cron\":\"" + escapeJson(expression.trim())
                    + "\",\"zoneId\":\"" + escapeJson(zone) + "\"}";
            return this;
        }

        public Builder manual() {
            this.triggerType = TriggerType.MANUAL;
            this.triggerConfig = "{}";
            return this;
        }

        public Builder defaultInput(String defaultInput) {
            this.defaultInput = defaultInput;
            return this;
        }

        public Builder overlappingPolicy(OverlappingPolicy overlappingPolicy) {
            this.overlappingPolicy = overlappingPolicy;
            return this;
        }

        public Builder misfirePolicy(MisfirePolicy misfirePolicy) {
            this.misfirePolicy = misfirePolicy;
            return this;
        }

        public Builder misfireThresholdMs(Long misfireThresholdMs) {
            this.misfireThresholdMs = misfireThresholdMs;
            return this;
        }

        public Builder failurePolicy(WorkflowFailurePolicy failurePolicy) {
            this.failurePolicy = failurePolicy;
            return this;
        }

        public Builder maxConcurrency(Integer maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        public Builder maxQueueSize(Integer maxQueueSize) {
            this.maxQueueSize = maxQueueSize;
            return this;
        }

        public Builder enabled(Boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder alertFailureThreshold(Integer alertFailureThreshold) {
            this.alertFailureThreshold = alertFailureThreshold;
            return this;
        }

        public Builder alertCooldownMs(Long alertCooldownMs) {
            this.alertCooldownMs = alertCooldownMs;
            return this;
        }

        public Builder calendarKey(String calendarKey) {
            this.calendarKey = calendarKey;
            return this;
        }

        public Builder updatedBy(String updatedBy) {
            this.updatedBy = updatedBy;
            return this;
        }

        public Builder reason(String reason) {
            this.reason = reason;
            return this;
        }

        public UpdateWorkflowDefinitionRequest build() {
            return new UpdateWorkflowDefinitionRequest(
                    tenantId, workflowKey, expectedVersion, displayName, description, dag, dagJson,
                    triggerType, triggerConfig, defaultInput,
                    overlappingPolicy, misfirePolicy, misfireThresholdMs, failurePolicy,
                    maxConcurrency, maxQueueSize, enabled,
                    alertFailureThreshold, alertCooldownMs, calendarKey, updatedBy, reason);
        }

        private static String escapeJson(String raw) {
            return raw.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }
}
