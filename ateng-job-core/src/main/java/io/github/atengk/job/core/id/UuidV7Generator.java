package io.github.atengk.job.core.id;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 依据 RFC 9562 生成时间有序的 UUIDv7（{@code VARCHAR(36)}）主键。
 *
 * <p>采用 48 位 UTC 毫秒时间戳、4 位版本号 {@code 7}、12 位同毫秒单调递增序列（{@code rand_a}）、
 * 2 位变体位 {@code 10} 与 62 位随机熵（{@code rand_b}）。使用 {@link ReentrantLock} 保护同毫秒序列，
 * 避免使用 {@code synchronized} 导致 JDK 21 虚拟线程 Carrier Pinning。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class UuidV7Generator {

    private static final int MAX_SEQUENCE = 0x0FFF;

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final ReentrantLock lock = new ReentrantLock();

    private long lastTimestampMs = -1L;
    private int lastSequence = 0;

    public UuidV7Generator() {
        this(Clock.systemUTC());
    }

    public UuidV7Generator(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 生成小写标准 36 字符 UUIDv7 字符串。
     *
     * @return 时间有序且同毫秒单调递增的 UUIDv7
     */
    public String generate() {
        long timestampMs;
        int sequence;
        lock.lock();
        try {
            long currentMs = clock.millis();
            if (currentMs > lastTimestampMs) {
                timestampMs = currentMs;
                // 新毫秒内从低位随机起点启动，减少并发冲突并保留 12 位充足递增余量
                sequence = random.nextInt(1 << 10);
            } else {
                // 时钟未推进或发生回拨时，沿用逻辑时间戳单调递增序列
                timestampMs = lastTimestampMs;
                sequence = lastSequence + 1;
                if (sequence > MAX_SEQUENCE) {
                    timestampMs = lastTimestampMs + 1L;
                    sequence = 0;
                }
            }
            lastTimestampMs = timestampMs;
            lastSequence = sequence;
        } finally {
            lock.unlock();
        }

        long msb = ((timestampMs & 0x0000_FFFF_FFFF_FFFFL) << 16)
                | (0x7L << 12)
                | (sequence & 0x0FFFL);
        long lsb = (random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(msb, lsb).toString();
    }
}
