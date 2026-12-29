package io.github.atengk.job.core.calendar;

import io.github.atengk.job.core.cron.CronExpression;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ExclusionCalendarEvaluator} 与 {@link TriggerScheduleCalculator} 排除日历纯函数单元测试。
 *
 * <p>覆盖全部 4 类规则组合、跨时区与夏令时（DST 春跳缺口 / 秋回重叠）边界、
 * 跨午夜时段（如 {@code 22:00~06:00}）、非法输入校验以及 366 天 / 1000 次防死循环探查上限保护。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class ExclusionCalendarEvaluatorTest {

    private final DefaultJobJsonCodec codec = new DefaultJobJsonCodec();
    private final TriggerScheduleCalculator calculator = new TriggerScheduleCalculator(codec);

    @Test
    void combinesAllFourRuleCategoriesAndNormalizesRulesJson() {
        ExclusionCalendarRules raw = new ExclusionCalendarRules(
                List.of("2026-10-02", "2026-10-01", "2026-10-01"),
                List.of(new ExclusionCalendarRules.DateTimeRange("2026-10-05T10:00:00", "2026-10-05T12:00:00")),
                List.of("sun", "SATURDAY"),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("02:00", "04:00"))
        );

        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        ExclusionCalendarEvaluator evaluator = ExclusionCalendarEvaluator.compile(shanghai, raw);

        // 归一化后日期有序去重、星期大写规范、时段补齐秒
        assertThat(evaluator.normalizedRules().excludedDates()).containsExactly("2026-10-01", "2026-10-02");
        assertThat(evaluator.normalizedRules().excludedDaysOfWeek()).containsExactly("SATURDAY", "SUNDAY");
        assertThat(evaluator.normalizedRules().excludedDailyWindows())
                .containsExactly(new ExclusionCalendarRules.DailyTimeWindow("02:00:00", "04:00:00"));

        // 1. 固定日期（2026-10-01 周四全天排除）
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-01T00:00:00+08:00").toInstant())).isTrue();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-01T23:59:59+08:00").toInstant())).isTrue();

        // 2. 周末排除（2026-10-03 周六、2026-10-04 周日）
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-03T12:00:00+08:00").toInstant())).isTrue();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-04T12:00:00+08:00").toInstant())).isTrue();

        // 3. 精确区间半开 [10:00, 12:00)
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-05T09:59:59+08:00").toInstant())).isFalse();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-05T10:00:00+08:00").toInstant())).isTrue();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-05T12:00:00+08:00").toInstant())).isFalse();

        // 4. 每日排除时段半开 [02:00, 04:00)
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-06T01:59:59+08:00").toInstant())).isFalse();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-06T02:00:00+08:00").toInstant())).isTrue();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-06T03:59:59+08:00").toInstant())).isTrue();
        assertThat(evaluator.isExcluded(ZonedDateTime.parse("2026-10-06T04:00:00+08:00").toInstant())).isFalse();

        // 规则经 DefaultJobJsonCodec 往返无损
        String json = codec.toJson(evaluator.normalizedRules());
        assertThat(ExclusionCalendarEvaluator.parseRulesJson(json, codec)).isEqualTo(evaluator.normalizedRules());
    }

    @Test
    void handlesOvernightDailyWindowAndCrossTimezoneEvaluation() {
        // 上海夜间封窗 22:00~06:00（跨午夜），但 Cron 按 UTC 每小时整点触发
        ExclusionCalendarRules rules = new ExclusionCalendarRules(
                List.of(),
                List.of(),
                List.of(),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("22:00:00", "06:00:00"))
        );
        ExclusionCalendarEvaluator evaluator = ExclusionCalendarEvaluator.compile(ZoneId.of("Asia/Shanghai"), rules);

        // 2026-06-01T13:59:59Z = 上海 21:59:59（合法）；14:00:00Z = 上海 22:00:00（排除）
        assertThat(evaluator.isExcluded(Instant.parse("2026-06-01T13:59:59Z"))).isFalse();
        assertThat(evaluator.isExcluded(Instant.parse("2026-06-01T14:00:00Z"))).isTrue();
        // 2026-06-01T21:59:59Z = 上海 05:59:59（排除）；22:00:00Z = 上海 06:00:00（合法）
        assertThat(evaluator.isExcluded(Instant.parse("2026-06-01T21:59:59Z"))).isTrue();
        assertThat(evaluator.isExcluded(Instant.parse("2026-06-01T22:00:00Z"))).isFalse();

        // Cron 每小时整点（UTC）：从 13:30Z 算起，14:00Z..21:00Z 均落入上海夜间封窗，直接跃迁至 22:00Z（上海次日 06:00）
        String cronJson = calculator.serializeConfig(TriggerConfig.cron("0 0 * * * *", ZoneId.of("UTC")));
        Long next = calculator.computeInitialNextFireAt(
                TriggerType.CRON, cronJson, Instant.parse("2026-06-01T13:30:00Z").toEpochMilli(), evaluator);
        assertThat(next).isEqualTo(Instant.parse("2026-06-01T22:00:00Z").toEpochMilli());
    }

    @Test
    void handlesDstSpringForwardGapAndFallBackOverlapCleanly() {
        ZoneId ny = ZoneId.of("America/New_York");

        // 1. 春跳缺口：2026-03-08 02:00 EST -> 03:00 EDT，窗口 [01:30, 02:30) 终点落入缺口，应精准在 03:00 EDT（07:00Z）解禁
        ExclusionCalendarEvaluator springEval = ExclusionCalendarEvaluator.compile(ny, new ExclusionCalendarRules(
                List.of(), List.of(), List.of(),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("01:30", "02:30"))
        ));
        Instant beforeGap = ZonedDateTime.parse("2026-03-08T01:45:00-05:00[America/New_York]").toInstant();
        assertThat(springEval.isExcluded(beforeGap)).isTrue();
        assertThat(springEval.nextExclusionEnd(beforeGap))
                .contains(Instant.parse("2026-03-08T07:00:00Z")); // 03:00 EDT

        String every30mNy = calculator.serializeConfig(TriggerConfig.cron("0 0/30 * * * *", ny));
        Long afterSpring = calculator.computeInitialNextFireAt(
                TriggerType.CRON, every30mNy,
                ZonedDateTime.parse("2026-03-08T01:15:00-05:00[America/New_York]").toInstant().toEpochMilli(),
                springEval);
        // 01:30 EST 被排除 -> 跃迁至 03:00 EDT（07:00Z）
        assertThat(afterSpring).isEqualTo(Instant.parse("2026-03-08T07:00:00Z").toEpochMilli());

        // 2. 秋回重叠：2026-11-01 01:00..02:00 出现两次（-04:00 EDT 与 -05:00 EST），窗口 [00:30, 01:30)
        ExclusionCalendarEvaluator fallEval = ExclusionCalendarEvaluator.compile(ny, new ExclusionCalendarRules(
                List.of(), List.of(), List.of(),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("00:30", "01:30"))
        ));
        // 第一次 01:00 EDT (05:00Z) 被排除 -> 解禁点应严格晚于 05:00Z 即第一次 01:30 EDT (05:30Z)
        Instant first0100 = Instant.parse("2026-11-01T05:00:00Z");
        assertThat(fallEval.isExcluded(first0100)).isTrue();
        assertThat(fallEval.nextExclusionEnd(first0100)).contains(Instant.parse("2026-11-01T05:30:00Z"));

        // 第二次 01:00 EST (06:00Z) 仍满足本地时间 in [00:30, 01:30) -> 解禁点严格单调前进至第二次 01:30 EST (06:30Z)，绝不倒退死循环
        Instant second0100 = Instant.parse("2026-11-01T06:00:00Z");
        assertThat(fallEval.isExcluded(second0100)).isTrue();
        assertThat(fallEval.nextExclusionEnd(second0100)).contains(Instant.parse("2026-11-01T06:30:00Z"));
    }

    @Test
    void protectsAgainst366DayHorizonAnd1000ProbeInfiniteLoops() {
        ZoneId utc = ZoneId.of("UTC");

        // 1. 全周 7 天全部排除 -> 必然在 366 天跨度上限熔断返回 null + limitExceeded=true
        ExclusionCalendarEvaluator allDaysBlocked = ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of(), List.of(),
                List.of("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"),
                List.of()
        ));
        long startMs = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
        String dailyCron = calculator.serializeConfig(TriggerConfig.cron("0 0 9 * * *", utc));
        TriggerScheduleCalculator.ProbeResult cronProbe = calculator.probeInitialNextFireAt(
                TriggerType.CRON, dailyCron, startMs, allDaysBlocked);
        assertThat(cronProbe.nextFireAt()).isNull();
        assertThat(cronProbe.limitExceeded()).isTrue();

        String rateCfg = calculator.serializeConfig(TriggerConfig.fixedRate(60_000L));
        TriggerScheduleCalculator.ProbeResult rateProbe = calculator.probeInitialNextFireAt(
                TriggerType.FIXED_RATE, rateCfg, startMs, allDaysBlocked);
        assertThat(rateProbe.nextFireAt()).isNull();
        assertThat(rateProbe.limitExceeded()).isTrue();

        String delayCfg = calculator.serializeConfig(TriggerConfig.fixedDelay(60_000L));
        TriggerScheduleCalculator.ProbeResult delayProbe = calculator.probeInitialNextFireAt(
                TriggerType.FIXED_DELAY, delayCfg, startMs, allDaysBlocked);
        assertThat(delayProbe.nextFireAt()).isNull();
        assertThat(delayProbe.limitExceeded()).isTrue();

        // 2. 超过 1000 个离散排除区间连续拦截每分钟 Cron（总跨度 < 2 天，远小于 366 天）-> 精准命中 1000 次探查上限
        List<ExclusionCalendarRules.DateTimeRange> fragmentedRanges = new ArrayList<>();
        Instant base = Instant.parse("2026-06-01T00:00:00Z");
        for (int i = 1; i <= 1050; i++) {
            // 每分钟仅排除 [i:00, i:30)，使相邻区间不合并，每次跳过后下一整分钟仍命中下一个区间
            Instant s = base.plusSeconds(i * 60L);
            fragmentedRanges.add(new ExclusionCalendarRules.DateTimeRange(s.toString(), s.plusSeconds(30).toString()));
        }
        ExclusionCalendarEvaluator fragmentedEval = ExclusionCalendarEvaluator.compile(
                utc, new ExclusionCalendarRules(List.of(), fragmentedRanges, List.of(), List.of()));

        String everyMinuteCron = calculator.serializeConfig(TriggerConfig.cron("0 * * * * *", utc));
        TriggerScheduleCalculator.ProbeResult probeLimitHit = calculator.probeInitialNextFireAt(
                TriggerType.CRON, everyMinuteCron, base.toEpochMilli(), fragmentedEval);
        assertThat(probeLimitHit.nextFireAt()).isNull();
        assertThat(probeLimitHit.limitExceeded()).isTrue();

        // 3. 高频每分钟 Cron 遇 7 天连续长假期（> 10000 分钟）：借助窗口跃迁仅需 7 次探查即可迅速跨越，绝不误触发 1000 次上限
        ExclusionCalendarEvaluator sevenDayHoliday = ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of("2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04", "2026-10-05", "2026-10-06", "2026-10-07"),
                List.of(), List.of(), List.of()
        ));
        TriggerScheduleCalculator.ProbeResult afterHoliday = calculator.probeInitialNextFireAt(
                TriggerType.CRON, everyMinuteCron,
                Instant.parse("2026-09-30T23:59:30Z").toEpochMilli(), sevenDayHoliday);
        assertThat(afterHoliday.limitExceeded()).isFalse();
        assertThat(afterHoliday.nextFireAt()).isEqualTo(Instant.parse("2026-10-08T00:00:00Z").toEpochMilli());
    }

    @Test
    void advancesFixedRateGridAndFixedDelayCompletionAndPreviewCronAcrossExclusions() {
        ZoneId utc = ZoneId.of("UTC");
        ExclusionCalendarEvaluator eval = ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of("2026-05-01"),
                List.of(new ExclusionCalendarRules.DateTimeRange("2026-05-02T00:00:00Z", "2026-05-02T00:02:30Z")),
                List.of(),
                List.of()
        ));

        // 1. FIXED_RATE 每 60s：从 04-30 23:59:00 触发，跳过 05-01 全天及 05-02 00:00..00:02:30，保持整分网格落在 05-02 00:03:00Z
        String rateJson = calculator.serializeConfig(TriggerConfig.fixedRate(60_000L));
        long due = Instant.parse("2026-04-30T23:59:00Z").toEpochMilli();
        TriggerScheduleCalculator.ScheduleDecision rateDecision = calculator.evaluateDue(
                TriggerType.FIXED_RATE, rateJson, MisfirePolicy.IGNORE, 60_000L, due, due + 1_000L, eval);
        assertThat(rateDecision.dispatch()).isTrue();
        assertThat(rateDecision.nextFireAt()).isEqualTo(Instant.parse("2026-05-02T00:03:00Z").toEpochMilli());

        // 2. FIXED_DELAY 终态回填：23:59:30Z 完成 + 60s = 05-01 00:00:30Z（命中排除）-> 直跳解禁时刻 05-02 00:02:30Z
        String delayJson = calculator.serializeConfig(TriggerConfig.fixedDelay(60_000L));
        Long nextDelay = calculator.computeNextAfterCompletion(
                TriggerType.FIXED_DELAY, delayJson,
                Instant.parse("2026-04-30T23:59:30Z").toEpochMilli(), eval);
        assertThat(nextDelay).isEqualTo(Instant.parse("2026-05-02T00:02:30Z").toEpochMilli());

        // 3. previewCron 跳过 2026-05-01
        TriggerScheduleCalculator.CronPreviewBatch preview = calculator.previewCron(
                CronExpression.parse("0 0 9 * * *"),
                utc,
                Instant.parse("2026-04-30T00:00:00Z").toEpochMilli(),
                3,
                eval
        );
        assertThat(preview.truncated()).isFalse();
        assertThat(preview.times()).extracting(ZonedDateTime::toInstant).containsExactly(
                Instant.parse("2026-04-30T09:00:00Z"),
                Instant.parse("2026-05-02T09:00:00Z"),
                Instant.parse("2026-05-03T09:00:00Z")
        );
    }

    @Test
    void rejectsInvalidCalendarZoneAndRulesWithStructuredValidationCodes() {
        ZoneId utc = ZoneId.of("UTC");

        assertThatThrownBy(() -> ExclusionCalendarEvaluator.parseZoneId("Mars/Olympus"))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_INVALID_TIMEZONE);

        assertThatThrownBy(() -> ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of("2026-13-40"), List.of(), List.of(), List.of())))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_INVALID_CALENDAR_RULES);

        assertThatThrownBy(() -> ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of(),
                List.of(new ExclusionCalendarRules.DateTimeRange("2026-05-02T10:00:00Z", "2026-05-02T10:00:00Z")),
                List.of(), List.of())))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_INVALID_CALENDAR_RULES);

        assertThatThrownBy(() -> ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of(), List.of(), List.of("FUNDAY"), List.of())))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_INVALID_CALENDAR_RULES);

        assertThatThrownBy(() -> ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of(), List.of(), List.of(),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("09:00", "09:00")))))
                .isInstanceOf(JobValidationException.class)
                .extracting(ex -> ((JobValidationException) ex).errorCode())
                .isEqualTo(JobValidationException.CODE_INVALID_CALENDAR_RULES);
    }

    @Test
    void dstFallBackOverlapExitsDailyWindowEarlyAndPreservesLegalRepeatedWindow() {
        // America/New_York 2026-11-01 秋回：01:00..02:00 重复两次，06:00:00Z 瞬间墙钟从 02:00 EDT 回拨至 01:00 EST
        ZoneId ny = ZoneId.of("America/New_York");
        ExclusionCalendarEvaluator eval = ExclusionCalendarEvaluator.compile(ny, new ExclusionCalendarRules(
                List.of(), List.of(), List.of(),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("01:30", "02:30"))
        ));

        // 01:30 EDT (05:30Z) 命中窗口；到 06:00Z 回拨为 01:00 EST，脱离 [01:30, 02:30) 窗口 -> 必须提前在 06:00Z 结束，绝不吞掉 01:00~01:30 EST
        Instant edt0130 = Instant.parse("2026-11-01T05:30:00Z");
        Instant est0100 = Instant.parse("2026-11-01T06:00:00Z");
        Instant est0115 = Instant.parse("2026-11-01T06:15:00Z");
        assertThat(eval.isExcluded(edt0130)).isTrue();
        assertThat(eval.isExcluded(est0100)).isFalse();
        assertThat(eval.isExcluded(est0115)).isFalse();
        assertThat(eval.nextExclusionEnd(edt0130)).contains(est0100);

        // 每 15 分钟 Cron 从 05:20Z 预演：05:30/05:45 EDT 被排除，06:00/06:15 EST 合法命中，06:30~07:15 EST 被排除，07:30 EST 再次命中
        TriggerScheduleCalculator.CronPreviewBatch batch = calculator.previewCron(
                CronExpression.parse("0 */15 * * * *"),
                ny,
                Instant.parse("2026-11-01T05:20:00Z").toEpochMilli(),
                3,
                eval
        );
        assertThat(batch.truncated()).isFalse();
        assertThat(batch.times()).extracting(ZonedDateTime::toInstant).containsExactly(
                Instant.parse("2026-11-01T06:00:00Z"),
                Instant.parse("2026-11-01T06:15:00Z"),
                Instant.parse("2026-11-01T07:30:00Z")
        );

        // 跨午夜窗口 [01:30, 00:30) 同理在 06:00Z 回拨至 01:00 EST 时提前脱离排除区间
        ExclusionCalendarEvaluator overnightEval = ExclusionCalendarEvaluator.compile(ny, new ExclusionCalendarRules(
                List.of(), List.of(), List.of(),
                List.of(new ExclusionCalendarRules.DailyTimeWindow("01:30", "00:30"))
        ));
        assertThat(overnightEval.isExcluded(edt0130)).isTrue();
        assertThat(overnightEval.isExcluded(est0100)).isFalse();
        assertThat(overnightEval.nextExclusionEnd(edt0130)).contains(est0100);
    }

    @Test
    void parseRulesJsonRejectsUnknownKeysMalformedTypesAndPreviewReportsTruncated() {
        List<String> invalidPayloads = List.of(
                "{\"excludedDate\":[\"2026-05-01\"]}",
                "{\"excludedRanges\":[{\"from\":\"2026-05-01T00:00:00Z\",\"end\":\"2026-05-02T00:00:00Z\"}]}",
                "{\"excludedDailyWindows\":[{\"start\":\"02:00\",\"to\":\"04:00\"}]}",
                "{\"excludedDates\":\"2026-05-01\"}",
                "null",
                "[]"
        );
        for (String payload : invalidPayloads) {
            assertThatThrownBy(() -> ExclusionCalendarEvaluator.parseRulesJson(payload, codec))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_CALENDAR_RULES);
        }

        ZoneId utc = ZoneId.of("UTC");
        ExclusionCalendarEvaluator allWeek = ExclusionCalendarEvaluator.compile(utc, new ExclusionCalendarRules(
                List.of(), List.of(),
                List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"),
                List.of()
        ));
        TriggerScheduleCalculator.CronPreviewBatch truncated = calculator.previewCron(
                CronExpression.parse("0 0 9 * * *"),
                utc,
                Instant.parse("2026-05-01T00:00:00Z").toEpochMilli(),
                5,
                allWeek
        );
        assertThat(truncated.times()).isEmpty();
        assertThat(truncated.truncated()).isTrue();
    }
}
