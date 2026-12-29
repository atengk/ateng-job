package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@code ExclusionCalendar} 结构化 JSON 排除规则值对象（零脚本，支持 4 类可组合规则）。
 *
 * <p>各字段均采用标准 ISO 字符串表达，确保纯 JDK {@code DefaultJobJsonCodec} 与宿主 Jackson
 * 均可无损往返序列化；具体格式与逻辑合法性由 {@code ExclusionCalendarEvaluator} 统一编译校验。</p>
 *
 * @param excludedDates        固定排除日期清单（ISO {@code YYYY-MM-DD}，按日历 {@code zoneId} 判定全天）
 * @param excludedRanges       精确起止排除区间清单（半开区间 {@code [start, end)}，支持 ISO 本地或带偏移日期时间）
 * @param excludedDaysOfWeek   每周排除星期清单（ISO 英文名称如 {@code SATURDAY}/{@code SUNDAY} 或 3 字母简写）
 * @param excludedDailyWindows 每日排除时段清单（半开区间 {@code [start, end)}，支持跨午夜如 {@code 22:00:00~06:00:00}）
 * @author Ateng
 * @since 2026-12-29
 */
public record ExclusionCalendarRules(
        List<String> excludedDates,
        List<DateTimeRange> excludedRanges,
        List<String> excludedDaysOfWeek,
        List<DailyTimeWindow> excludedDailyWindows
) {

    public ExclusionCalendarRules {
        excludedDates = excludedDates == null ? List.of() : List.copyOf(excludedDates);
        excludedRanges = excludedRanges == null ? List.of() : List.copyOf(excludedRanges);
        excludedDaysOfWeek = excludedDaysOfWeek == null ? List.of() : List.copyOf(excludedDaysOfWeek);
        excludedDailyWindows = excludedDailyWindows == null ? List.of() : List.copyOf(excludedDailyWindows);
    }

    public static ExclusionCalendarRules empty() {
        return new ExclusionCalendarRules(List.of(), List.of(), List.of(), List.of());
    }

    /**
     * 精确起止日期时间排除区间（半开区间 {@code [start, end)}）。
     *
     * @param start 起始时间（ISO {@code YYYY-MM-DDTHH:mm[:ss]} 或带偏移/Z 的 ISO-8601 时间）
     * @param end   结束时间（必须严格晚于 {@code start}）
     */
    public record DateTimeRange(String start, String end) {
    }

    /**
     * 每日重复排除时段（半开区间 {@code [start, end)}；当 {@code start > end} 时视为跨午夜窗口）。
     *
     * @param start 起始时刻（{@code HH:mm} 或 {@code HH:mm:ss}）
     * @param end   结束时刻（{@code HH:mm} 或 {@code HH:mm:ss}，不得等于 {@code start}）
     */
    public record DailyTimeWindow(String start, String end) {
    }
}
