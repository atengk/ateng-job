package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExclusionCalendarRules;

/**
 * 控制面新建 {@code ExclusionCalendar} 请求体（{@code POST /calendars}）。
 *
 * @param calendarKey 排除日历业务键（同租户唯一，必填）
 * @param displayName 展示名称（缺省回退为 {@code calendarKey}）
 * @param description 业务说明，可为空
 * @param zoneId      显式 IANA 时区 ID（缺省 {@code UTC}）
 * @param rules       结构化排除规则对象（与 {@code rulesJson} 二选一，优先 {@code rules}）
 * @param rulesJson   结构化排除规则 JSON 字符串，可为空
 * @param global      是否归属平台级 {@code global} 公共域（为 {@code true} 时须具备 {@code ateng-job:tenant:admin}）
 * @author Ateng
 * @since 2026-12-29
 */
public record CreateCalendarRequest(
        String calendarKey,
        String displayName,
        String description,
        String zoneId,
        ExclusionCalendarRules rules,
        String rulesJson,
        Boolean global
) {
}
