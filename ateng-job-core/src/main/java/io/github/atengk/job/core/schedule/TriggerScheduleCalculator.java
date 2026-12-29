package io.github.atengk.job.core.schedule;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.cron.CronExpression;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 统一的周期触发时刻计算器，封装 {@code CRON} / {@code FIXED_RATE} / {@code FIXED_DELAY} / {@code MANUAL}、
 * {@link MisfirePolicy} 与 {@link ExclusionCalendarEvaluator} 排除日历前推的纯函数语义。
 *
 * <p>当绑定 {@link ExclusionCalendarEvaluator} 时，自动周期触发命中排除窗口会借助窗口结束边界单步跃迁前推，
 * 并由 {@link #maxProbeDays}（默认 366 天）与 {@link #maxProbes}（默认 1000 次）双重硬上限防死循环；
 * 超限时返回空 {@code nextFireAt} 并通过 {@code limitExceeded} 标记提醒上层暂停推进与记录告警日志。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class TriggerScheduleCalculator {

    private final JobJsonCodec jsonCodec;
    private final int maxProbeDays;
    private final int maxProbes;

    public TriggerScheduleCalculator(JobJsonCodec jsonCodec) {
        this(jsonCodec, ExclusionCalendarEvaluator.DEFAULT_MAX_PROBE_DAYS, ExclusionCalendarEvaluator.DEFAULT_MAX_PROBES);
    }

    public TriggerScheduleCalculator(JobJsonCodec jsonCodec, int maxProbeDays, int maxProbes) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        if (maxProbeDays <= 0) {
            throw new IllegalArgumentException("maxProbeDays 必须大于 0");
        }
        if (maxProbes <= 0) {
            throw new IllegalArgumentException("maxProbes 必须大于 0");
        }
        this.maxProbeDays = maxProbeDays;
        this.maxProbes = maxProbes;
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
     * 计算定义首次建档时的初始 {@code next_fire_at}（不应用排除日历）。
     */
    public Long computeInitialNextFireAt(TriggerType triggerType, String triggerConfig, long nowMs) {
        return computeInitialNextFireAt(triggerType, triggerConfig, nowMs, null);
    }

    /**
     * 计算定义首次建档或启用重算时的初始 {@code next_fire_at}（按需应用排除日历）。
     *
     * @param triggerType   触发类型
     * @param triggerConfig JSON 触发配置
     * @param nowMs         当前 UTC 毫秒时间戳
     * @param calendar      可选排除日历求值器
     * @return 首个合法触发 UTC 毫秒时间戳；{@code MANUAL}/{@code ONE_SHOT}、无合法日期或超探查上限返回 {@code null}
     */
    public Long computeInitialNextFireAt(TriggerType triggerType,
                                         String triggerConfig,
                                         long nowMs,
                                         ExclusionCalendarEvaluator calendar) {
        return probeInitialNextFireAt(triggerType, triggerConfig, nowMs, calendar).nextFireAt();
    }

    /**
     * 带上限标记地计算初始 {@code next_fire_at}，供引擎与联动重算识别探查超限并记告警日志。
     */
    public ProbeResult probeInitialNextFireAt(TriggerType triggerType,
                                              String triggerConfig,
                                              long nowMs,
                                              ExclusionCalendarEvaluator calendar) {
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        return switch (triggerType) {
            case CRON -> {
                TriggerConfig cfg = parseConfig(triggerConfig);
                CronExpression cron = CronExpression.parse(cfg.cron());
                yield advanceCron(cron, cfg.effectiveZoneId(), nowMs, calendar);
            }
            case FIXED_RATE -> {
                long intervalMs = parseConfig(triggerConfig).effectiveIntervalMs();
                yield advanceFixedRate(nowMs + intervalMs, intervalMs, calendar);
            }
            case FIXED_DELAY -> {
                long delayMs = parseConfig(triggerConfig).effectiveDelayMs();
                yield advanceFixedDelay(nowMs + delayMs, calendar);
            }
            case MANUAL, ONE_SHOT -> ProbeResult.none();
        };
    }

    /**
     * 判定已到期的定义本次是否应派发、派发时间戳以及推进后的 {@code next_fire_at}（不应用排除日历）。
     */
    public ScheduleDecision evaluateDue(TriggerType triggerType,
                                        String triggerConfig,
                                        MisfirePolicy misfirePolicy,
                                        long misfireThresholdMs,
                                        long dueFireAt,
                                        long nowMs) {
        return evaluateDue(triggerType, triggerConfig, misfirePolicy, misfireThresholdMs, dueFireAt, nowMs, null);
    }

    /**
     * 判定已到期的定义本次是否应派发、派发时间戳以及推进后的 {@code next_fire_at}（按需应用排除日历）。
     *
     * @param triggerType        触发类型
     * @param triggerConfig      JSON 触发配置
     * @param misfirePolicy      漏跑补偿策略
     * @param misfireThresholdMs 漏跑判定阈值（毫秒）
     * @param dueFireAt          本次原定触发时刻（UTC 毫秒）
     * @param nowMs              当前 UTC 毫秒时间戳
     * @param calendar           可选排除日历求值器
     * @return 调度裁决结果
     */
    public ScheduleDecision evaluateDue(TriggerType triggerType,
                                        String triggerConfig,
                                        MisfirePolicy misfirePolicy,
                                        long misfireThresholdMs,
                                        long dueFireAt,
                                        long nowMs,
                                        ExclusionCalendarEvaluator calendar) {
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        MisfirePolicy policy = misfirePolicy == null ? MisfirePolicy.IGNORE : misfirePolicy;
        long lagMs = Math.max(0L, nowMs - dueFireAt);
        boolean misfired = misfireThresholdMs >= 0L && lagMs > misfireThresholdMs;

        if (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT) {
            return new ScheduleDecision(false, dueFireAt, null, false);
        }

        boolean hasCalendar = calendar != null && !calendar.isEmpty();

        if (triggerType == TriggerType.FIXED_DELAY) {
            long delayMs = parseConfig(triggerConfig).effectiveDelayMs();
            if (misfired && policy == MisfirePolicy.IGNORE) {
                ProbeResult next = advanceFixedDelay(nowMs + delayMs, calendar);
                return new ScheduleDecision(false, dueFireAt, next.nextFireAt(), next.limitExceeded());
            }
            long dispatchScheduledAt = misfired ? nowMs : dueFireAt;
            // 防御兜底：若到期/补发时刻落入当前排除窗口，绝不违规派发，直接推进至窗口结束后的首个合法时刻
            if (hasCalendar && calendar.isExcluded(dispatchScheduledAt)) {
                ProbeResult next = advanceFixedDelay(Math.max(dispatchScheduledAt, nowMs), calendar);
                return new ScheduleDecision(false, dueFireAt, next.nextFireAt(), next.limitExceeded());
            }
            // FIXED_DELAY 派发时置空 next_fire_at，待执行进入终态后再按 finishedAt + delayMs（叠加日历）回填
            return new ScheduleDecision(true, dispatchScheduledAt, null, false);
        }

        boolean wouldDispatch = !misfired || policy == MisfirePolicy.FIRE_ONCE;
        long dispatchScheduledAt = misfired ? nowMs : dueFireAt;
        if (wouldDispatch && hasCalendar && calendar.isExcluded(dispatchScheduledAt)) {
            // 计划触发或漏跑补发瞬间命中排除日历：跳过本次派发并将 nextFireAt 推进至未来首个合法时刻
            long effectiveAnchor = Math.max(dueFireAt, nowMs);
            ProbeResult next = computeNextAfterAnchor(triggerType, triggerConfig, dueFireAt, effectiveAnchor, true, calendar);
            return new ScheduleDecision(false, dueFireAt, next.nextFireAt(), next.limitExceeded());
        }

        ProbeResult next = computeNextAfterAnchor(triggerType, triggerConfig, dueFireAt, nowMs, misfired, calendar);
        if (misfired) {
            return policy == MisfirePolicy.FIRE_ONCE
                    ? new ScheduleDecision(true, nowMs, next.nextFireAt(), next.limitExceeded())
                    : new ScheduleDecision(false, dueFireAt, next.nextFireAt(), next.limitExceeded());
        }
        return new ScheduleDecision(true, dueFireAt, next.nextFireAt(), next.limitExceeded());
    }

    /**
     * 在执行实例进入终态后计算下一次触发时刻（仅 {@code FIXED_DELAY} 生效，不应用排除日历）。
     */
    public Long computeNextAfterCompletion(TriggerType triggerType, String triggerConfig, long finishedAt) {
        return computeNextAfterCompletion(triggerType, triggerConfig, finishedAt, null);
    }

    /**
     * 在执行实例进入终态后计算下一次触发时刻（仅 {@code FIXED_DELAY} 生效，按需应用排除日历）。
     */
    public Long computeNextAfterCompletion(TriggerType triggerType,
                                           String triggerConfig,
                                           long finishedAt,
                                           ExclusionCalendarEvaluator calendar) {
        return probeNextAfterCompletion(triggerType, triggerConfig, finishedAt, calendar).nextFireAt();
    }

    /**
     * 带上限标记地计算 {@code FIXED_DELAY} 终态回填触发时刻。
     */
    public ProbeResult probeNextAfterCompletion(TriggerType triggerType,
                                                String triggerConfig,
                                                long finishedAt,
                                                ExclusionCalendarEvaluator calendar) {
        if (triggerType != TriggerType.FIXED_DELAY) {
            return ProbeResult.none();
        }
        long delayMs = parseConfig(triggerConfig).effectiveDelayMs();
        return advanceFixedDelay(finishedAt + delayMs, calendar);
    }

    /**
     * 预演 6 位 Cron 表达式在可选排除日历过滤后的未来最多 {@code count} 次合法触发时刻。
     *
     * @param cron     已解析的 6 位 Cron 表达式
     * @param zoneId   Cron 触发时区
     * @param fromMs   起始参考 UTC 毫秒时间戳
     * @param count    目标预演次数（必须 {@code >= 1}）
     * @param calendar 可选排除日历求值器
     * @return 预演结果（含是否触达探查上限标记）
     */
    public CronPreviewBatch previewCron(CronExpression cron,
                                        ZoneId zoneId,
                                        long fromMs,
                                        int count,
                                        ExclusionCalendarEvaluator calendar) {
        Objects.requireNonNull(cron, "cron 不能为空");
        Objects.requireNonNull(zoneId, "zoneId 不能为空");
        if (count <= 0) {
            return new CronPreviewBatch(List.of(), false);
        }
        List<ZonedDateTime> times = new ArrayList<>(count);
        long cursorMs = fromMs;
        boolean truncated = false;
        for (int i = 0; i < count; i++) {
            ProbeResult probe = advanceCron(cron, zoneId, cursorMs, calendar);
            if (probe.limitExceeded()) {
                truncated = true;
                break;
            }
            if (probe.nextFireAt() == null) {
                break;
            }
            long hitMs = probe.nextFireAt();
            times.add(ZonedDateTime.ofInstant(Instant.ofEpochMilli(hitMs), zoneId));
            cursorMs = hitMs;
        }
        return new CronPreviewBatch(List.copyOf(times), truncated);
    }

    // ===== 内部推进与探查上限保护 =====

    private ProbeResult computeNextAfterAnchor(TriggerType triggerType,
                                               String triggerConfig,
                                               long dueFireAt,
                                               long nowMs,
                                               boolean misfired,
                                               ExclusionCalendarEvaluator calendar) {
        TriggerConfig cfg = parseConfig(triggerConfig);
        if (triggerType == TriggerType.CRON) {
            CronExpression cron = CronExpression.parse(cfg.cron());
            ZoneId zone = cfg.effectiveZoneId();
            // 未超阈值时严格从原定 dueFireAt 向后推进，避免恰好延迟一个周期时静默跳槽；仅漏跑时跃迁至 nowMs 之后
            long anchor = misfired ? Math.max(dueFireAt, nowMs) : dueFireAt;
            return advanceCron(cron, zone, anchor, calendar);
        }
        long intervalMs = cfg.effectiveIntervalMs();
        long firstCandidate;
        if (!misfired || nowMs < dueFireAt) {
            firstCandidate = dueFireAt + intervalMs;
        } else {
            long missedSteps = ((nowMs - dueFireAt) / intervalMs) + 1L;
            firstCandidate = dueFireAt + missedSteps * intervalMs;
        }
        return advanceFixedRate(firstCandidate, intervalMs, calendar);
    }

    private ProbeResult advanceCron(CronExpression cron,
                                    ZoneId cronZone,
                                    long anchorMs,
                                    ExclusionCalendarEvaluator calendar) {
        boolean hasCalendar = calendar != null && !calendar.isEmpty();
        long horizonMs = safeAddMillis(anchorMs, Duration.ofDays(maxProbeDays).toMillis());
        Instant cursor = Instant.ofEpochMilli(anchorMs);

        for (int probe = 0; probe < maxProbes; probe++) {
            Optional<Instant> nextOpt = cron.next(cursor, cronZone);
            if (nextOpt.isEmpty()) {
                return ProbeResult.none();
            }
            Instant candidate = nextOpt.get();
            if (!hasCalendar) {
                return ProbeResult.found(candidate.toEpochMilli());
            }
            // 第 0 次命中即超出跨度但本身未被排除时（如 2 月 29 日），允许返回；仅因排除前推跨过上限时触发熔断
            if (probe > 0 && candidate.toEpochMilli() > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
            Optional<Instant> exclusionEndOpt = calendar.nextExclusionEnd(candidate);
            if (exclusionEndOpt.isEmpty()) {
                return ProbeResult.found(candidate.toEpochMilli());
            }
            Instant jumpEnd = exclusionEndOpt.get();
            if (jumpEnd.toEpochMilli() > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
            // CronExpression.next 会截断纳秒并加 1 秒：若 jumpEnd 为整秒则回退 1 秒，确保可精准命中 jumpEnd 本身
            Instant nextCursor = jumpEnd.getNano() == 0 ? jumpEnd.minusSeconds(1) : jumpEnd;
            cursor = nextCursor.isBefore(candidate) ? candidate : nextCursor;
        }
        return ProbeResult.limitExceededResult();
    }

    private ProbeResult advanceFixedRate(long firstCandidateMs,
                                         long intervalMs,
                                         ExclusionCalendarEvaluator calendar) {
        boolean hasCalendar = calendar != null && !calendar.isEmpty();
        if (!hasCalendar) {
            return ProbeResult.found(firstCandidateMs);
        }
        long horizonMs = safeAddMillis(firstCandidateMs, Duration.ofDays(maxProbeDays).toMillis());
        long candidateMs = firstCandidateMs;

        for (int probe = 0; probe < maxProbes; probe++) {
            if (probe > 0 && candidateMs > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
            Optional<Instant> exclusionEndOpt = calendar.nextExclusionEnd(Instant.ofEpochMilli(candidateMs));
            if (exclusionEndOpt.isEmpty()) {
                return ProbeResult.found(candidateMs);
            }
            long jumpMs = exclusionEndOpt.get().toEpochMilli();
            if (jumpMs > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
            long delta = jumpMs - candidateMs;
            // 向上对齐至 intervalMs 整数倍，既单步跨过长封窗又严格保持 FIXED_RATE 相位网格
            long steps = delta <= 0L ? 1L : ((delta - 1L) / intervalMs) + 1L;
            long advanceMs = safeMultiply(steps, intervalMs);
            candidateMs = safeAddMillis(candidateMs, advanceMs);
            if (candidateMs > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
        }
        return ProbeResult.limitExceededResult();
    }

    private ProbeResult advanceFixedDelay(long firstCandidateMs, ExclusionCalendarEvaluator calendar) {
        boolean hasCalendar = calendar != null && !calendar.isEmpty();
        if (!hasCalendar) {
            return ProbeResult.found(firstCandidateMs);
        }
        long horizonMs = safeAddMillis(firstCandidateMs, Duration.ofDays(maxProbeDays).toMillis());
        long candidateMs = firstCandidateMs;

        for (int probe = 0; probe < maxProbes; probe++) {
            if (probe > 0 && candidateMs > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
            Optional<Instant> exclusionEndOpt = calendar.nextExclusionEnd(Instant.ofEpochMilli(candidateMs));
            if (exclusionEndOpt.isEmpty()) {
                return ProbeResult.found(candidateMs);
            }
            long jumpMs = exclusionEndOpt.get().toEpochMilli();
            if (jumpMs > horizonMs) {
                return ProbeResult.limitExceededResult();
            }
            candidateMs = jumpMs > candidateMs ? jumpMs : safeAddMillis(candidateMs, 1_000L);
        }
        return ProbeResult.limitExceededResult();
    }

    private static long safeAddMillis(long a, long b) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException ex) {
            return Long.MAX_VALUE;
        }
    }

    private static long safeMultiply(long a, long b) {
        try {
            return Math.multiplyExact(a, b);
        } catch (ArithmeticException ex) {
            return Long.MAX_VALUE;
        }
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
     * @param dispatch              是否本次派发 {@code JobExecution}
     * @param scheduledAt           派发实例的计划触发 UTC 毫秒时间戳
     * @param nextFireAt            推进后的下次触发 UTC 毫秒时间戳（{@code FIXED_DELAY} 派发或探查超限时为 {@code null}）
     * @param calendarLimitExceeded 是否因排除日历触发 366 天 / 1000 次探查上限导致无法计算下次触发时刻
     */
    public record ScheduleDecision(
            boolean dispatch,
            long scheduledAt,
            Long nextFireAt,
            boolean calendarLimitExceeded
    ) {
        public ScheduleDecision(boolean dispatch, long scheduledAt, Long nextFireAt) {
            this(dispatch, scheduledAt, nextFireAt, false);
        }
    }

    /**
     * 单次触发时刻探查结果。
     *
     * @param nextFireAt    命中的合法触发时刻（无解或超限时为 {@code null}）
     * @param limitExceeded 是否触达排除日历 366 天 / 1000 次探查上限
     */
    public record ProbeResult(Long nextFireAt, boolean limitExceeded) {

        public static ProbeResult found(long nextFireAt) {
            return new ProbeResult(nextFireAt, false);
        }

        public static ProbeResult none() {
            return new ProbeResult(null, false);
        }

        public static ProbeResult limitExceededResult() {
            return new ProbeResult(null, true);
        }
    }

    /**
     * Cron 预演结果批次。
     *
     * @param times     预演命中的触发时刻列表
     * @param truncated 是否因触达排除日历探查上限而截断
     */
    public record CronPreviewBatch(List<ZonedDateTime> times, boolean truncated) {
    }
}
