package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 6 位 Cron 预演响应（{@code POST /cron/preview}）。
 *
 * @param expression  规范化后的原始 Cron 表达式
 * @param zoneId      实际生效的 IANA 时区 ID
 * @param nextTimes   未来触发时刻列表（同时提供带偏移 ISO-8601 字符串与 UTC 纪元毫秒）
 * @param calendarKey 生效的排除日历标识，未传入时为空
 * @param truncated   是否因触发排除日历 366 天 / 1000 次探查上限而截断结果
 * @author Ateng
 * @since 2026-12-27
 */
public record CronPreviewResponse(
        String expression,
        String zoneId,
        List<FireTimeItem> nextTimes,
        String calendarKey,
        boolean truncated
) {

    public CronPreviewResponse(String expression, String zoneId, List<FireTimeItem> nextTimes) {
        this(expression, zoneId, nextTimes, null, false);
    }

    public record FireTimeItem(String iso, long epochMs) {
    }
}
