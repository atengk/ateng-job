package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.DefaultJobJsonCodec;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Objects;

/**
 * {@code ateng_job_definition.trigger_config} 对应的结构化触发参数载荷。
 *
 * @param cron       6 位 Cron 表达式（仅 {@code CRON} 使用）
 * @param zoneId     显式 IANA 时区 ID（缺省 {@code UTC}）
 * @param intervalMs 固定频率触发间隔（毫秒，仅 {@code FIXED_RATE} 使用）
 * @param delayMs    固定延迟间隔（毫秒，仅 {@code FIXED_DELAY} 使用）
 * @author Ateng
 * @since 2026-12-27
 */
public record TriggerConfig(
        String cron,
        String zoneId,
        Long intervalMs,
        Long delayMs
) {

    private static final DefaultJobJsonCodec JSON_CODEC = new DefaultJobJsonCodec();

    public static String toJsonString(TriggerConfig config) {
        Objects.requireNonNull(config, "config 不能为空");
        return JSON_CODEC.toJson(config);
    }

    public static TriggerConfig cron(String expression, ZoneId zoneId) {
        Objects.requireNonNull(expression, "cron 表达式不能为空");
        Objects.requireNonNull(zoneId, "zoneId 不能为空");
        return new TriggerConfig(expression, zoneId.getId(), null, null);
    }

    public static TriggerConfig fixedRate(long intervalMs) {
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("FIXED_RATE intervalMs 必须大于 0: " + intervalMs);
        }
        return new TriggerConfig(null, null, intervalMs, null);
    }

    public static TriggerConfig fixedDelay(long delayMs) {
        if (delayMs <= 0) {
            throw new IllegalArgumentException("FIXED_DELAY delayMs 必须大于 0: " + delayMs);
        }
        return new TriggerConfig(null, null, null, delayMs);
    }

    public static TriggerConfig manual() {
        return new TriggerConfig(null, null, null, null);
    }

    public ZoneId effectiveZoneId() {
        if (zoneId == null || zoneId.isBlank()) {
            return ZoneId.of("UTC");
        }
        String trimmed = zoneId.trim();
        try {
            return ZoneId.of(trimmed);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("非法时区 ID: [" + trimmed + "]", e);
        }
    }

    public long effectiveIntervalMs() {
        if (intervalMs == null || intervalMs <= 0) {
            throw new IllegalArgumentException("FIXED_RATE 缺少合法的 intervalMs（必须 > 0）");
        }
        return intervalMs;
    }

    public long effectiveDelayMs() {
        if (delayMs == null || delayMs <= 0) {
            throw new IllegalArgumentException("FIXED_DELAY 缺少合法的 delayMs（必须 > 0）");
        }
        return delayMs;
    }
}
