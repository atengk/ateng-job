package io.github.atengk.job.core.schedule;

import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link TriggerScheduleCalculator} 的初始触发、四类触发类型与 {@link MisfirePolicy} 纯函数行为测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class TriggerScheduleCalculatorTest {

    private final TriggerScheduleCalculator calculator = new TriggerScheduleCalculator(new DefaultJobJsonCodec());

    @Test
    void computesInitialNextFireAtForAllFourTriggerTypes() {
        long now = Instant.parse("2026-12-27T01:00:00Z").toEpochMilli();

        // CRON（显式时区 Asia/Shanghai：01:00 UTC = 09:00 CST，每小时 30 分 -> 01:30 UTC）
        String cronJson = calculator.serializeConfig(TriggerConfig.cron("0 30 * * * *", ZoneId.of("Asia/Shanghai")));
        assertThat(calculator.computeInitialNextFireAt(TriggerType.CRON, cronJson, now))
                .isEqualTo(Instant.parse("2026-12-27T01:30:00Z").toEpochMilli());

        // FIXED_RATE 与 FIXED_DELAY 首次在 now + interval/delay 后触发
        String rateJson = calculator.serializeConfig(TriggerConfig.fixedRate(15_000L));
        assertThat(calculator.computeInitialNextFireAt(TriggerType.FIXED_RATE, rateJson, now))
                .isEqualTo(now + 15_000L);

        String delayJson = calculator.serializeConfig(TriggerConfig.fixedDelay(30_000L));
        assertThat(calculator.computeInitialNextFireAt(TriggerType.FIXED_DELAY, delayJson, now))
                .isEqualTo(now + 30_000L);

        // MANUAL 与 ONE_SHOT 不参与周期计划计算
        assertThat(calculator.computeInitialNextFireAt(TriggerType.MANUAL, "{}", now)).isNull();
        assertThat(calculator.computeInitialNextFireAt(TriggerType.ONE_SHOT, "{}", now)).isNull();
    }

    @Test
    void rejectsInvalidTriggerConfigurations() {
        long now = Instant.parse("2026-12-27T01:00:00Z").toEpochMilli();

        assertThatThrownBy(() -> TriggerConfig.fixedRate(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TriggerConfig.fixedDelay(-10L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.computeInitialNextFireAt(
                TriggerType.CRON, "{\"cron\":\"invalid-cron\",\"zoneId\":\"UTC\"}", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.computeInitialNextFireAt(
                TriggerType.CRON, "{\"cron\":\"0 0 * * * *\",\"zoneId\":\"Mars/Olympus\"}", now))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void evaluatesMisfireIgnoreAndFireOnceAndWithinThreshold() {
        String cronJson = calculator.serializeConfig(TriggerConfig.cron("0 * * * * *", ZoneId.of("UTC")));
        long scheduled = Instant.parse("2026-12-27T01:00:00Z").toEpochMilli();
        long threshold = 60_000L;

        // 1. 延迟 30s <= 60s 阈值：即使策略为 IGNORE 也应正常派发
        long withinNow = scheduled + 30_000L;
        TriggerScheduleCalculator.ScheduleDecision normal = calculator.evaluateDue(
                TriggerType.CRON, cronJson, MisfirePolicy.IGNORE, threshold, scheduled, withinNow);
        assertThat(normal.dispatch()).isTrue();
        assertThat(normal.scheduledAt()).isEqualTo(scheduled);
        assertThat(normal.nextFireAt()).isEqualTo(Instant.parse("2026-12-27T01:01:00Z").toEpochMilli());

        // 1b. 恰好延迟等于阈值 60s（仍属未超阈值）：应保留紧随其后的下一整点 01:01:00 而非静默跳槽至 01:02:00
        long exactBoundary = scheduled + 60_000L;
        TriggerScheduleCalculator.ScheduleDecision boundary = calculator.evaluateDue(
                TriggerType.CRON, cronJson, MisfirePolicy.IGNORE, threshold, scheduled, exactBoundary);
        assertThat(boundary.dispatch()).isTrue();
        assertThat(boundary.scheduledAt()).isEqualTo(scheduled);
        assertThat(boundary.nextFireAt()).isEqualTo(Instant.parse("2026-12-27T01:01:00Z").toEpochMilli());

        // 2. 延迟 270s > 60s 阈值 + IGNORE：不派发，直接推进至未来首次触发（01:05:00）
        long lateNow = scheduled + 270_000L; // 01:04:30
        long expectedFuture = Instant.parse("2026-12-27T01:05:00Z").toEpochMilli();
        TriggerScheduleCalculator.ScheduleDecision ignored = calculator.evaluateDue(
                TriggerType.CRON, cronJson, MisfirePolicy.IGNORE, threshold, scheduled, lateNow);
        assertThat(ignored.dispatch()).isFalse();
        assertThat(ignored.nextFireAt()).isEqualTo(expectedFuture);

        // 3. 延迟 270s > 60s 阈值 + FIRE_ONCE：合并补发一次（scheduledAt = now）并推进至未来首次触发
        TriggerScheduleCalculator.ScheduleDecision firedOnce = calculator.evaluateDue(
                TriggerType.CRON, cronJson, MisfirePolicy.FIRE_ONCE, threshold, scheduled, lateNow);
        assertThat(firedOnce.dispatch()).isTrue();
        assertThat(firedOnce.scheduledAt()).isEqualTo(lateNow);
        assertThat(firedOnce.nextFireAt()).isEqualTo(expectedFuture);
    }

    @Test
    void clearsNextFireAtOnFixedDelayDispatchAndRecomputesAfterCompletion() {
        String delayJson = calculator.serializeConfig(TriggerConfig.fixedDelay(45_000L));
        long scheduled = Instant.parse("2026-12-27T01:00:00Z").toEpochMilli();
        long now = scheduled + 5_000L;

        TriggerScheduleCalculator.ScheduleDecision dispatched = calculator.evaluateDue(
                TriggerType.FIXED_DELAY, delayJson, MisfirePolicy.IGNORE, 60_000L, scheduled, now);
        assertThat(dispatched.dispatch()).isTrue();
        assertThat(dispatched.nextFireAt()).isNull();

        long finishedAt = now + 20_000L;
        assertThat(calculator.computeNextAfterCompletion(TriggerType.FIXED_DELAY, delayJson, finishedAt))
                .isEqualTo(finishedAt + 45_000L);
        assertThat(calculator.computeNextAfterCompletion(TriggerType.FIXED_RATE, delayJson, finishedAt))
                .isNull();

        // 超过漏跑阈值时：IGNORE 跳过并推进至 now + delayMs；FIRE_ONCE 立即补发并置空 nextFireAt
        long lateNow = scheduled + 120_000L;
        TriggerScheduleCalculator.ScheduleDecision delayIgnored = calculator.evaluateDue(
                TriggerType.FIXED_DELAY, delayJson, MisfirePolicy.IGNORE, 60_000L, scheduled, lateNow);
        assertThat(delayIgnored.dispatch()).isFalse();
        assertThat(delayIgnored.nextFireAt()).isEqualTo(lateNow + 45_000L);

        TriggerScheduleCalculator.ScheduleDecision delayFiredOnce = calculator.evaluateDue(
                TriggerType.FIXED_DELAY, delayJson, MisfirePolicy.FIRE_ONCE, 60_000L, scheduled, lateNow);
        assertThat(delayFiredOnce.dispatch()).isTrue();
        assertThat(delayFiredOnce.scheduledAt()).isEqualTo(lateNow);
        assertThat(delayFiredOnce.nextFireAt()).isNull();
    }

    @Test
    void advancesFixedRateToFutureSlotWithoutBurstWhenMisfired() {
        String rateJson = calculator.serializeConfig(TriggerConfig.fixedRate(10_000L));
        long scheduled = Instant.parse("2026-12-27T01:00:00Z").toEpochMilli();
        long lateNow = scheduled + 75_000L; // 错过 7 个周期

        TriggerScheduleCalculator.ScheduleDecision ignored = calculator.evaluateDue(
                TriggerType.FIXED_RATE, rateJson, MisfirePolicy.IGNORE, 60_000L, scheduled, lateNow);
        assertThat(ignored.dispatch()).isFalse();
        assertThat(ignored.nextFireAt()).isEqualTo(scheduled + 80_000L);

        TriggerScheduleCalculator.ScheduleDecision firedOnce = calculator.evaluateDue(
                TriggerType.FIXED_RATE, rateJson, MisfirePolicy.FIRE_ONCE, 60_000L, scheduled, lateNow);
        assertThat(firedOnce.dispatch()).isTrue();
        assertThat(firedOnce.scheduledAt()).isEqualTo(lateNow);
        assertThat(firedOnce.nextFireAt()).isEqualTo(scheduled + 80_000L);
    }
}
