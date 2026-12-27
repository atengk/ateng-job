package io.github.atengk.job.core.schedule;

import io.github.atengk.job.core.cron.CronExpression;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 统一的周期触发时刻计算器，封装 {@code CRON} / {@code FIXED_RATE} / {@code FIXED_DELAY} / {@code MANUAL}
 * 与 {@link MisfirePolicy} 的纯函数推进语义。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class TriggerScheduleCalculator {

    private final JobJsonCodec jsonCodec;

    public TriggerScheduleCalculator(JobJsonCodec jsonCodec) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    /**
     * 序列化触发配置为 JSON 文本。
     *
     * @param config 触发配置对象
     * @return JSON 字符串
     */
    public String serializeConfig(TriggerConfig config) {
        Objects.requireNonNull(config, "config 不能为空");
        return jsonCodec.toJson(config);
    }

    /**
     * 计算定义首次建档时的初始 {@code next_fire_at}。
     *
     * @param triggerType   触发类型
     * @param triggerConfig JSON 触发配置
     * @param nowMs         当前 UTC 毫秒时间戳
     * @return 首次触发 UTC 毫秒时间戳；{@code MANUAL}/{@code ONE_SHOT} 或无后续合法日期时返回 {@code null}
     */
    public Long computeInitialNextFireAt(TriggerType triggerType, String triggerConfig, long nowMs) {
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        return switch (triggerType) {
            case CRON -> {
                TriggerConfig cfg = parseConfig(triggerConfig);
                CronExpression cron = CronExpression.parse(cfg.cron());
                ZoneId zone = cfg.effectiveZoneId();
                yield cron.next(Instant.ofEpochMilli(nowMs), zone)
                        .map(Instant::toEpochMilli)
                        .orElse(null);
            }
            case FIXED_RATE -> nowMs + parseConfig(triggerConfig).effectiveIntervalMs();
            case FIXED_DELAY -> nowMs + parseConfig(triggerConfig).effectiveDelayMs();
            case MANUAL, ONE_SHOT -> null;
        };
    }

    /**
     * 判定已到期的定义本次是否应派发、派发时间戳以及推进后的 {@code next_fire_at}。
     *
     * @param triggerType        触发类型
     * @param triggerConfig      JSON 触发配置
     * @param misfirePolicy      漏跑补偿策略
     * @param misfireThresholdMs 漏跑判定阈值（毫秒）
     * @param dueFireAt          本次原定触发时刻（UTC 毫秒）
     * @param nowMs              当前 UTC 毫秒时间戳
     * @return 调度裁决结果
     */
    public ScheduleDecision evaluateDue(TriggerType triggerType,
                                        String triggerConfig,
                                        MisfirePolicy misfirePolicy,
                                        long misfireThresholdMs,
                                        long dueFireAt,
                                        long nowMs) {
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        MisfirePolicy policy = misfirePolicy == null ? MisfirePolicy.IGNORE : misfirePolicy;
        long lagMs = Math.max(0L, nowMs - dueFireAt);
        boolean misfired = misfireThresholdMs >= 0L && lagMs > misfireThresholdMs;

        if (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT) {
            return new ScheduleDecision(false, dueFireAt, null);
        }

        if (triggerType == TriggerType.FIXED_DELAY) {
            long delayMs = parseConfig(triggerConfig).effectiveDelayMs();
            if (misfired && policy == MisfirePolicy.IGNORE) {
                return new ScheduleDecision(false, dueFireAt, nowMs + delayMs);
            }
            // FIXED_DELAY 派发时置空 next_fire_at，待执行进入终态后再按 finishedAt + delayMs 回填
            long dispatchScheduledAt = misfired ? nowMs : dueFireAt;
            return new ScheduleDecision(true, dispatchScheduledAt, null);
        }

        Long nextFireAt = computeNextAfterNow(triggerType, triggerConfig, dueFireAt, nowMs, misfired);
        if (misfired) {
            return policy == MisfirePolicy.FIRE_ONCE
                    ? new ScheduleDecision(true, nowMs, nextFireAt)
                    : new ScheduleDecision(false, dueFireAt, nextFireAt);
        }
        return new ScheduleDecision(true, dueFireAt, nextFireAt);
    }

    /**
     * 在执行实例进入终态后计算下一次触发时刻（仅 {@code FIXED_DELAY} 生效）。
     *
     * @param triggerType   触发类型
     * @param triggerConfig JSON 触发配置
     * @param finishedAt    执行终态 UTC 毫秒时间戳
     * @return 应回填的 {@code next_fire_at}；非 {@code FIXED_DELAY} 返回 {@code null}
     */
    public Long computeNextAfterCompletion(TriggerType triggerType, String triggerConfig, long finishedAt) {
        if (triggerType != TriggerType.FIXED_DELAY) {
            return null;
        }
        return finishedAt + parseConfig(triggerConfig).effectiveDelayMs();
    }

    private Long computeNextAfterNow(TriggerType triggerType,
                                     String triggerConfig,
                                     long dueFireAt,
                                     long nowMs,
                                     boolean misfired) {
        TriggerConfig cfg = parseConfig(triggerConfig);
        if (triggerType == TriggerType.CRON) {
            CronExpression cron = CronExpression.parse(cfg.cron());
            ZoneId zone = cfg.effectiveZoneId();
            // 未超阈值时严格从原定 dueFireAt 向后推进，避免恰好延迟一个周期时静默跳槽；仅漏跑时跃迁至 nowMs 之后
            long anchor = misfired ? Math.max(dueFireAt, nowMs) : dueFireAt;
            return cron.next(Instant.ofEpochMilli(anchor), zone)
                    .map(Instant::toEpochMilli)
                    .orElse(null);
        }
        long intervalMs = cfg.effectiveIntervalMs();
        if (!misfired || nowMs < dueFireAt) {
            return dueFireAt + intervalMs;
        }
        long missedSteps = ((nowMs - dueFireAt) / intervalMs) + 1L;
        return dueFireAt + missedSteps * intervalMs;
    }

    private TriggerConfig parseConfig(String triggerConfig) {
        if (triggerConfig == null || triggerConfig.isBlank()) {
            throw new IllegalArgumentException("triggerConfig 不能为空");
        }
        TriggerConfig parsed = jsonCodec.fromJson(triggerConfig, TriggerConfig.class);
        if (parsed == null) {
            throw new IllegalArgumentException("triggerConfig 解析结果为空: " + triggerConfig);
        }
        return parsed;
    }

    /**
     * 单次到期扫描裁决结果。
     *
     * @param dispatch    是否本次派发 {@code JobExecution}
     * @param scheduledAt 派发实例的计划触发 UTC 毫秒时间戳
     * @param nextFireAt  推进后的下次触发 UTC 毫秒时间戳（{@code FIXED_DELAY} 派发时为 {@code null}）
     */
    public record ScheduleDecision(boolean dispatch, long scheduledAt, Long nextFireAt) {
    }
}
