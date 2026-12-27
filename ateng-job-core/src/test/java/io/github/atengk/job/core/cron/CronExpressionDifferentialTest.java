package io.github.atengk.job.core.cron;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 以 Spring {@link org.springframework.scheduling.support.CronExpression} 为真源的对拍测试。
 *
 * <p>覆盖闰年、月末、跨年、多时区夏令时（春跳与秋回）及 600 条随机合法 6 位 Cron 表达式。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
class CronExpressionDifferentialTest {

    @Test
    void matchesSpringAcrossLeapYearsMonthEndsAndYearBoundaries() {
        List<String> expressions = List.of(
                "0 0 0 29 2 *",
                "0 0 12 31 * *",
                "59 59 23 31 12 *",
                "0 15 10 L * ?",
                "0 30 8 LW * ?",
                "0 0 9 L-3 * ?",
                "0 0 9 1W * ?",
                "0 0 9 15W * ?",
                "0 0 9 31W * ?",
                "0 0 18 ? * 5L",
                "0 0 18 ? * 7L",
                "0 0 10 ? * MON#1",
                "0 0 10 ? * FRI#3",
                "0 0 10 ? * SUN#5",
                "0 0 0 * * 0",
                "0 0 0 * * 7",
                "0 0 0 * * 5-7",
                "0 0 0 * * MON-SUN",
                "*/15 0/10 8-18/2 1-28/5 JAN-DEC MON-FRI",
                "@yearly",
                "@monthly",
                "@weekly",
                "@daily",
                "@hourly"
        );
        List<ZonedDateTime> starts = List.of(
                ZonedDateTime.of(2024, 2, 28, 23, 59, 50, 0, ZoneId.of("UTC")),
                ZonedDateTime.of(2025, 12, 31, 23, 59, 0, 0, ZoneId.of("UTC")),
                ZonedDateTime.of(2026, 1, 30, 8, 29, 59, 0, ZoneId.of("Asia/Shanghai")),
                ZonedDateTime.of(2028, 2, 28, 0, 0, 0, 0, ZoneId.of("UTC"))
        );

        for (String expr : expressions) {
            for (ZonedDateTime start : starts) {
                assertNextSequenceMatchesSpring(expr, start, 12);
            }
        }
    }

    @Test
    void matchesSpringAcrossMultipleTimeZonesAndDstTransitions() {
        List<String> expressions = List.of(
                "0 30 1 * * *",
                "0 30 2 * * *",
                "0 0 * * * *",
                "0 45 2 * * SUN",
                "0 0 3 * * *"
        );
        List<ZonedDateTime> dstStarts = List.of(
                // 美东春跳（2026-03-08 02:00 -> 03:00）与秋回（2026-11-01 02:00 -> 01:00）
                ZonedDateTime.of(2026, 3, 7, 23, 30, 0, 0, ZoneId.of("America/New_York")),
                ZonedDateTime.of(2026, 10, 31, 23, 30, 0, 0, ZoneId.of("America/New_York")),
                // 欧洲柏林春跳（2026-03-29）与秋回（2026-10-25）
                ZonedDateTime.of(2026, 3, 28, 23, 30, 0, 0, ZoneId.of("Europe/Berlin")),
                ZonedDateTime.of(2026, 10, 24, 23, 30, 0, 0, ZoneId.of("Europe/Berlin")),
                // 南半球悉尼秋回（2026-04-05）与春跳（2026-10-04）
                ZonedDateTime.of(2026, 4, 4, 23, 30, 0, 0, ZoneId.of("Australia/Sydney")),
                ZonedDateTime.of(2026, 10, 3, 23, 30, 0, 0, ZoneId.of("Australia/Sydney")),
                // 无夏令时参考区
                ZonedDateTime.of(2026, 3, 7, 23, 30, 0, 0, ZoneId.of("Asia/Shanghai")),
                ZonedDateTime.of(2026, 10, 31, 23, 30, 0, 0, ZoneId.of("UTC"))
        );

        for (String expr : expressions) {
            for (ZonedDateTime start : dstStarts) {
                assertNextSequenceMatchesSpring(expr, start, 20);
            }
        }
    }

    @Test
    void matchesSpringAcrossSixHundredSeededRandomExpressions() {
        Random random = new Random(20261227L);
        ZoneId[] zones = {
                ZoneId.of("UTC"),
                ZoneId.of("Asia/Shanghai"),
                ZoneId.of("America/New_York"),
                ZoneId.of("Europe/Berlin")
        };

        for (int i = 0; i < 600; i++) {
            String expr = generateRandomExpression(random);
            ZoneId zone = zones[random.nextInt(zones.length)];
            ZonedDateTime start = ZonedDateTime.of(
                    2024 + random.nextInt(5),
                    1 + random.nextInt(12),
                    1 + random.nextInt(28),
                    random.nextInt(24),
                    random.nextInt(60),
                    random.nextInt(60),
                    0,
                    zone
            );
            assertNextSequenceMatchesSpring(expr, start, 5);
        }
    }

    private void assertNextSequenceMatchesSpring(String expr, ZonedDateTime start, int steps) {
        CronExpression ours = CronExpression.parse(expr);
        org.springframework.scheduling.support.CronExpression spring =
                org.springframework.scheduling.support.CronExpression.parse(expr);

        ZonedDateTime cursorOurs = start;
        ZonedDateTime cursorSpring = start;
        for (int step = 0; step < steps; step++) {
            ZonedDateTime expected = spring.next(cursorSpring);
            ZonedDateTime actual = ours.next(cursorOurs).orElse(null);

            assertThat(actual)
                    .as("表达式=[%s], 起点=[%s], step=%d 期望与 Spring 对拍一致", expr, start, step)
                    .isEqualTo(expected);
            if (expected == null) {
                break;
            }
            assertThat(actual.toInstant())
                    .as("表达式=[%s], Instant 期望与 Spring 对拍一致", expr)
                    .isEqualTo(expected.toInstant());

            cursorOurs = actual;
            cursorSpring = expected;
        }
    }

    private String generateRandomExpression(Random random) {
        String sec = randomNumericField(random, 0, 59, false);
        String min = randomNumericField(random, 0, 59, false);
        String hour = randomNumericField(random, 0, 23, false);
        String month = randomMonthField(random);

        int mode = random.nextInt(5);
        String dom;
        String dow;
        if (mode == 0) {
            dom = "?";
            dow = randomDowField(random);
        } else if (mode == 1) {
            dom = randomDomField(random);
            dow = "?";
        } else {
            dom = randomNumericField(random, 1, 31, false);
            dow = randomDowField(random);
        }
        return String.join(" ", sec, min, hour, dom, month, dow);
    }

    private String randomNumericField(Random random, int min, int max, boolean allowQuestion) {
        int kind = random.nextInt(allowQuestion ? 7 : 6);
        int span = max - min + 1;
        return switch (kind) {
            case 0 -> "*";
            case 1 -> String.valueOf(min + random.nextInt(span));
            case 2 -> "*/" + (1 + random.nextInt(Math.min(15, span)));
            case 3 -> {
                int a = min + random.nextInt(span);
                int b = a + random.nextInt(max - a + 1);
                yield a + "-" + b;
            }
            case 4 -> {
                int a = min + random.nextInt(span);
                int step = 1 + random.nextInt(Math.min(10, span));
                yield a + "/" + step;
            }
            case 5 -> {
                int a = min + random.nextInt(span);
                int b = min + random.nextInt(span);
                yield a + "," + b;
            }
            default -> "?";
        };
    }

    private String randomDomField(Random random) {
        return switch (random.nextInt(6)) {
            case 0 -> "L";
            case 1 -> "LW";
            case 2 -> "L-" + (1 + random.nextInt(10));
            case 3 -> (1 + random.nextInt(28)) + "W";
            default -> randomNumericField(random, 1, 31, false);
        };
    }

    private String randomMonthField(Random random) {
        String[] names = {"JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"};
        return switch (random.nextInt(5)) {
            case 0 -> "*";
            case 1 -> names[random.nextInt(names.length)];
            case 2 -> {
                int a = random.nextInt(names.length);
                int b = a + random.nextInt(names.length - a);
                yield names[a] + "-" + names[b];
            }
            default -> randomNumericField(random, 1, 12, false);
        };
    }

    private String randomDowField(Random random) {
        String[] names = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};
        return switch (random.nextInt(7)) {
            case 0 -> "*";
            case 1 -> names[random.nextInt(names.length)];
            case 2 -> (1 + random.nextInt(7)) + "L";
            case 3 -> (1 + random.nextInt(7)) + "#" + (1 + random.nextInt(5));
            case 4 -> "0";
            case 5 -> "7";
            default -> randomNumericField(random, 0, 7, false);
        };
    }
}
