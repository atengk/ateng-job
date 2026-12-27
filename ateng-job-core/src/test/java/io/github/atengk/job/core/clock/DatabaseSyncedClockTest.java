package io.github.atengk.job.core.clock;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DatabaseSyncedClock} 单元测试：验证初始校准、半 RTT 补偿、异常跳变拦截与连续确认、
 * 查库失败回退、{@code withZone} 共享视图与后台线程生命周期。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class DatabaseSyncedClockTest {

    @Test
    void calibratesAgainstDbTimeWithHalfRttAndTracksOffset() {
        AtomicLong nano = new AtomicLong(1_000_000_000L);
        AtomicLong localMs = new AtomicLong(1_000_000L);
        AtomicLong dbMs = new AtomicLong(1_005_000L);

        DatabaseTimeSource source = () -> {
            // 模拟查库耗时 100ms（半 RTT = 50ms）
            nano.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
            return dbMs.get();
        };

        try (DatabaseSyncedClock clock = DatabaseSyncedClock.builder(source)
                .nanoTimeSupplier(nano::get)
                .localEpochMillisSupplier(localMs::get)
                .build()) {
            assertThat(clock.isCalibrated()).isTrue();
            // 校准完成时 t1 - mid = 50ms
            assertThat(clock.millis()).isEqualTo(1_005_050L);
            assertThat(clock.currentOffsetMillis()).isEqualTo(5_000L);

            // 推进单调时钟 2s：无锁线性推进
            nano.addAndGet(TimeUnit.SECONDS.toNanos(2));
            assertThat(clock.millis()).isEqualTo(1_007_050L);

            // 正常微小漂移（+300ms <= 5m）应立即接受
            dbMs.set(1_007_400L);
            assertThat(clock.syncNow()).isTrue();
            assertThat(clock.rejectedJumpCount()).isZero();
            assertThat(clock.millis()).isEqualTo(1_007_450L);
        }
    }

    @Test
    void rejectsTransientJumpAndAcceptsAfterThreeConsecutiveConfirmations() {
        AtomicLong nano = new AtomicLong(10_000_000_000L);
        AtomicLong localMs = new AtomicLong(2_000_000L);
        AtomicLong dbMs = new AtomicLong(2_000_000L);

        try (DatabaseSyncedClock clock = DatabaseSyncedClock.builder(dbMs::get)
                .maxJumpThreshold(Duration.ofMinutes(5))
                .consecutiveJumpConfirmations(3)
                .nanoTimeSupplier(nano::get)
                .localEpochMillisSupplier(localMs::get)
                .build()) {
            assertThat(clock.millis()).isEqualTo(2_000_000L);

            // 单次向前跳变 +10m：拒绝并保留原基线
            dbMs.set(2_600_000L);
            assertThat(clock.syncNow()).isFalse();
            assertThat(clock.rejectedJumpCount()).isEqualTo(1L);
            assertThat(clock.millis()).isEqualTo(2_000_000L);

            // 再次同窗口采样：第 2/3 次，仍拒绝
            nano.addAndGet(TimeUnit.SECONDS.toNanos(1));
            dbMs.set(2_601_000L);
            assertThat(clock.syncNow()).isFalse();
            assertThat(clock.rejectedJumpCount()).isEqualTo(2L);
            assertThat(clock.millis()).isEqualTo(2_001_000L);

            // 中途出现另一个大幅不同窗口：重置候选计数为 1
            nano.addAndGet(TimeUnit.SECONDS.toNanos(1));
            dbMs.set(3_600_000L);
            assertThat(clock.syncNow()).isFalse();
            assertThat(clock.rejectedJumpCount()).isEqualTo(3L);

            // 连续 3 次落在 3_600_000 窗口：第 2 次仍拒，第 3 次接受新基线
            nano.addAndGet(TimeUnit.SECONDS.toNanos(1));
            dbMs.set(3_601_000L);
            assertThat(clock.syncNow()).isFalse();
            nano.addAndGet(TimeUnit.SECONDS.toNanos(1));
            dbMs.set(3_602_000L);
            assertThat(clock.syncNow()).isTrue();
            assertThat(clock.millis()).isEqualTo(3_602_000L);
        }
    }

    @Test
    void fallsBackToLocalTimeWhenInitialSyncFailsAndSharesStateViaWithZone() {
        AtomicLong nano = new AtomicLong(0L);
        AtomicLong localMs = new AtomicLong(5_000_000L);
        AtomicReference<RuntimeException> error = new AtomicReference<>(new IllegalStateException("db-down"));
        AtomicLong dbMs = new AtomicLong(5_010_000L);

        DatabaseTimeSource flaky = () -> {
            RuntimeException ex = error.get();
            if (ex != null) {
                throw ex;
            }
            return dbMs.get();
        };

        try (DatabaseSyncedClock clock = DatabaseSyncedClock.builder(flaky)
                .nanoTimeSupplier(nano::get)
                .localEpochMillisSupplier(localMs::get)
                .build()) {
            assertThat(clock.isCalibrated()).isFalse();
            assertThat(clock.millis()).isEqualTo(5_000_000L);

            Clock shanghai = clock.withZone(ZoneId.of("Asia/Shanghai"));
            assertThat(shanghai.getZone()).isEqualTo(ZoneId.of("Asia/Shanghai"));

            // 恢复数据库后首次成功校准直接建立真源基线
            error.set(null);
            assertThat(clock.syncNow()).isTrue();
            assertThat(clock.isCalibrated()).isTrue();
            assertThat(shanghai.millis()).isEqualTo(5_010_000L);

            // 后续查库异常仍保持既有基线
            error.set(new IllegalStateException("transient-down"));
            assertThat(clock.syncNow()).isFalse();
            assertThat(clock.millis()).isEqualTo(5_010_000L);
        }
    }

    @Test
    void startsAndStopsPeriodicBackgroundCalibrationCleanly() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        DatabaseTimeSource source = () -> {
            calls.incrementAndGet();
            return 1_700_000_000_000L;
        };

        try (DatabaseSyncedClock clock = DatabaseSyncedClock.builder(source)
                .syncInterval(Duration.ofMillis(20))
                .build()) {
            assertThat(calls.get()).isEqualTo(1);
            clock.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (calls.get() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(15);
            }
            assertThat(calls.get()).isGreaterThanOrEqualTo(3);
        }
    }
}
