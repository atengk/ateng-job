package io.github.atengk.job.core.model;

/**
 * 乐观锁更新既有 {@link ExclusionCalendar} 的请求值对象（未显式传入的字段保留原值）。
 *
 * @param tenantId        租户隔离域标识（缺省 {@link TenantScope#DEFAULT_ID}）
 * @param calendarKey     待更新日历业务键（必填）
 * @param expectedVersion 预期乐观锁版本号（必须 {@code >= 0}）
 * @param displayName     新展示名称，为空保留原值
 * @param description     新说明，为 {@code null} 保留原值，空白清空为 {@code null}
 * @param zoneId          新显式 IANA 时区 ID，为空保留原值
 * @param rules           新结构化排除规则对象，为空时尝试使用 {@code rulesJson} 或保留原值
 * @param rulesJson       新结构化排除规则 JSON 字符串，为空且 {@code rules} 为空时保留原值
 * @param updatedBy       操作人标识，可为空
 * @author Ateng
 * @since 2026-12-29
 */
public record UpdateExclusionCalendarRequest(
        String tenantId,
        String calendarKey,
        long expectedVersion,
        String displayName,
        String description,
        String zoneId,
        ExclusionCalendarRules rules,
        String rulesJson,
        String updatedBy
) {

    public UpdateExclusionCalendarRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        calendarKey = JobInputValidator.requireNonBlankWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        if (expectedVersion < 0L) {
            throw new io.github.atengk.job.core.exception.JobValidationException(
                    io.github.atengk.job.core.exception.JobValidationException.CODE_INVALID_ARGUMENT,
                    "expectedVersion 不能为负数");
        }
        if (displayName != null) {
            JobInputValidator.requireWithinLength(
                    displayName.trim(), "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        }
        if (description != null) {
            JobInputValidator.requireWithinLength(
                    description.trim(), "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        }
        if (zoneId != null) {
            JobInputValidator.requireWithinLength(
                    zoneId.trim(), "zoneId", JobInputValidator.MAX_ZONE_ID_LENGTH);
        }
        if (rulesJson != null) {
            JobInputValidator.requireWithinLength(
                    rulesJson.trim(), "rulesJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        }
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
    }

    public static Builder builder(String calendarKey, long expectedVersion) {
        return new Builder(calendarKey, expectedVersion);
    }

    public static final class Builder {
        private String tenantId = TenantScope.DEFAULT_ID;
        private final String calendarKey;
        private final long expectedVersion;
        private String displayName;
        private String description;
        private String zoneId;
        private ExclusionCalendarRules rules;
        private String rulesJson;
        private String updatedBy;

        private Builder(String calendarKey, long expectedVersion) {
            this.calendarKey = calendarKey;
            this.expectedVersion = expectedVersion;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder global() {
            this.tenantId = TenantScope.GLOBAL_ID;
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

        public Builder zoneId(String zoneId) {
            this.zoneId = zoneId;
            return this;
        }

        public Builder rules(ExclusionCalendarRules rules) {
            this.rules = rules;
            return this;
        }

        public Builder rulesJson(String rulesJson) {
            this.rulesJson = rulesJson;
            return this;
        }

        public Builder updatedBy(String updatedBy) {
            this.updatedBy = updatedBy;
            return this;
        }

        public UpdateExclusionCalendarRequest build() {
            return new UpdateExclusionCalendarRequest(
                    tenantId, calendarKey, expectedVersion, displayName, description, zoneId, rules, rulesJson, updatedBy);
        }
    }
}
