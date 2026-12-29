package io.github.atengk.job.core.model;

import java.util.List;

/**
 * 6 位 Cron 表达式未来触发时刻预演结果。
 *
 * @param expression  规范化后的 6 位 Cron 表达式
 * @param zoneId      生效的 IANA 时区 ID
 * @param nextTimes   未来触发时刻列表
 * @param calendarKey 生效的排除日历标识，未绑定时为空
 * @param truncated   是否因命中 366 天 / 1000 次排除日历探查上限而提前截断结果
 * @author Ateng
 * @since 2026-12-28
 */
public record CronPreviewResult(
        String expression,
        String zoneId,
        List<FireTime> nextTimes,
        String calendarKey,
        boolean truncated
) {

    public CronPreviewResult {
        nextTimes = nextTimes == null ? List.of() : List.copyOf(nextTimes);
    }

    public CronPreviewResult(String expression, String zoneId, List<FireTime> nextTimes) {
        this(expression, zoneId, nextTimes, null, false);
    }

    /**
     * 单次预演触发时刻条目。
     *
     * @param isoTime 带时区偏移的 ISO-8601 字符串
     * @param epochMs 对应的 UTC 毫秒时间戳
     */
    public record FireTime(String isoTime, long epochMs) {
    }
}
