package io.github.atengk.job.core.id;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link UuidV7Generator} 的 RFC 9562 格式、跨毫秒有序性与同毫秒并发唯一性测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class UuidV7GeneratorTest {

    @Test
    void generatesValidRfc9562Version7AndVariant2() {
        Instant fixed = Instant.parse("2026-12-27T02:30:00.123Z");
        UuidV7Generator generator = new UuidV7Generator(Clock.fixed(fixed, ZoneOffset.UTC));

        String raw = generator.generate();
        UUID parsed = UUID.fromString(raw);

        assertThat(raw).hasSize(36).isEqualTo(raw.toLowerCase());
        assertThat(parsed.version()).isEqualTo(7);
        assertThat(parsed.variant()).isEqualTo(2);
        long encodedMillis = parsed.getMostSignificantBits() >>> 16;
        assertThat(encodedMillis).isEqualTo(fixed.toEpochMilli());
    }

    @Test
    void ordersMonotonicallyAcrossAdvancingMilliseconds() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-27T02:30:00.000Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        UuidV7Generator generator = new UuidV7Generator(clock);

        String first = generator.generate();
        now.set(Instant.parse("2026-12-27T02:30:00.001Z"));
        String second = generator.generate();
        now.set(Instant.parse("2026-12-27T02:30:05.500Z"));
        String third = generator.generate();

        assertThat(first).isLessThan(second);
        assertThat(second).isLessThan(third);
    }

    @Test
    void ordersMonotonicallyWithinSameMillisecond() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T02:30:00.000Z"), ZoneOffset.UTC);
        UuidV7Generator generator = new UuidV7Generator(clock);

        String prev = generator.generate();
        for (int i = 0; i < 200; i++) {
            String next = generator.generate();
            assertThat(next).isGreaterThan(prev);
            prev = next;
        }
    }

    @Test
    void producesUniqueIdsUnderConcurrentSameMillisecondCalls() throws InterruptedException {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T02:30:00.000Z"), ZoneOffset.UTC);
        UuidV7Generator generator = new UuidV7Generator(clock);

        int threads = 8;
        int perThread = 250;
        Set<String> ids = ConcurrentHashMap.newKeySet();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            ids.add(generator.generate());
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            start.countDown();
            done.await();
        } finally {
            pool.shutdownNow();
        }

        assertThat(ids).hasSize(threads * perThread);
    }
}
