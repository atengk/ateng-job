package io.github.atengk.job.core.schedule;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * 业务异常指数退避与 ±20% 抖动计算器。
 *
 * <p>公式：{@code min(1h, baseBackoffMs * 2^(retryNumber - 1)) * (1 ± 20%)}，
 * 全程防长整型移位与乘法溢出，确保极端重试次数下稳定封顶 1 小时。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class RetryBackoffCalculator {

    public static final long MAX_BACKOFF_MS = 3_600_000L;
    public static final double JITTER_RATIO = 0.20d;

    private RetryBackoffCalculator() {
    }

    /**
     * 使用线程安全随机源计算下一次业务重试的退避延迟（毫秒）。
     *
     * @param baseBackoffMs 基准退避毫秒数（{@code <= 0} 时直接返回 0）
     * @param attemptNumber 1-based 退避序号（首次重试传 1，第二次传 2，依此类推）
     * @return 含 ±20% 抖动且不超过 1 小时的非负延迟毫秒数
     */
    public static long computeDelayMs(long baseBackoffMs, int attemptNumber) {
        return computeDelayMs(baseBackoffMs, attemptNumber, () -> ThreadLocalRandom.current().nextDouble());
    }

    /**
     * 使用可注入 {@code [0, 1]} 均匀随机源计算退避延迟（供确定性单测使用）。
     *
     * @param baseBackoffMs 基准退避毫秒数（{@code <= 0} 时直接返回 0）
     * @param attemptNumber 1-based 退避序号
     * @param randomUnit    返回 {@code [0.0, 1.0]} 区间样本的随机源
     * @return 含 ±20% 抖动且裁剪至 {@code [0, 3_600_000]} 的延迟毫秒数
     */
    public static long computeDelayMs(long baseBackoffMs, int attemptNumber, DoubleSupplier randomUnit) {
        Objects.requireNonNull(randomUnit, "randomUnit 不能为空");
        if (baseBackoffMs <= 0L) {
            return 0L;
        }
        int exponent = Math.max(0, attemptNumber - 1);
        long raw = Math.min(baseBackoffMs, MAX_BACKOFF_MS);
        for (int i = 0; i < exponent && raw < MAX_BACKOFF_MS; i++) {
            raw = raw > MAX_BACKOFF_MS / 2L ? MAX_BACKOFF_MS : raw * 2L;
        }
        double u = randomUnit.getAsDouble();
        double clamped = Double.isNaN(u) ? 0.5d : Math.max(0.0d, Math.min(1.0d, u));
        double factor = (1.0d - JITTER_RATIO) + (2.0d * JITTER_RATIO * clamped);
        long jittered = Math.round(raw * factor);
        return Math.max(0L, Math.min(MAX_BACKOFF_MS, jittered));
    }
}
