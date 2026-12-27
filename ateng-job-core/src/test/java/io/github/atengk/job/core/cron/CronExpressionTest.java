package io.github.atengk.job.core.cron;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 纯 Java 6 位 {@link CronExpression} 的语法、宏、显式时区夏令时、未来 N 次预演与非法表达式报错测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class CronExpressionTest {

    @Test
    void parsesStandardSixFieldsAndSundayZeroOrSevenEquivalently() {
        CronExpression sunZero = CronExpression.parse("0 30 9 * * 0");
        CronExpression sunSeven = CronExpression.parse("0 30 9 * * 7");
        CronExpression sunName = CronExpression.parse("0 30 9 * * SUN");

        ZonedDateTime base = ZonedDateTime.of(2026, 12, 26, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        ZonedDateTime expected = ZonedDateTime.of(2026, 12, 27, 9, 30, 0, 0, ZoneId.of("Asia/Shanghai"));

        assertThat(sunZero.next(base)).contains(expected);
        assertThat(sunSeven.next(base)).contains(expected);
        assertThat(sunName.next(base)).contains(expected);
    }

    @Test
    void parsesCommonMacrosCaseInsensitively() {
        ZonedDateTime base = ZonedDateTime.of(2026, 12, 27, 10, 15, 30, 0, ZoneId.of("UTC"));

        assertThat(CronExpression.parse("@yearly").next(base))
                .contains(ZonedDateTime.of(2027, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(CronExpression.parse("@ANNUALLY").next(base))
                .contains(ZonedDateTime.of(2027, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(CronExpression.parse("@monthly").next(base))
                .contains(ZonedDateTime.of(2027, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(CronExpression.parse("@weekly").next(base))
                .contains(ZonedDateTime.of(2027, 1, 3, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(CronExpression.parse("@daily").next(base))
                .contains(ZonedDateTime.of(2026, 12, 28, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(CronExpression.parse("@midnight").next(base))
                .contains(ZonedDateTime.of(2026, 12, 28, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(CronExpression.parse("@hourly").next(base))
                .contains(ZonedDateTime.of(2026, 12, 27, 11, 0, 0, 0, ZoneId.of("UTC")));
    }

    @Test
    void handlesQuartzStyleLastWeekdayAndNthWeekdayModifiers() {
        ZoneId utc = ZoneId.of("UTC");

        // 每月最后一天
        assertThat(CronExpression.parse("0 0 12 L * ?").next(ZonedDateTime.of(2024, 2, 1, 0, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2024, 2, 29, 12, 0, 0, 0, utc));
        // 每月最后一天前 2 天（2026-11 有 30 天 -> 28 日）
        assertThat(CronExpression.parse("0 0 8 L-2 * ?").next(ZonedDateTime.of(2026, 11, 1, 0, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2026, 11, 28, 8, 0, 0, 0, utc));
        // 每月最后一个工作日（2026-01-31 为周六 -> 30 日周五）
        assertThat(CronExpression.parse("0 0 9 LW * ?").next(ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2026, 1, 30, 9, 0, 0, 0, utc));
        // 最近工作日（2026-08-01 为周六 -> 同月 3 日周一）
        assertThat(CronExpression.parse("0 0 9 1W * ?").next(ZonedDateTime.of(2026, 7, 31, 10, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2026, 8, 3, 9, 0, 0, 0, utc));
        // 每月最后一个周五（2026-12-25）
        assertThat(CronExpression.parse("0 0 18 ? * 5L").next(ZonedDateTime.of(2026, 12, 1, 0, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2026, 12, 25, 18, 0, 0, 0, utc));
        // 每月第三个周一（2026-12-21）
        assertThat(CronExpression.parse("0 0 10 ? * MON#3").next(ZonedDateTime.of(2026, 12, 1, 0, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2026, 12, 21, 10, 0, 0, 0, utc));
    }

    @Test
    void handlesLeapYearMonthEndAndYearRollover() {
        ZoneId utc = ZoneId.of("UTC");

        assertThat(CronExpression.parse("0 0 0 29 2 *").next(ZonedDateTime.of(2024, 3, 1, 0, 0, 0, 0, utc)))
                .contains(ZonedDateTime.of(2028, 2, 29, 0, 0, 0, 0, utc));
        assertThat(CronExpression.parse("0 0 0 31 * *").preview(ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, utc), 3))
                .containsExactly(
                        ZonedDateTime.of(2026, 1, 31, 0, 0, 0, 0, utc),
                        ZonedDateTime.of(2026, 3, 31, 0, 0, 0, 0, utc),
                        ZonedDateTime.of(2026, 5, 31, 0, 0, 0, 0, utc)
                );
        assertThat(CronExpression.parse("59 59 23 31 12 *").preview(ZonedDateTime.of(2025, 12, 31, 23, 59, 58, 0, utc), 2))
                .containsExactly(
                        ZonedDateTime.of(2025, 12, 31, 23, 59, 59, 0, utc),
                        ZonedDateTime.of(2026, 12, 31, 23, 59, 59, 0, utc)
                );
    }

    @Test
    void handlesDaylightSavingSpringForwardAndReturnsEmptyForImpossibleDate() {
        ZoneId ny = ZoneId.of("America/New_York");
        // 2026-03-08 02:00 在美东直接跳至 03:00，因此 02:30 当日不存在，应跳过至 03-09 02:30
        CronExpression dstGap = CronExpression.parse("0 30 2 * * *");
        ZonedDateTime beforeGap = ZonedDateTime.of(2026, 3, 8, 1, 0, 0, 0, ny);
        assertThat(dstGap.next(beforeGap))
                .contains(ZonedDateTime.of(2026, 3, 9, 2, 30, 0, 0, ny));

        // 2026-11-01 01:00~02:00 美东秋回重叠窗口：与 Spring 6.2 CronExpression 对齐，沿真实 UTC 时间单调依次命中双偏移与次日
        CronExpression dstOverlap = CronExpression.parse("0 30 1 * * *");
        ZonedDateTime beforeOverlap = ZonedDateTime.of(2026, 10, 31, 23, 0, 0, 0, ny);
        List<ZonedDateTime> overlapHits = dstOverlap.preview(beforeOverlap, 3);
        assertThat(overlapHits).extracting(ZonedDateTime::toInstant).containsExactly(
                Instant.parse("2026-11-01T05:30:00Z"),
                Instant.parse("2026-11-01T06:30:00Z"),
                Instant.parse("2026-11-02T06:30:00Z")
        );

        // 2 月 31 日永不存在，必须安全返回空而不死循环
        Optional<ZonedDateTime> impossible = CronExpression.parse("0 0 0 31 2 *")
                .next(ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC")));
        assertThat(impossible).isEmpty();
    }

    @Test
    void previewsNextNInstantsWithExplicitZoneId() {
        CronExpression expr = CronExpression.parse("0 0 9 * * MON-FRI");
        Instant start = Instant.parse("2026-12-25T00:00:00Z"); // 上海时间 08:00 周五
        List<Instant> previews = expr.preview(start, ZoneId.of("Asia/Shanghai"), 3);

        assertThat(previews).containsExactly(
                Instant.parse("2026-12-25T01:00:00Z"), // 周五 09:00 CST
                Instant.parse("2026-12-28T01:00:00Z"), // 周一 09:00 CST
                Instant.parse("2026-12-29T01:00:00Z")  // 周二 09:00 CST
        );
        assertThat(expr.preview(start, ZoneId.of("Asia/Shanghai"), 0)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "0 0 12 * *",
            "0 0 12 * * * 2026",
            "60 0 0 * * *",
            "0 60 0 * * *",
            "0 0 24 * * *",
            "0 0 0 32 * *",
            "0 0 0 * 13 *",
            "0 0 0 * * 8",
            "*/0 * * * * *",
            "0/-5 * * * * *",
            "? 0 0 * * *",
            "0 0 0 * ? *",
            "@unknown",
            "1,,2 * * * * *",
            "0 0 0 1 1 MON#6",
            "0 0 0 1-5/0 * *",
            "0 0 0 32W * *",
            "0 0 0 L-32 * *"
    })
    void rejectsInvalidExpressionsWithClearMessage(String invalid) {
        assertThat(CronExpression.isValid(invalid)).isFalse();
        assertThatThrownBy(() -> CronExpression.parse(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).isNotBlank());
    }
}
