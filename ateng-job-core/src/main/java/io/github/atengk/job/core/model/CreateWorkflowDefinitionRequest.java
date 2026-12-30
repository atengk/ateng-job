package io.github.atengk.job.core.model;

import java.time.ZoneId;
import java.util.Objects;

/**
 * 动态新建或幂等保存受管 {@link WorkflowDefinition} 的请求载体。
 *
 * <p>支持直接传入强类型 {@link WorkflowDag} 或原始 {@code dagJson}（二者至少指定其一，均传入时优先以 {@code dag} 为准）；
 * 触发类型限定为 {@link TriggerType#CRON} 与 {@link TriggerType#MANUAL}（缺省 {@code MANUAL}）。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record CreateWorkflowDefinitionRequest(
        String tenantId,
        String workflowKey,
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
        DefinitionSource source,
        String updatedBy,
        String reason
) {

    public CreateWorkflowDefinitionRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        workflowKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
        displayName = JobInputValidator.defaultOrWithinLength(
                displayName, workflowKey, "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        description = JobInputValidator.validateOptionalWithinLength(
                description, "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        calendarKey = JobInputValidator.validateOptionalWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        reason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
        triggerType = triggerType != null ? triggerType : TriggerType.MANUAL;
        source = source != null ? source : DefinitionSource.API;
    }

    /**
     * 创建流式构建器。
     */
    public static Builder builder(String workflowKey) {
        return new Builder(workflowKey);
    }

    public static final class Builder {
        private String tenantId = TenantScope.DEFAULT_ID;
        private final String workflowKey;
        private String displayName;
        private String description;
        private WorkflowDag dag;
        private String dagJson;
        private TriggerType triggerType = TriggerType.MANUAL;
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
        private DefinitionSource source = DefinitionSource.API;
        private String updatedBy;
        private String reason;

        private Builder(String workflowKey) {
            this.workflowKey = workflowKey;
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

        /**
         * 配置 6 位 Cron 触发计划（默认时区 UTC）。
         */
        public Builder cron(String expression) {
            return cron(expression, ZoneId.of("UTC"));
        }

        /**
         * 配置 6 位 Cron 触发计划与 IANA 时区。
         */
        public Builder cron(String expression, ZoneId zoneId) {
            Objects.requireNonNull(expression, "cron 表达式不能为空");
            String zone = zoneId == null ? "UTC" : zoneId.getId();
            this.triggerType = TriggerType.CRON;
            this.triggerConfig = "{\"cron\":\"" + escapeJson(expression.trim())
                    + "\",\"zoneId\":\"" + escapeJson(zone) + "\"}";
            return this;
        }

        /**
         * 配置纯手动触发模式。
         */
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

        public Builder source(DefinitionSource source) {
            this.source = source;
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

        public CreateWorkflowDefinitionRequest build() {
            return new CreateWorkflowDefinitionRequest(
                    tenantId, workflowKey, displayName, description, dag, dagJson,
                    triggerType, triggerConfig, defaultInput,
                    overlappingPolicy, misfirePolicy, misfireThresholdMs, failurePolicy,
                    maxConcurrency, maxQueueSize, enabled,
                    alertFailureThreshold, alertCooldownMs, calendarKey, source, updatedBy, reason);
        }

        private static String escapeJson(String raw) {
            return raw.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }
}
