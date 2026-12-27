package io.github.atengk.job.core.schedule;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RetryBackoffCalculator} 单元测试：验证指数退避、±20% 抖动边界与 1h 溢出封顶。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class RetryBackoffCalculatorTest {

    @Test
    void computesExponentialBackoffWithoutJitterAtMidpoint() {
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 1, () -> 0.5d)).isEqualTo(5_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 2, () -> 0.5d)).isEqualTo(10_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 3, () -> 0.5d)).isEqualTo(20_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 4, () -> 0.5d)).isEqualTo(40_000L);
    }

    @Test
    void appliesPlusMinusTwentyPercentJitterAndCapsAtOneHour() {
        assertThat(RetryBackoffCalculator.computeDelayMs(10_000L, 1, () -> 0.0d)).isEqualTo(8_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(10_000L, 1, () -> 1.0d)).isEqualTo(12_000L);

        // 大重试序号必须防溢出且封顶 1h（3_600_000ms）
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 30, () -> 0.0d)).isEqualTo(2_880_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 30, () -> 0.5d)).isEqualTo(3_600_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(5_000L, 100, () -> 1.0d)).isEqualTo(3_600_000L);
    }

    @Test
    void returnsZeroForNonPositiveBaseAndHandlesOutOfRangeRandom() {
        assertThat(RetryBackoffCalculator.computeDelayMs(0L, 2, () -> 0.8d)).isZero();
        assertThat(RetryBackoffCalculator.computeDelayMs(-100L, 2, () -> 0.8d)).isZero();
        assertThat(RetryBackoffCalculator.computeDelayMs(1_000L, 1, () -> Double.NaN)).isEqualTo(1_000L);
        assertThat(RetryBackoffCalculator.computeDelayMs(1_000L, 1, () -> -5.0d)).isEqualTo(800L);
        assertThat(RetryBackoffCalculator.computeDelayMs(1_000L, 1, () -> 5.0d)).isEqualTo(1_200L);
    }
}
