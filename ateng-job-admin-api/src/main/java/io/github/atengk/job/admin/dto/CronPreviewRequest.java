package io.github.atengk.job.admin.dto;

/**
 * 6 位 Cron 预演请求体（{@code POST /cron/preview}）。
 *
 * @param expression  6 位 Cron 表达式（支持常用宏）
 * @param zoneId      显式 IANA 时区 ID（缺省 {@code UTC}）
 * @param count       预演次数（缺省 5，范围 1..50）
 * @param fromMs      可选起始参考 UTC 毫秒时间戳（为空取当前 {@code Clock}）
 * @param calendarKey 可选业务排除日历标识（按当前租户优先、{@code global} 回落实时剔除排除窗口）
 * @author Ateng
 * @since 2026-12-27
 */
public record CronPreviewRequest(
        String expression,
        String zoneId,
        Integer count,
        Long fromMs,
        String calendarKey
) {

    public CronPreviewRequest(String expression, String zoneId, Integer count, Long fromMs) {
        this(expression, zoneId, count, fromMs, null);
    }
}
