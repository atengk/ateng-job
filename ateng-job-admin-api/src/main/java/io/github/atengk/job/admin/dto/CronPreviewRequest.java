package io.github.atengk.job.admin.dto;

/**
 * 6 位 Cron 预演请求体（{@code POST /cron/preview}）。
 *
 * @param expression 6 位 Cron 表达式（支持常用宏）
 * @param zoneId     显式 IANA 时区 ID（缺省 {@code UTC}）
 * @param count      预演次数（缺省 5，范围 1..50）
 * @param fromMs     可选起始参考 UTC 毫秒时间戳（为空取当前 {@code Clock}）
 * @author Ateng
 * @since 2026-12-27
 */
public record CronPreviewRequest(
        String expression,
        String zoneId,
        Integer count,
        Long fromMs
) {
}
