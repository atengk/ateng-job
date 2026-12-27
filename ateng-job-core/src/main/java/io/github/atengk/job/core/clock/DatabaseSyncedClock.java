package io.github.atengk.job.core.clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 基于数据库服务端时间周期校准的分布式单调时钟，消除多节点 NTP 漂移。
 *
 * <p>读取路径无锁直读 {@code volatile CalibrationState} 并结合单调 {@code nanoTime} 推进；
 * 校准路径使用 {@link ReentrantLock} 串行化并通过半 RTT 折中补偿查库延迟。
 * 若采样与预期时间偏差超过 {@code maxJumpThreshold}，需连续命中 {@code consecutiveJumpConfirmations}
 * 次同窗口采样才会接受新基线，否则拒绝单次异常跳变以防止误触发批量租约过期或漏跑。
 * 全程零 {@code synchronized}，原生兼容 JDK 21/25 虚拟线程。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class DatabaseSyncedClock extends Clock implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DatabaseSyncedClock.class);

    public static final Duration DEFAULT_SYNC_INTERVAL = Duration.ofSeconds(60);
    public static final Duration DEFAULT_MAX_JUMP_THRESHOLD = Duration.ofMinutes(5);
    public static final int DEFAULT_CONSECUTIVE_JUMP_CONFIRMATIONS = 3;

    private final DatabaseTimeSource timeSource;
    private final ZoneId zone;
    private final Duration syncInterval;
    private final long maxJumpThresholdMs;
    private final int consecutiveJumpConfirmations;
    private final LongSupplier nanoTimeSupplier;
    private final LongSupplier localEpochMillisSupplier;

    private final ReentrantLock syncLock = new ReentrantLock();
    private final ReentrantLock loopLock = new ReentrantLock();
    private final Condition stopCondition = loopLock.newCondition();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong currentOffsetMillis = new AtomicLong(0L);
    private final AtomicLong rejectedJumpCount = new AtomicLong(0L);

    private volatile CalibrationState state;
    private volatile Thread syncThread;

    // 以下跳变候选状态仅在 syncLock 保护下读写
    private int pendingJumpCount = 0;
    private long pendingJumpBaseDbMillis = 0L;
    private long pendingJumpBaseNano = 0L;

    private DatabaseSyncedClock(Builder builder) {
        this.timeSource = Objects.requireNonNull(builder.timeSource, "timeSource 不能为空");
        this.zone = Objects.requireNonNull(builder.zone, "zone 不能为空");
        this.syncInterval = Objects.requireNonNull(builder.syncInterval, "syncInterval 不能为空");
        Objects.requireNonNull(builder.maxJumpThreshold, "maxJumpThreshold 不能为空");
        if (syncInterval.isZero() || syncInterval.isNegative()) {
            throw new IllegalArgumentException("syncInterval 必须为正数");
        }
        if (builder.maxJumpThreshold.isNegative()) {
            throw new IllegalArgumentException("maxJumpThreshold 不能为负数");
        }
        if (builder.consecutiveJumpConfirmations < 1) {
            throw new IllegalArgumentException("consecutiveJumpConfirmations 必须大于等于 1");
        }
        this.maxJumpThresholdMs = builder.maxJumpThreshold.toMillis();
        this.consecutiveJumpConfirmations = builder.consecutiveJumpConfirmations;
        this.nanoTimeSupplier = Objects.requireNonNull(builder.nanoTimeSupplier, "nanoTimeSupplier 不能为空");
        this.localEpochMillisSupplier = Objects.requireNonNull(
                builder.localEpochMillisSupplier, "localEpochMillisSupplier 不能为空");

        // 构造期先以本地时钟建立未初始化回退基线，随后立即尝试首次校准
        this.state = new CalibrationState(localEpochMillisSupplier.getAsLong(), nanoTimeSupplier.getAsLong(), false);
        syncNow();
    }

    public static Builder builder(DatabaseTimeSource timeSource) {
        return new Builder(timeSource);
    }

    /**
     * 启动后台周期校准守护线程（幂等）。
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(this::runSyncLoop, "ateng-job-db-clock");
        thread.setDaemon(true);
        this.syncThread = thread;
        thread.start();
    }

    /**
     * 立即执行一次数据库时间校准。
     *
     * @return 成功接受新基线返回 {@code true}；查库失败、返回值非法或被异常跳变保护拒绝返回 {@code false}
     */
    public boolean syncNow() {
        syncLock.lock();
        try {
            long t0 = nanoTimeSupplier.getAsLong();
            long dbMillis;
            try {
                dbMillis = timeSource.currentTimeMillis();
            } catch (RuntimeException ex) {
                log.warn("ateng-job 数据库时钟校准失败，继续沿用上次有效基线", ex);
                return false;
            }
            long t1 = nanoTimeSupplier.getAsLong();
            if (dbMillis <= 0L) {
                log.warn("ateng-job 数据库时钟返回非法时间戳 {}，已忽略本次校准", dbMillis);
                return false;
            }

            long rttNanos = Math.max(0L, t1 - t0);
            long midNano = t0 + rttNanos / 2L;
            CalibrationState current = this.state;

            // 首次成功校准直接建立真源基线，不触发跳变拦截
            if (!current.initialized()) {
                applyBaseline(dbMillis, midNano);
                return true;
            }

            long expectedMillis = current.millisAt(midNano);
            if (!exceedsThreshold(dbMillis, expectedMillis)) {
                applyBaseline(dbMillis, midNano);
                return true;
            }

            // 异常跳变保护：连续 N 次落在同一新窗口才确认发生真实时钟调整（如运维校时）
            if (pendingJumpCount > 0) {
                long elapsedCandidateMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, midNano - pendingJumpBaseNano));
                long expectedCandidate = pendingJumpBaseDbMillis + elapsedCandidateMs;
                pendingJumpCount = exceedsThreshold(dbMillis, expectedCandidate) ? 1 : pendingJumpCount + 1;
            } else {
                pendingJumpCount = 1;
            }
            pendingJumpBaseDbMillis = dbMillis;
            pendingJumpBaseNano = midNano;

            if (pendingJumpCount < consecutiveJumpConfirmations) {
                rejectedJumpCount.incrementAndGet();
                log.warn("ateng-job 检测到异常数据库时钟跳变并已暂拒: dbMillis={}, expectedMillis={}, thresholdMs={}, confirmations={}/{}",
                        dbMillis, expectedMillis, maxJumpThresholdMs, pendingJumpCount, consecutiveJumpConfirmations);
                return false;
            }

            log.warn("ateng-job 异常数据库时钟跳变已连续确认 {} 次，接受新基线: dbMillis={}",
                    pendingJumpCount, dbMillis);
            applyBaseline(dbMillis, midNano);
            return true;
        } finally {
            syncLock.unlock();
        }
    }

    /**
     * 最近一次成功校准的数据库时间相对本地系统时间的偏移量（毫秒）。
     *
     * @return {@code dbMillis - localMillis}
     */
    public long currentOffsetMillis() {
        return currentOffsetMillis.get();
    }

    /**
     * 累计被跳变保护拒绝的异常采样次数。
     *
     * @return 拒绝次数
     */
    public long rejectedJumpCount() {
        return rejectedJumpCount.get();
    }

    /**
     * 是否已完成至少一次有效的数据库时间校准。
     *
     * @return 已校准返回 {@code true}
     */
    public boolean isCalibrated() {
        return state.initialized();
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId targetZone) {
        Objects.requireNonNull(targetZone, "zone 不能为空");
        if (targetZone.equals(this.zone)) {
            return this;
        }
        return new ZonedClockView(this, targetZone);
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(millis());
    }

    @Override
    public long millis() {
        return state.millisAt(nanoTimeSupplier.getAsLong());
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        loopLock.lock();
        try {
            stopCondition.signalAll();
        } finally {
            loopLock.unlock();
        }
        Thread thread = this.syncThread;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void runSyncLoop() {
        long intervalMs = Math.max(1L, syncInterval.toMillis());
        while (running.get()) {
            awaitInterval(intervalMs);
            if (!running.get()) {
                break;
            }
            syncNow();
        }
    }

    private void awaitInterval(long intervalMs) {
        loopLock.lock();
        try {
            if (running.get()) {
                stopCondition.await(intervalMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            if (!running.get()) {
                Thread.currentThread().interrupt();
            }
        } finally {
            loopLock.unlock();
        }
    }

    private void applyBaseline(long dbMillis, long midNano) {
        this.state = new CalibrationState(dbMillis, midNano, true);
        this.currentOffsetMillis.set(dbMillis - localEpochMillisSupplier.getAsLong());
        this.pendingJumpCount = 0;
        this.pendingJumpBaseDbMillis = 0L;
        this.pendingJumpBaseNano = 0L;
    }

    private boolean exceedsThreshold(long actualMillis, long expectedMillis) {
        long diff = actualMillis - expectedMillis;
        return diff == Long.MIN_VALUE || Math.abs(diff) > maxJumpThresholdMs;
    }

    private record CalibrationState(long baseDbMillis, long baseNano, boolean initialized) {
        long millisAt(long nowNano) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNano - baseNano));
            return baseDbMillis + elapsedMs;
        }
    }

    private static final class ZonedClockView extends Clock {
        private final DatabaseSyncedClock delegate;
        private final ZoneId zone;

        private ZonedClockView(DatabaseSyncedClock delegate, ZoneId zone) {
            this.delegate = delegate;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId targetZone) {
            return delegate.withZone(targetZone);
        }

        @Override
        public Instant instant() {
            return delegate.instant();
        }

        @Override
        public long millis() {
            return delegate.millis();
        }
    }

    public static final class Builder {
        private final DatabaseTimeSource timeSource;
        private ZoneId zone = ZoneOffset.UTC;
        private Duration syncInterval = DEFAULT_SYNC_INTERVAL;
        private Duration maxJumpThreshold = DEFAULT_MAX_JUMP_THRESHOLD;
        private int consecutiveJumpConfirmations = DEFAULT_CONSECUTIVE_JUMP_CONFIRMATIONS;
        private LongSupplier nanoTimeSupplier = System::nanoTime;
        private LongSupplier localEpochMillisSupplier = System::currentTimeMillis;

        private Builder(DatabaseTimeSource timeSource) {
            this.timeSource = Objects.requireNonNull(timeSource, "timeSource 不能为空");
        }

        public Builder zone(ZoneId zone) {
            this.zone = zone;
            return this;
        }

        public Builder syncInterval(Duration syncInterval) {
            this.syncInterval = syncInterval;
            return this;
        }

        public Builder maxJumpThreshold(Duration maxJumpThreshold) {
            this.maxJumpThreshold = maxJumpThreshold;
            return this;
        }

        public Builder consecutiveJumpConfirmations(int consecutiveJumpConfirmations) {
            this.consecutiveJumpConfirmations = consecutiveJumpConfirmations;
            return this;
        }

        public Builder nanoTimeSupplier(LongSupplier nanoTimeSupplier) {
            this.nanoTimeSupplier = nanoTimeSupplier;
            return this;
        }

        public Builder localEpochMillisSupplier(LongSupplier localEpochMillisSupplier) {
            this.localEpochMillisSupplier = localEpochMillisSupplier;
            return this;
        }

        public DatabaseSyncedClock build() {
            return new DatabaseSyncedClock(this);
        }
    }
}
