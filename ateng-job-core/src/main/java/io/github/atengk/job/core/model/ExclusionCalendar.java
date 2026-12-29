package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * 持久化 {@code ExclusionCalendar}（业务排除日历）实体，精确映射 {@code ateng_job_calendar} 表。
 *
 * <p>归属遵循 {@link TenantScope}：平台可在 {@link TenantScope#GLOBAL_ID} 域维护公共节假日日历供所有租户引用，
 * 各租户可维护自有日历；解析 {@code JobDefinition.calendarKey} 时同键租户域优先于 {@code global} 域。</p>
 *
 * @param id          主键 UUIDv7
 * @param tenantId    租户隔离域标识（含 {@code default} 与 {@code global}）
 * @param calendarKey 排除日历业务键（同租户唯一，最长 128 字符）
 * @param displayName 展示名称（最长 255 字符）
 * @param description 业务说明，可为空（最长 1024 字符）
 * @param zoneId      显式 IANA 时区 ID（如 {@code Asia/Shanghai}、{@code UTC}）
 * @param rulesJson   归一化后的 {@link ExclusionCalendarRules} 结构化 JSON 文本
 * @param updatedBy   最近修改操作人标识，可为空
 * @param version     乐观锁版本号
 * @param createdAt   创建 UTC 毫秒时间戳
 * @param updatedAt   更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-29
 */
public record ExclusionCalendar(
        String id,
        String tenantId,
        String calendarKey,
        String displayName,
        String description,
        String zoneId,
        String rulesJson,
        String updatedBy,
        long version,
        long createdAt,
        long updatedAt
) {

    public ExclusionCalendar {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(calendarKey, "calendarKey 不能为空");
        Objects.requireNonNull(displayName, "displayName 不能为空");
        Objects.requireNonNull(zoneId, "zoneId 不能为空");
        Objects.requireNonNull(rulesJson, "rulesJson 不能为空");
    }

    /**
     * 判断当前日历是否属于平台级 {@code global} 公共域。
     */
    public boolean isGlobal() {
        return TenantScope.GLOBAL_ID.equals(tenantId);
    }
}
