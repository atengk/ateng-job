package io.github.atengk.job.core.model;

/**
 * 新建或幂等保存 {@link ExclusionCalendar} 的请求值对象。
 *
 * <p>构造期严格校验所有物理列宽（{@code tenant_id<=64}、{@code calendar_key<=128}、
 * {@code display_name<=255}、{@code description<=1024}、{@code zone_id<=64}），
 * 规则字段支持直接传结构化 {@link ExclusionCalendarRules} 或原始 {@code rulesJson}。</p>
 *
 * @param tenantId    租户隔离域标识（缺省 {@link TenantScope#DEFAULT_ID}，公共日历传 {@link TenantScope#GLOBAL_ID}）
 * @param calendarKey 排除日历业务键（同租户唯一，必填）
 * @param displayName 展示名称（缺省回退为 {@code calendarKey}）
 * @param description 业务说明，可为空
 * @param zoneId      显式 IANA 时区 ID（缺省 {@code UTC}）
 * @param rules       结构化排除规则对象，可为空（与 {@code rulesJson} 二选一，优先 {@code rules}）
 * @param rulesJson   结构化排除规则 JSON 字符串，可为空
 * @param updatedBy   操作人标识，可为空
 * @author Ateng
 * @since 2026-12-29
 */
public record CreateExclusionCalendarRequest(
        String tenantId,
        String calendarKey,
        String displayName,
        String description,
        String zoneId,
        ExclusionCalendarRules rules,
        String rulesJson,
        String updatedBy
) {

    public CreateExclusionCalendarRequest {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        calendarKey = JobInputValidator.requireNonBlankWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        displayName = JobInputValidator.validateOptionalWithinLength(
                displayName, "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        description = JobInputValidator.validateOptionalWithinLength(
                description, "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        zoneId = JobInputValidator.defaultOrWithinLength(
                zoneId, "UTC", "zoneId", JobInputValidator.MAX_ZONE_ID_LENGTH);
        rulesJson = JobInputValidator.validateOptionalWithinLength(
                rulesJson, "rulesJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        updatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
    }

    public static Builder builder(String calendarKey) {
        return new Builder(calendarKey);
    }

    public static final class Builder {
        private String tenantId = TenantScope.DEFAULT_ID;
        private final String calendarKey;
        private String displayName;
        private String description;
        private String zoneId = "UTC";
        private ExclusionCalendarRules rules;
        private String rulesJson;
        private String updatedBy;

        private Builder(String calendarKey) {
            this.calendarKey = calendarKey;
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

        public CreateExclusionCalendarRequest build() {
            return new CreateExclusionCalendarRequest(
                    tenantId, calendarKey, displayName, description, zoneId, rules, rulesJson, updatedBy);
        }
    }
}
