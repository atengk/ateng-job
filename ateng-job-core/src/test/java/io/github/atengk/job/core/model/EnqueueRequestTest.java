package io.github.atengk.job.core.model;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link EnqueueRequest} 参数约束与向后兼容性单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class EnqueueRequestTest {

    @Test
    void supportsOneShotBuilderAndDefaultValues() {
        EnqueueRequest request = EnqueueRequest.builder("order-timeout")
                .delay(Duration.ofMinutes(30))
                .bizKey("order-1")
                .params("payload")
                .build();

        assertThat(request.tenantId()).isEqualTo(TenantScope.DEFAULT_ID);
        assertThat(request.definitionKey()).isEqualTo("order-timeout");
        assertThat(request.delay()).isEqualTo(Duration.ofMinutes(30));
        assertThat(request.scheduledAt()).isNull();
        assertThat(request.triggerSource()).isEqualTo(TriggerSource.ONE_SHOT);
        assertThat(request.conflictPolicy()).isEqualTo(BizKeyConflictPolicy.IGNORE_EXISTING);
    }

    @Test
    void preservesBackwardCompatibleSevenArgConstructor() {
        long at = Instant.parse("2026-12-27T08:00:00Z").toEpochMilli();
        EnqueueRequest request = new EnqueueRequest(
                null, "demo", "p", at, "biz-1", "alice", null);

        assertThat(request.tenantId()).isEqualTo(TenantScope.DEFAULT_ID);
        assertThat(request.scheduledAt()).isEqualTo(at);
        assertThat(request.delay()).isNull();
        assertThat(request.triggerSource()).isEqualTo(TriggerSource.MANUAL);
        assertThat(request.conflictPolicy()).isEqualTo(BizKeyConflictPolicy.IGNORE_EXISTING);
    }

    @Test
    void rejectsNegativeDelayAndMutualExclusionWithScheduledAt() {
        assertThatThrownBy(() -> EnqueueRequest.builder("demo")
                .delay(Duration.ofSeconds(-1))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("delay");

        assertThatThrownBy(() -> EnqueueRequest.builder("demo")
                .scheduledAt(1_000L)
                .delay(Duration.ofSeconds(10))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scheduledAt");
    }
}
