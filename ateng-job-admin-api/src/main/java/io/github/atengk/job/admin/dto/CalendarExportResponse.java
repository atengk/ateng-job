package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExclusionCalendarRules;

import java.util.List;

/**
 * 排除日历批量导出标准 JSON 载体（{@code GET /calendars/export}），其 {@code calendars} 清单可直接回传导入。
 *
 * @param formatVersion 导入导出格式版本（当前固定 {@code 1.0}）
 * @param exportedAt    导出时刻 UTC 毫秒时间戳
 * @param tenantId      当前导出请求的租户域
 * @param calendars     可移植排除日历条目列表
 * @author Ateng
 * @since 2026-12-29
 */
public record CalendarExportResponse(
        String formatVersion,
        long exportedAt,
        String tenantId,
        List<CalendarBundleItem> calendars
) {

    public static final String FORMAT_VERSION = "1.0";

    public CalendarExportResponse {
        calendars = calendars == null ? List.of() : List.copyOf(calendars);
    }

    /**
     * 跨环境 / 跨租户可移植的单条排除日历导入导出项。
     *
     * @param calendarKey 排除日历业务键
     * @param displayName 展示名称
     * @param description 业务说明，可为空
     * @param zoneId      显式 IANA 时区 ID
     * @param rules       结构化排除规则对象
     */
    public record CalendarBundleItem(
            String calendarKey,
            String displayName,
            String description,
            String zoneId,
            ExclusionCalendarRules rules
    ) {
    }
}
