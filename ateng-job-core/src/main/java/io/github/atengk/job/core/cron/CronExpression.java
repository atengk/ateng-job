package io.github.atengk.job.core.cron;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 纯 JDK 17 零第三方依赖的标准 6 位 Cron 表达式解析与触发预演器。
 *
 * <p>支持字段顺序为 {@code 秒 分 时 日 月 周}，内置常用宏（{@code @yearly} / {@code @annually} /
 * {@code @monthly} / {@code @weekly} / {@code @daily} / {@code @midnight} / {@code @hourly}）、
 * 英文月/周缩写、周日 {@code 0}/{@code 7} 等价、Quartz 风格 {@code L}/{@code L-n}/{@code LW}/{@code nW}/{@code nL}/{@code n#m}，
 * 并基于显式 {@link ZoneId} 正确处理跨年、闰年与夏令时（DST）边界（语义与 Spring 6.2 {@code CronExpression}
 * 完全对齐：春跳缺口自动跳过至次日，秋回重叠窗口沿真实 UTC 时间单调穿越双偏移）。
 * 实例完全不可变、线程安全且零 {@code synchronized}。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class CronExpression {

    private static final int MAX_YEAR_SEARCH = 100;
    private static final int MAX_ITERATIONS = 10_000;

    private static final Map<String, String> MACROS = Map.of(
            "@yearly", "0 0 0 1 1 *",
            "@annually", "0 0 0 1 1 *",
            "@monthly", "0 0 0 1 * *",
            "@weekly", "0 0 0 * * 0",
            "@daily", "0 0 0 * * *",
            "@midnight", "0 0 0 * * *",
            "@hourly", "0 0 * * * *"
    );

    private static final Map<String, Integer> MONTH_NAMES = Map.ofEntries(
            Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3), Map.entry("APR", 4),
            Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12)
    );

    private static final Map<String, Integer> DAY_NAMES = Map.of(
            "SUN", 7, "MON", 1, "TUE", 2, "WED", 3, "THU", 4, "FRI", 5, "SAT", 6
    );

    private final String expression;
    private final CronField seconds;
    private final CronField minutes;
    private final CronField hours;
    private final DayOfMonthField daysOfMonth;
    private final CronField months;
    private final DayOfWeekField daysOfWeek;

    private CronExpression(String expression,
                           CronField seconds,
                           CronField minutes,
                           CronField hours,
                           DayOfMonthField daysOfMonth,
                           CronField months,
                           DayOfWeekField daysOfWeek) {
        this.expression = expression;
        this.seconds = seconds;
        this.minutes = minutes;
        this.hours = hours;
        this.daysOfMonth = daysOfMonth;
        this.months = months;
        this.daysOfWeek = daysOfWeek;
    }

    // ===== 1. 对外解析、校验与预演入口 =====

    /**
     * 解析标准 6 位 Cron 表达式或常用宏。
     *
     * @param expression Cron 表达式（不可为空或空白）
     * @return 不可变且线程安全的 {@link CronExpression}
     * @throws IllegalArgumentException 表达式格式或取值非法时抛出，附带具体中文原因
     */
    public static CronExpression parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("Cron 表达式不能为空");
        }
        String trimmed = expression.trim();
        String expanded = expandMacro(trimmed);
        String[] parts = expanded.split("\\s+");
        if (parts.length != 6) {
            throw new IllegalArgumentException("Cron 表达式必须包含 6 个字段（秒 分 时 日 月 周），实际为 "
                    + parts.length + " 个: [" + trimmed + "]");
        }

        CronField seconds = parseNumericField("秒", parts[0], 0, 59, false, Map.of(), false);
        CronField minutes = parseNumericField("分", parts[1], 0, 59, false, Map.of(), false);
        CronField hours = parseNumericField("时", parts[2], 0, 23, false, Map.of(), false);
        DayOfMonthField daysOfMonth = parseDayOfMonth(parts[3]);
        CronField months = parseNumericField("月", parts[4], 1, 12, false, MONTH_NAMES, false);
        DayOfWeekField daysOfWeek = parseDayOfWeek(parts[5]);

        return new CronExpression(trimmed, seconds, minutes, hours, daysOfMonth, months, daysOfWeek);
    }

    /**
     * 判断表达式是否合法。
     *
     * @param expression 待校验 Cron 表达式
     * @return 合法返回 {@code true}
     */
    public static boolean isValid(String expression) {
        try {
            parse(expression);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 获取原始表达式字符串。
     *
     * @return 去除首尾空白后的原始表达式
     */
    public String expression() {
        return expression;
    }

    /**
     * 计算严格晚于 {@code after} 的下一次触发时刻（与 Spring {@code CronExpression} 语义对齐）。
     *
     * @param after 起始参考时刻（含显式时区）
     * @return 命中时返回下次触发时刻；若在搜索窗口内无合法日期（如 {@code 2 月 31 日}）返回空
     */
    public Optional<ZonedDateTime> next(ZonedDateTime after) {
        Objects.requireNonNull(after, "after 不能为空");
        // 先将纳秒清零并前进至少 1 秒，确保严格大于 after
        ZonedDateTime candidate = after.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        int maxYear = candidate.getYear() + MAX_YEAR_SEARCH;
        ZoneId zone = after.getZone();

        for (int i = 0; i < MAX_ITERATIONS; i++) {
            if (candidate.getYear() > maxYear) {
                return Optional.empty();
            }

            // 1. 对齐月份
            int month = candidate.getMonthValue();
            int nextMonth = months.nextOrSame(month);
            if (nextMonth == -1) {
                candidate = candidate.plusYears(1).withMonth(1).withDayOfMonth(1)
                        .withHour(0).withMinute(0).withSecond(0);
                continue;
            }
            if (nextMonth != month) {
                candidate = resetToMonthStart(candidate.withMonth(nextMonth), zone);
                continue;
            }

            // 2. 对齐日期（同时满足“日”与“周”两个字段）
            int day = candidate.getDayOfMonth();
            int nextDay = findNextMatchingDay(candidate.toLocalDate(), day);
            if (nextDay == -1) {
                candidate = resetToMonthStart(candidate.plusMonths(1), zone);
                continue;
            }
            if (nextDay != day) {
                candidate = ZonedDateTime.of(candidate.getYear(), candidate.getMonthValue(), nextDay,
                        0, 0, 0, 0, zone);
                continue;
            }

            // 3. 对齐小时（注意夏令时春跳时 withHour 可能跨过不存在小时）
            int hour = candidate.getHour();
            int nextHour = hours.nextOrSame(hour);
            if (nextHour == -1) {
                LocalDate nextDate = candidate.toLocalDate().plusDays(1);
                candidate = ZonedDateTime.of(nextDate.getYear(), nextDate.getMonthValue(),
                        nextDate.getDayOfMonth(), 0, 0, 0, 0, zone);
                continue;
            }
            if (nextHour != hour) {
                ZonedDateTime shifted = moveTime(candidate, nextHour, 0, 0);
                if (!matchesAll(shifted)) {
                    candidate = shifted;
                    continue;
                }
                return Optional.of(shifted);
            }

            // 4. 对齐分钟
            int minute = candidate.getMinute();
            int nextMinute = minutes.nextOrSame(minute);
            if (nextMinute == -1) {
                candidate = moveToNextHour(candidate);
                continue;
            }
            if (nextMinute != minute) {
                ZonedDateTime shifted = moveTime(candidate, hour, nextMinute, 0);
                if (!matchesAll(shifted)) {
                    candidate = shifted;
                    continue;
                }
                return Optional.of(shifted);
            }

            // 5. 对齐秒
            int second = candidate.getSecond();
            int nextSecond = seconds.nextOrSame(second);
            if (nextSecond == -1) {
                candidate = moveToNextMinute(candidate);
                continue;
            }
            if (nextSecond != second) {
                ZonedDateTime shifted = moveTime(candidate, hour, minute, nextSecond);
                if (!matchesAll(shifted)) {
                    candidate = shifted;
                    continue;
                }
                return Optional.of(shifted);
            }

            return Optional.of(candidate);
        }
        return Optional.empty();
    }

    /**
     * 按显式 {@link ZoneId} 计算严格晚于 {@code after} 的下次触发 UTC {@link Instant}。
     *
     * @param after  起始时刻
     * @param zoneId 显式时区
     * @return 命中时返回下次触发时刻
     */
    public Optional<Instant> next(Instant after, ZoneId zoneId) {
        Objects.requireNonNull(after, "after 不能为空");
        Objects.requireNonNull(zoneId, "zoneId 不能为空");
        return next(ZonedDateTime.ofInstant(after, zoneId)).map(ZonedDateTime::toInstant);
    }

    /**
     * 预演未来 {@code count} 次触发时刻（带显式时区）。
     *
     * @param after 起始参考时刻
     * @param count 期望预演次数，{@code <= 0} 时返回空列表
     * @return 按时间升序排列的触发时刻列表
     */
    public List<ZonedDateTime> preview(ZonedDateTime after, int count) {
        Objects.requireNonNull(after, "after 不能为空");
        if (count <= 0) {
            return List.of();
        }
        List<ZonedDateTime> results = new ArrayList<>(Math.min(count, 64));
        ZonedDateTime cursor = after;
        for (int i = 0; i < count; i++) {
            Optional<ZonedDateTime> nextOpt = next(cursor);
            if (nextOpt.isEmpty()) {
                break;
            }
            ZonedDateTime hit = nextOpt.get();
            results.add(hit);
            cursor = hit;
        }
        return Collections.unmodifiableList(results);
    }

    /**
     * 预演未来 {@code count} 次触发 UTC {@link Instant}。
     *
     * @param after  起始参考时刻
     * @param zoneId 显式时区
     * @param count  期望预演次数
     * @return 按时间升序排列的 UTC 触发时刻列表
     */
    public List<Instant> preview(Instant after, ZoneId zoneId, int count) {
        Objects.requireNonNull(after, "after 不能为空");
        Objects.requireNonNull(zoneId, "zoneId 不能为空");
        if (count <= 0) {
            return List.of();
        }
        List<ZonedDateTime> zoned = preview(ZonedDateTime.ofInstant(after, zoneId), count);
        List<Instant> instants = new ArrayList<>(zoned.size());
        for (ZonedDateTime zdt : zoned) {
            instants.add(zdt.toInstant());
        }
        return Collections.unmodifiableList(instants);
    }

    @Override
    public String toString() {
        return expression;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof CronExpression other && expression.equals(other.expression);
    }

    @Override
    public int hashCode() {
        return expression.hashCode();
    }

    // ===== 2. 时区对齐与日期匹配 =====

    private int findNextMatchingDay(LocalDate referenceDate, int startDay) {
        int daysInMonth = referenceDate.lengthOfMonth();
        for (int day = startDay; day <= daysInMonth; day++) {
            LocalDate date = referenceDate.withDayOfMonth(day);
            if (daysOfMonth.matches(date) && daysOfWeek.matches(date)) {
                return day;
            }
        }
        return -1;
    }

    private boolean matchesAll(ZonedDateTime candidate) {
        LocalDate date = candidate.toLocalDate();
        return months.matches(candidate.getMonthValue())
                && daysOfMonth.matches(date)
                && daysOfWeek.matches(date)
                && hours.matches(candidate.getHour())
                && minutes.matches(candidate.getMinute())
                && seconds.matches(candidate.getSecond());
    }

    private static ZonedDateTime resetToMonthStart(ZonedDateTime value, ZoneId zone) {
        return ZonedDateTime.of(value.getYear(), value.getMonthValue(), 1, 0, 0, 0, 0, zone);
    }

    /**
     * 以 {@link ZonedDateTime#ofLocal} 对齐目标时分秒；若目标本地时间处于夏令时春跳缺口中，
     * JDK 会自动前推至缺口结束时刻，与 Spring {@code CronExpression} 行为保持一致。
     */
    private static ZonedDateTime moveTime(ZonedDateTime base, int hour, int minute, int second) {
        LocalDateTime target = LocalDateTime.of(base.getYear(), base.getMonthValue(), base.getDayOfMonth(),
                hour, minute, second, 0);
        return ZonedDateTime.ofLocal(target, base.getZone(), base.getOffset());
    }

    private static ZonedDateTime moveToNextHour(ZonedDateTime base) {
        return base.truncatedTo(ChronoUnit.HOURS).plusHours(1);
    }

    private static ZonedDateTime moveToNextMinute(ZonedDateTime base) {
        return base.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
    }

    // ===== 3. 字段语法解析 =====

    private static String expandMacro(String expr) {
        if (!expr.startsWith("@")) {
            return expr;
        }
        String mapped = MACROS.get(expr.toLowerCase(Locale.ROOT));
        if (mapped == null) {
            throw new IllegalArgumentException("未知 Cron 宏表达式: [" + expr + "]");
        }
        return mapped;
    }

    private static DayOfMonthField parseDayOfMonth(String token) {
        String upper = token.toUpperCase(Locale.ROOT);
        if (upper.equals("?") || upper.equals("*")) {
            return DayOfMonthField.any();
        }
        if (upper.equals("L")) {
            return DayOfMonthField.lastDay(0);
        }
        if (upper.equals("LW")) {
            return DayOfMonthField.lastWeekday();
        }
        if (upper.startsWith("L-")) {
            int offset = parseIntInRange("日(L-n 偏移)", upper.substring(2), 1, 30);
            return DayOfMonthField.lastDay(offset);
        }
        if (upper.endsWith("W")) {
            int day = parseIntInRange("日(nW)", upper.substring(0, upper.length() - 1), 1, 31);
            return DayOfMonthField.nearestWeekday(day);
        }
        if (upper.contains("L") || upper.contains("W")) {
            throw new IllegalArgumentException("非法日字段表达式: [" + token + "]");
        }
        CronField numeric = parseNumericField("日", upper, 1, 31, true, Map.of(), false);
        return DayOfMonthField.numeric(numeric);
    }

    private static DayOfWeekField parseDayOfWeek(String token) {
        String upper = token.toUpperCase(Locale.ROOT);
        if (upper.equals("?") || upper.equals("*")) {
            return DayOfWeekField.any();
        }
        if (upper.endsWith("L") && upper.length() > 1) {
            int dow = parseDayOfWeekValue(upper.substring(0, upper.length() - 1));
            return DayOfWeekField.lastWeekdayOfMonth(dow);
        }
        if (upper.contains("#")) {
            int hashIdx = upper.indexOf('#');
            if (hashIdx != upper.lastIndexOf('#')) {
                throw new IllegalArgumentException("非法周字段 # 语法: [" + token + "]");
            }
            int dow = parseDayOfWeekValue(upper.substring(0, hashIdx));
            int nth = parseIntInRange("周(# 序号)", upper.substring(hashIdx + 1), 1, 5);
            return DayOfWeekField.nthWeekdayOfMonth(dow, nth);
        }
        if (upper.contains("L")) {
            throw new IllegalArgumentException("非法周字段 L 语法: [" + token + "]");
        }
        // 按 ISO DAY_OF_WEEK (1=周一..7=周日) 匹配，并双向置位 0 与 7 使周日写法等价
        CronField numeric = parseNumericField("周", upper, 0, 7, true, DAY_NAMES, true);
        return DayOfWeekField.numeric(numeric);
    }

    private static int parseDayOfWeekValue(String raw) {
        Integer named = DAY_NAMES.get(raw);
        if (named != null) {
            return named;
        }
        int val = parseIntInRange("周", raw, 0, 7);
        return val == 0 ? 7 : val;
    }

    private static CronField parseNumericField(String fieldLabel,
                                               String raw,
                                               int min,
                                               int max,
                                               boolean allowQuestion,
                                               Map<String, Integer> names,
                                               boolean isDayOfWeek) {
        if (raw.isEmpty()) {
            throw new IllegalArgumentException(fieldLabel + "字段不能为空");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        if (upper.equals("?")) {
            if (!allowQuestion) {
                throw new IllegalArgumentException(fieldLabel + "字段不支持 '?' 通配符");
            }
            return CronField.all(min, max);
        }

        BitSet bits = new BitSet(max + 1);
        String[] segments = upper.split(",", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                throw new IllegalArgumentException(fieldLabel + "字段包含空列表项: [" + raw + "]");
            }
            parseSegment(fieldLabel, segment, min, max, names, isDayOfWeek, bits);
        }
        if (isDayOfWeek) {
            // 归一化周日：0 与 7 互为等价
            if (bits.get(0) || bits.get(7)) {
                bits.set(0);
                bits.set(7);
            }
        }
        return new CronField(bits, min, max);
    }

    private static void parseSegment(String fieldLabel,
                                     String segment,
                                     int min,
                                     int max,
                                     Map<String, Integer> names,
                                     boolean isDayOfWeek,
                                     BitSet bits) {
        int slashIdx = segment.indexOf('/');
        String rangePart = segment;
        int step = 1;
        if (slashIdx >= 0) {
            if (slashIdx != segment.lastIndexOf('/')) {
                throw new IllegalArgumentException(fieldLabel + "字段包含多个 '/': [" + segment + "]");
            }
            rangePart = segment.substring(0, slashIdx);
            step = parseIntInRange(fieldLabel + "步长", segment.substring(slashIdx + 1), 1, max - min + 1);
        }

        int start;
        int end;
        if (rangePart.equals("*")) {
            start = min;
            // 周字段 `*/n` 与 Spring CronExpression 一致：基准范围是 1..7（1=周一..7=周日），而非 0..7
            end = max;
            if (isDayOfWeek) {
                start = 1;
                end = 7;
            }
        } else if (rangePart.contains("-")) {
            int dashIdx = rangePart.indexOf('-');
            if (dashIdx != rangePart.lastIndexOf('-')) {
                throw new IllegalArgumentException(fieldLabel + "字段范围格式非法: [" + segment + "]");
            }
            start = parseAtom(fieldLabel, rangePart.substring(0, dashIdx), min, max, names);
            end = parseAtom(fieldLabel, rangePart.substring(dashIdx + 1), min, max, names);
            if (isDayOfWeek && end == 0 && start > 0) {
                // 允许例如 FRI-0 / 5-0（周五到周日）
                end = 7;
            }
            if (start > end) {
                throw new IllegalArgumentException(fieldLabel + "字段范围起值大于止值: [" + segment + "]");
            }
        } else {
            start = parseAtom(fieldLabel, rangePart, min, max, names);
            end = slashIdx >= 0 ? max : start;
        }

        for (int v = start; v <= end; v += step) {
            bits.set(v);
        }
    }

    private static int parseAtom(String fieldLabel, String atom, int min, int max, Map<String, Integer> names) {
        if (atom.isEmpty()) {
            throw new IllegalArgumentException(fieldLabel + "字段取值不能为空");
        }
        Integer named = names.get(atom);
        if (named != null) {
            return named;
        }
        return parseIntInRange(fieldLabel, atom, min, max);
    }

    private static int parseIntInRange(String fieldLabel, String text, int min, int max) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < '0' || ch > '9') {
                throw new IllegalArgumentException(fieldLabel + "字段包含非法数值: [" + text + "]");
            }
        }
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(fieldLabel + "字段数值溢出: [" + text + "]", e);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(fieldLabel + "字段数值越界（允许 " + min + "~" + max + "）: " + value);
        }
        return value;
    }

    // ===== 4. 不可变字段匹配器 =====

    private static final class CronField {
        private final BitSet bits;
        private final int min;
        private final int max;

        private CronField(BitSet bits, int min, int max) {
            this.bits = bits;
            this.min = min;
            this.max = max;
        }

        static CronField all(int min, int max) {
            BitSet bits = new BitSet(max + 1);
            bits.set(min, max + 1);
            return new CronField(bits, min, max);
        }

        boolean matches(int value) {
            return value >= min && value <= max && bits.get(value);
        }

        int nextOrSame(int from) {
            if (from > max) {
                return -1;
            }
            int idx = bits.nextSetBit(Math.max(from, min));
            return idx > max ? -1 : idx;
        }
    }

    private interface DayOfMonthField {
        boolean matches(LocalDate date);

        static DayOfMonthField any() {
            return date -> true;
        }

        static DayOfMonthField numeric(CronField field) {
            return date -> field.matches(date.getDayOfMonth());
        }

        static DayOfMonthField lastDay(int offsetFromEnd) {
            return date -> date.getDayOfMonth() == date.lengthOfMonth() - offsetFromEnd;
        }

        static DayOfMonthField lastWeekday() {
            return date -> {
                LocalDate last = date.withDayOfMonth(date.lengthOfMonth());
                DayOfWeek dow = last.getDayOfWeek();
                if (dow == DayOfWeek.SATURDAY) {
                    last = last.minusDays(1);
                } else if (dow == DayOfWeek.SUNDAY) {
                    last = last.minusDays(2);
                }
                return date.equals(last);
            };
        }

        static DayOfMonthField nearestWeekday(int targetDay) {
            return date -> {
                if (targetDay > date.lengthOfMonth()) {
                    return false;
                }
                LocalDate target = date.withDayOfMonth(targetDay);
                DayOfWeek dow = target.getDayOfWeek();
                // 与 Spring 6.2 QuartzCronField 对齐：周六回退周五（1 日顺延至 3 日周一），周日顺延周一（非月末才不跨月）
                if (dow == DayOfWeek.SATURDAY) {
                    target = targetDay == 1 ? target.plusDays(2) : target.minusDays(1);
                } else if (dow == DayOfWeek.SUNDAY) {
                    target = target.plusDays(1);
                }
                return target.getMonthValue() == date.getMonthValue() && date.equals(target);
            };
        }
    }

    private interface DayOfWeekField {
        boolean matches(LocalDate date);

        static DayOfWeekField any() {
            return date -> true;
        }

        static DayOfWeekField numeric(CronField field) {
            return date -> field.matches(date.get(ChronoField.DAY_OF_WEEK));
        }

        static DayOfWeekField lastWeekdayOfMonth(int isoDayOfWeek) {
            DayOfWeek target = DayOfWeek.of(isoDayOfWeek);
            return date -> date.equals(date.with(TemporalAdjusters.lastInMonth(target)));
        }

        static DayOfWeekField nthWeekdayOfMonth(int isoDayOfWeek, int nth) {
            DayOfWeek target = DayOfWeek.of(isoDayOfWeek);
            return date -> {
                try {
                    LocalDate candidate = date.with(TemporalAdjusters.dayOfWeekInMonth(nth, target));
                    return candidate.getMonthValue() == date.getMonthValue() && date.equals(candidate);
                } catch (DateTimeException e) {
                    return false;
                }
            };
        }
    }
}
