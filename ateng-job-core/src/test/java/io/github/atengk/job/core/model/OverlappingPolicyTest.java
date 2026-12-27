package io.github.atengk.job.core.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OverlappingPolicy} 并发配额与 {@link ExecutionEvent} 向后兼容性单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class OverlappingPolicyTest {

    @Test
    void enforcesSingleSlotForNonConcurrentPoliciesAndMaxConcurrencyForConcurrent() {
        assertThat(OverlappingPolicy.SKIP.effectiveConcurrencyLimit(0)).isEqualTo(1);
        assertThat(OverlappingPolicy.SKIP.effectiveConcurrencyLimit(8)).isEqualTo(1);
        assertThat(OverlappingPolicy.QUEUE.effectiveConcurrencyLimit(0)).isEqualTo(1);
        assertThat(OverlappingPolicy.QUEUE.effectiveConcurrencyLimit(5)).isEqualTo(1);
        assertThat(OverlappingPolicy.CANCEL_PREVIOUS.effectiveConcurrencyLimit(0)).isEqualTo(1);
        assertThat(OverlappingPolicy.CANCEL_PREVIOUS.effectiveConcurrencyLimit(4)).isEqualTo(1);

        assertThat(OverlappingPolicy.CONCURRENT.effectiveConcurrencyLimit(0)).isZero();
        assertThat(OverlappingPolicy.CONCURRENT.effectiveConcurrencyLimit(-3)).isZero();
        assertThat(OverlappingPolicy.CONCURRENT.effectiveConcurrencyLimit(3)).isEqualTo(3);
    }

    @Test
    void preservesElevenArgExecutionEventConstructorDefaults() {
        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.EXECUTION_SUCCEEDED,
                "exec-1",
                "default",
                "job-1",
                "default",
                "job-1",
                1,
                1_000L,
                "ok",
                null,
                null
        );
        assertThat(event.consecutiveFailures()).isZero();
        assertThat(event.suppressedAlertCount()).isZero();
    }
}
