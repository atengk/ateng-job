package io.github.atengk.job.core.calendar;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 纯 Java 17 零第三方依赖的 {@code ExclusionCalendar} 结构化排除规则编译与求值器。
 *
 * <p>核心能力与边界保护：</p>
 * <ol>
 *   <li>将 4 类 JSON 规则（{@code excludedDates}、{@code excludedRanges}、{@code excludedDaysOfWeek}、
 *       {@code excludedDailyWindows}）严格校验并编译为不可变线程安全结构，同时产出规范化后的 {@link ExclusionCalendarRules}；</li>
 *   <li>按显式 IANA {@link ZoneId} 精确判定任意 UTC 时刻是否落入排除窗口，支持跨午夜时段（如 {@code 22:00~06:00}）
 *       以及夏令时（DST）春跳缺口与秋回重叠边界；</li>
 *   <li>提供 {@link #nextExclusionEnd(Instant)} 窗口边界跃迁辅助，使高频周期任务跳过长假期仅需常数次探查，
 *       同时由 {@link #DEFAULT_MAX_PROBE_DAYS}（366 天）与 {@link #DEFAULT_MAX_PROBES}（1000 次）双重硬上限彻底杜绝死循环。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class ExclusionCalendarEvaluator {

    /** 默认最大向后探查跨度：366 天（覆盖完整闰年，符合 ADR-0011 契约）。 */
    public static final int DEFAULT_MAX_PROBE_DAYS = 366;

    /** 默认最大排除窗口探查迭代次数：1000 次（符合 ADR-0011 契约）。 */
    public static final int DEFAULT_MAX_PROBES = 1000;

    /** 单条日历内每类规则条目保护上限，避免畸形大载荷拖垮求值与序列化。 */
    public static final int MAX_RULE_ENTRIES_PER_CATEGORY = 5_000;

    private static final DateTimeFormatter LOCAL_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter LOCAL_DATE_TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final Set<String> ALLOWED_RULE_KEYS = Set.of(
            "excludedDates", "excludedRanges", "excludedDaysOfWeek", "excludedDailyWindows");
    private static final Set<String> ALLOWED_BOUND_KEYS = Set.of("start", "end");
    private static final Map<String, DayOfWeek> DAY_ALIASES = Map.ofEntries(
            Map.entry("MON", DayOfWeek.MONDAY), Map.entry("MONDAY", DayOfWeek.MONDAY),
            Map.entry("TUE", DayOfWeek.TUESDAY), Map.entry("TUESDAY", DayOfWeek.TUESDAY),
            Map.entry("WED", DayOfWeek.WEDNESDAY), Map.entry("WEDNESDAY", DayOfWeek.WEDNESDAY),
            Map.entry("THU", DayOfWeek.THURSDAY), Map.entry("THURSDAY", DayOfWeek.THURSDAY),
            Map.entry("FRI", DayOfWeek.FRIDAY), Map.entry("FRIDAY", DayOfWeek.FRIDAY),
            Map.entry("SAT", DayOfWeek.SATURDAY), Map.entry("SATURDAY", DayOfWeek.SATURDAY),
            Map.entry("SUN", DayOfWeek.SUNDAY), Map.entry("SUNDAY", DayOfWeek.SUNDAY)
    );

    private final ZoneId zoneId;
    private final ExclusionCalendarRules normalizedRules;
    private final Set<LocalDate> excludedDates;
    private final List<CompiledRange> excludedRanges;
    private final Set<DayOfWeek> excludedDaysOfWeek;
    private final List<CompiledDailyWindow> excludedDailyWindows;

    private ExclusionCalendarEvaluator(ZoneId zoneId,
                                       ExclusionCalendarRules normalizedRules,
                                       Set<LocalDate> excludedDates,
                                       List<CompiledRange> excludedRanges,
                                       Set<DayOfWeek> excludedDaysOfWeek,
                                       List<CompiledDailyWindow> excludedDailyWindows) {
        this.zoneId = zoneId;
        this.normalizedRules = normalizedRules;
        this.excludedDates = excludedDates;
        this.excludedRanges = excludedRanges;
        this.excludedDaysOfWeek = excludedDaysOfWeek;
        this.excludedDailyWindows = excludedDailyWindows;
    }

    // ===== 1. 编译与校验入口 =====

    /**
     * 解析并校验 IANA 时区 ID。
     *
     * @param zoneIdStr 原始时区字符串（不可为空）
     * @return 合法 {@link ZoneId}
     */
    public static ZoneId parseZoneId(String zoneIdStr) {
        if (zoneIdStr == null || zoneIdStr.isBlank()) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_TIMEZONE, "zoneId 不能为空");
        }
        String trimmed = zoneIdStr.trim();
        try {
            return ZoneId.of(trimmed);
        } catch (DateTimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TIMEZONE, "非法 IANA 时区 ID: " + trimmed, ex);
        }
    }

    /**
     * 从持久化 {@link ExclusionCalendar} 编译求值器。
     */
    public static ExclusionCalendarEvaluator fromCalendar(ExclusionCalendar calendar, JobJsonCodec jsonCodec) {
        Objects.requireNonNull(calendar, "calendar 不能为空");
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        return compile(parseZoneId(calendar.zoneId()), parseRulesJson(calendar.rulesJson(), jsonCodec));
    }

    /**
     * 严格解析并校验结构化 JSON 规则文本，拒绝非法顶层结构、未知/拼错字段名及错误值类型。
     */
    public static ExclusionCalendarRules parseRulesJson(String rulesJson, JobJsonCodec jsonCodec) {
        Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        if (rulesJson == null || rulesJson.isBlank()) {
            return ExclusionCalendarRules.empty();
        }
        Map<?, ?> rawMap;
        try {
            rawMap = jsonCodec.fromJson(rulesJson.trim(), Map.class);
        } catch (RuntimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_CALENDAR_RULES,
                    "排除日历规则 JSON 解析失败: " + ex.getMessage(),
                    ex
            );
        }
        if (rawMap == null) {
            throw invalidRules("排除日历规则 JSON 必须为对象");
        }
        for (Object rawKey : rawMap.keySet()) {
            String key = String.valueOf(rawKey);
            if (!ALLOWED_RULE_KEYS.contains(key)) {
                throw invalidRules("排除日历规则包含未知字段（允许 excludedDates / excludedRanges / "
                        + "excludedDaysOfWeek / excludedDailyWindows）: " + key);
            }
        }
        List<String> excludedDates = extractStringList(rawMap.get("excludedDates"), "excludedDates");
        List<ExclusionCalendarRules.DateTimeRange> excludedRanges = extractRanges(rawMap.get("excludedRanges"));
        List<String> excludedDays = extractStringList(rawMap.get("excludedDaysOfWeek"), "excludedDaysOfWeek");
        List<ExclusionCalendarRules.DailyTimeWindow> excludedWindows =
                extractDailyWindows(rawMap.get("excludedDailyWindows"));
        return new ExclusionCalendarRules(excludedDates, excludedRanges, excludedDays, excludedWindows);
    }

    /**
     * 严格校验并编译 {@link ExclusionCalendarRules} 为线程安全求值器。
     *
     * @param zoneId 日历生效时区
     * @param rules  原始结构化规则（为空按空规则集处理）
     * @return 编译后的不可变求值器
     */
    public static ExclusionCalendarEvaluator compile(ZoneId zoneId, ExclusionCalendarRules rules) {
        Objects.requireNonNull(zoneId, "zoneId 不能为空");
        ExclusionCalendarRules source = rules == null ? ExclusionCalendarRules.empty() : rules;

        // 1. 校验并去重排序固定日期清单
        checkLimit(source.excludedDates(), "excludedDates");
        TreeSet<LocalDate> dates = new TreeSet<>();
        for (String rawDate : source.excludedDates()) {
            if (rawDate == null || rawDate.isBlank()) {
                throw invalidRules("excludedDates 包含空白日期项");
            }
            try {
                dates.add(LocalDate.parse(rawDate.trim()));
            } catch (DateTimeParseException ex) {
                throw invalidRules("excludedDates 日期格式非法（期望 YYYY-MM-DD）: " + rawDate, ex);
            }
        }
        List<String> normalizedDates = dates.stream().map(LocalDate::toString).toList();

        // 2. 校验并编译精确起止时间区间（半开区间 [start, end)），同时合并相邻或重叠区间提升查询效率
        checkLimit(source.excludedRanges(), "excludedRanges");
        List<CompiledRange> rawRanges = new ArrayList<>(source.excludedRanges().size());
        List<ExclusionCalendarRules.DateTimeRange> normalizedRanges = new ArrayList<>(source.excludedRanges().size());
        for (ExclusionCalendarRules.DateTimeRange range : source.excludedRanges()) {
            if (range == null || range.start() == null || range.start().isBlank()
                    || range.end() == null || range.end().isBlank()) {
                throw invalidRules("excludedRanges 中的起止时间 start/end 均不能为空");
            }
            ParsedTimestamp start = parseRangeTimestamp(range.start().trim(), zoneId, "start");
            ParsedTimestamp end = parseRangeTimestamp(range.end().trim(), zoneId, "end");
            if (!start.instant().isBefore(end.instant())) {
                throw invalidRules("excludedRanges 区间非法，要求 start 严格早于 end: ["
                        + range.start() + ", " + range.end() + ")");
            }
            rawRanges.add(new CompiledRange(start.instant(), end.instant()));
            normalizedRanges.add(new ExclusionCalendarRules.DateTimeRange(start.normalizedText(), end.normalizedText()));
        }
        List<CompiledRange> mergedRanges = mergeRanges(rawRanges);

        // 3. 校验并归一化每周排除星期
        checkLimit(source.excludedDaysOfWeek(), "excludedDaysOfWeek");
        EnumSet<DayOfWeek> daysOfWeek = EnumSet.noneOf(DayOfWeek.class);
        for (String rawDay : source.excludedDaysOfWeek()) {
            if (rawDay == null || rawDay.isBlank()) {
                throw invalidRules("excludedDaysOfWeek 包含空白星期项");
            }
            DayOfWeek parsed = DAY_ALIASES.get(rawDay.trim().toUpperCase(Locale.ROOT));
            if (parsed == null) {
                throw invalidRules("excludedDaysOfWeek 包含非法星期值（期望 MONDAY..SUNDAY）: " + rawDay);
            }
            daysOfWeek.add(parsed);
        }
        List<String> normalizedDays = daysOfWeek.stream().map(DayOfWeek::name).toList();

        // 4. 校验并归一化每日排除时段（支持跨午夜 start > end，拒绝 start == end）
        checkLimit(source.excludedDailyWindows(), "excludedDailyWindows");
        List<CompiledDailyWindow> compiledWindows = new ArrayList<>(source.excludedDailyWindows().size());
        List<ExclusionCalendarRules.DailyTimeWindow> normalizedWindows = new ArrayList<>(source.excludedDailyWindows().size());
        for (ExclusionCalendarRules.DailyTimeWindow window : source.excludedDailyWindows()) {
            if (window == null || window.start() == null || window.start().isBlank()
                    || window.end() == null || window.end().isBlank()) {
                throw invalidRules("excludedDailyWindows 中的起止时刻 start/end 均不能为空");
            }
            LocalTime start = parseLocalTime(window.start().trim(), "start");
            LocalTime end = parseLocalTime(window.end().trim(), "end");
            if (start.equals(end)) {
                throw invalidRules("excludedDailyWindows 起止时刻不能相同（全天排除请使用 excludedDates 或 excludedDaysOfWeek）: "
                        + window.start());
            }
            compiledWindows.add(new CompiledDailyWindow(start, end));
            normalizedWindows.add(new ExclusionCalendarRules.DailyTimeWindow(
                    start.format(LOCAL_TIME_FORMAT), end.format(LOCAL_TIME_FORMAT)));
        }

        ExclusionCalendarRules normalized = new ExclusionCalendarRules(
                normalizedDates, normalizedRanges, normalizedDays, normalizedWindows);
        return new ExclusionCalendarEvaluator(
                zoneId,
                normalized,
                Set.copyOf(dates),
                List.copyOf(mergedRanges),
                daysOfWeek.isEmpty() ? Set.of() : Set.copyOf(daysOfWeek),
                List.copyOf(compiledWindows)
        );
    }

    // ===== 2. 运行时排除判定与窗口边界跃迁 =====

    public ZoneId zoneId() {
        return zoneId;
    }

    public ExclusionCalendarRules normalizedRules() {
        return normalizedRules;
    }

    /**
     * 判断当前日历是否不含任何生效规则。
     */
    public boolean isEmpty() {
        return excludedDates.isEmpty()
                && excludedRanges.isEmpty()
                && excludedDaysOfWeek.isEmpty()
                && excludedDailyWindows.isEmpty();
    }

    /**
     * 判断指定 UTC 毫秒时间戳是否命中任意排除规则。
     */
    public boolean isExcluded(long epochMs) {
        return isExcluded(Instant.ofEpochMilli(epochMs));
    }

    /**
     * 判断指定 UTC 瞬时时刻是否命中任意排除规则。
     */
    public boolean isExcluded(Instant instant) {
        Objects.requireNonNull(instant, "instant 不能为空");
        if (isEmpty()) {
            return false;
        }
        ZonedDateTime zdt = instant.atZone(zoneId);
        LocalDate localDate = zdt.toLocalDate();
        if (excludedDates.contains(localDate)) {
            return true;
        }
        if (excludedDaysOfWeek.contains(localDate.getDayOfWeek())) {
            return true;
        }
        if (!excludedRanges.isEmpty() && findCoveringRange(instant) != null) {
            return true;
        }
        if (!excludedDailyWindows.isEmpty()) {
            LocalTime localTime = zdt.toLocalTime();
            for (CompiledDailyWindow window : excludedDailyWindows) {
                if (window.contains(localTime)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 若 {@code instant} 命中排除窗口，返回覆盖该时刻的全部命中规则中最晚的窗口结束时刻，
     * 供调度计算器单步跃迁跨过连续封窗；若 {@code instant} 未被排除则返回 {@link Optional#empty()}。
     *
     * <p>保证返回的结束时刻严格晚于 {@code instant}（包含夏令时春跳缺口与秋回重叠边界）。</p>
     */
    public Optional<Instant> nextExclusionEnd(Instant instant) {
        Objects.requireNonNull(instant, "instant 不能为空");
        if (isEmpty()) {
            return Optional.empty();
        }
        ZonedDateTime zdt = instant.atZone(zoneId);
        LocalDate localDate = zdt.toLocalDate();
        LocalTime localTime = zdt.toLocalTime();

        Instant maxEnd = null;

        // 1. 固定日期或星期排除：每次推进至次日 00:00，使调用方迭代计数如实反映跨越天数并严格受 366 天 / 1000 次上限保护
        if (excludedDates.contains(localDate) || excludedDaysOfWeek.contains(localDate.getDayOfWeek())) {
            Instant nextDayStart = localDate.plusDays(1).atStartOfDay(zoneId).toInstant();
            maxEnd = later(maxEnd, nextDayStart);
        }

        // 2. 精确日期时间区间排除：跃迁至区间 endExclusive
        CompiledRange range = findCoveringRange(instant);
        if (range != null) {
            maxEnd = later(maxEnd, range.endExclusive());
        }

        // 3. 每日排除时段（含跨午夜窗口与 DST 边界）
        for (CompiledDailyWindow window : excludedDailyWindows) {
            if (window.contains(localTime)) {
                Instant windowEnd = computeDailyWindowEnd(zdt, window);
                maxEnd = later(maxEnd, windowEnd);
            }
        }

        if (maxEnd == null) {
            return Optional.empty();
        }
        // 防倒退兜底：保证任何极端 DST 边界下都严格单调向前推进
        if (!maxEnd.isAfter(instant)) {
            maxEnd = instant.plusSeconds(1);
        }
        return Optional.of(maxEnd);
    }

    // ===== 3. 内部解析与夏令时边界辅助 =====

    private CompiledRange findCoveringRange(Instant instant) {
        // excludedRanges 已排序且无重叠，二分定位最后一个 startInclusive <= instant 的区间
        int lo = 0;
        int hi = excludedRanges.size() - 1;
        int candidate = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            CompiledRange r = excludedRanges.get(mid);
            if (!r.startInclusive().isAfter(instant)) {
                candidate = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (candidate >= 0) {
            CompiledRange r = excludedRanges.get(candidate);
            if (instant.isBefore(r.endExclusive())) {
                return r;
            }
        }
        return null;
    }

    private Instant computeDailyWindowEnd(ZonedDateTime current, CompiledDailyWindow window) {
        LocalDate targetDate = current.toLocalDate();
        // 跨午夜窗口且当前时刻落入前半段（>= start），解禁终点位于次日 end
        if (window.crossesMidnight() && !current.toLocalTime().isBefore(window.start())) {
            targetDate = targetDate.plusDays(1);
        }
        Instant currentInstant = current.toInstant();
        Instant candidateEnd = resolveLocalBoundaryAfter(targetDate, window.end(), currentInstant);

        // 检查 [currentInstant, candidateEnd) 区间内是否存在夏令时秋回重叠跳变：
        // 若秋回后的墙钟时间不再命中该每日窗口（如 [01:30, 02:30) 在 02:00 EDT 回拨至 01:00 EST），
        // 则窗口实际在跳变瞬间提前结束，绝不吞掉回拨后重新出现的合法触发窗口
        ZoneRules rules = zoneId.getRules();
        ZoneOffsetTransition transition = rules.nextTransition(currentInstant);
        while (transition != null && transition.getInstant().isBefore(candidateEnd)) {
            if (transition.isOverlap() && !window.contains(transition.getDateTimeAfter().toLocalTime())) {
                return transition.getInstant();
            }
            transition = rules.nextTransition(transition.getInstant());
        }
        return candidateEnd;
    }

    /**
     * 将目标本地 {@code (date, time)} 转换为严格晚于 {@code current} 的精确 UTC {@link Instant}，
     * 正确处理夏令时春跳缺口（直接对齐至缺口结束瞬间）与秋回重叠（优先取严格晚于当前时刻的最早偏移）。
     */
    private Instant resolveLocalBoundaryAfter(LocalDate date, LocalTime time, Instant current) {
        LocalDateTime ldt = LocalDateTime.of(date, time);
        ZoneRules rules = zoneId.getRules();
        ZoneOffsetTransition transition = rules.getTransition(ldt);
        if (transition != null) {
            if (transition.isGap()) {
                // 春跳缺口：墙钟已直接越过该不存在时刻，缺口结束瞬间即窗口解禁点
                return transition.getInstant();
            }
            if (transition.isOverlap()) {
                Instant earlier = ldt.atOffset(transition.getOffsetBefore()).toInstant();
                if (earlier.isAfter(current)) {
                    return earlier;
                }
                return ldt.atOffset(transition.getOffsetAfter()).toInstant();
            }
        }
        return ldt.atZone(zoneId).toInstant();
    }

    private static List<CompiledRange> mergeRanges(List<CompiledRange> raw) {
        if (raw.size() <= 1) {
            return raw;
        }
        List<CompiledRange> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(CompiledRange::startInclusive).thenComparing(CompiledRange::endExclusive));
        List<CompiledRange> merged = new ArrayList<>(sorted.size());
        CompiledRange current = sorted.get(0);
        for (int i = 1; i < sorted.size(); i++) {
            CompiledRange next = sorted.get(i);
            if (!next.startInclusive().isAfter(current.endExclusive())) {
                Instant newEnd = later(current.endExclusive(), next.endExclusive());
                current = new CompiledRange(current.startInclusive(), newEnd);
            } else {
                merged.add(current);
                current = next;
            }
        }
        merged.add(current);
        return merged;
    }

    private static ParsedTimestamp parseRangeTimestamp(String text, ZoneId defaultZone, String fieldName) {
        // 先尝试带偏移的 ISO-8601（含 Z / +08:00），再回落按日历 zoneId 解析本地日期时间
        try {
            OffsetDateTime odt = OffsetDateTime.parse(text);
            return new ParsedTimestamp(odt.toInstant(), odt.toString());
        } catch (DateTimeParseException ignored) {
            // 回落至 LocalDateTime
        }
        try {
            LocalDateTime ldt = LocalDateTime.parse(text);
            ZonedDateTime zdt = ldt.atZone(defaultZone);
            return new ParsedTimestamp(zdt.toInstant(), ldt.format(LOCAL_DATE_TIME_FORMAT));
        } catch (DateTimeParseException ex) {
            throw invalidRules("excludedRanges." + fieldName
                    + " 时间格式非法（期望 ISO-8601 如 2026-05-01T00:00:00 或带时区偏移）: " + text, ex);
        }
    }

    private static LocalTime parseLocalTime(String text, String fieldName) {
        try {
            LocalTime parsed = LocalTime.parse(text);
            if (parsed.getNano() != 0) {
                throw invalidRules("excludedDailyWindows." + fieldName + " 不支持亚秒精度: " + text);
            }
            return parsed;
        } catch (DateTimeParseException ex) {
            throw invalidRules("excludedDailyWindows." + fieldName
                    + " 时刻格式非法（期望 HH:mm 或 HH:mm:ss）: " + text, ex);
        }
    }

    private static List<String> extractStringList(Object raw, String fieldName) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw invalidRules(fieldName + " 必须为 JSON 数组");
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String str)) {
                throw invalidRules(fieldName + " 数组元素必须为字符串");
            }
            result.add(str);
        }
        return result;
    }

    private static List<ExclusionCalendarRules.DateTimeRange> extractRanges(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw invalidRules("excludedRanges 必须为 JSON 数组");
        }
        List<ExclusionCalendarRules.DateTimeRange> result = new ArrayList<>(list.size());
        for (Object item : list) {
            Map<?, ?> obj = requireBoundObject(item, "excludedRanges");
            result.add(new ExclusionCalendarRules.DateTimeRange(
                    extractOptionalStringField(obj, "start", "excludedRanges"),
                    extractOptionalStringField(obj, "end", "excludedRanges")
            ));
        }
        return result;
    }

    private static List<ExclusionCalendarRules.DailyTimeWindow> extractDailyWindows(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw invalidRules("excludedDailyWindows 必须为 JSON 数组");
        }
        List<ExclusionCalendarRules.DailyTimeWindow> result = new ArrayList<>(list.size());
        for (Object item : list) {
            Map<?, ?> obj = requireBoundObject(item, "excludedDailyWindows");
            result.add(new ExclusionCalendarRules.DailyTimeWindow(
                    extractOptionalStringField(obj, "start", "excludedDailyWindows"),
                    extractOptionalStringField(obj, "end", "excludedDailyWindows")
            ));
        }
        return result;
    }

    private static Map<?, ?> requireBoundObject(Object item, String fieldName) {
        if (!(item instanceof Map<?, ?> obj)) {
            throw invalidRules(fieldName + " 数组元素必须为包含 start / end 的 JSON 对象");
        }
        for (Object rawKey : obj.keySet()) {
            String key = String.valueOf(rawKey);
            if (!ALLOWED_BOUND_KEYS.contains(key)) {
                throw invalidRules(fieldName + " 条目包含未知字段（仅允许 start / end）: " + key);
            }
        }
        return obj;
    }

    private static String extractOptionalStringField(Map<?, ?> obj, String key, String fieldName) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (!(val instanceof String str)) {
            throw invalidRules(fieldName + "." + key + " 必须为字符串");
        }
        return str;
    }

    private static void checkLimit(List<?> list, String fieldName) {
        if (list.size() > MAX_RULE_ENTRIES_PER_CATEGORY) {
            throw invalidRules(fieldName + " 条目数不能超过 " + MAX_RULE_ENTRIES_PER_CATEGORY
                    + "（当前 " + list.size() + "）");
        }
    }

    private static Instant later(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? a : b;
    }

    private static JobValidationException invalidRules(String message) {
        return new JobValidationException(JobValidationException.CODE_INVALID_CALENDAR_RULES, message);
    }

    private static JobValidationException invalidRules(String message, Throwable cause) {
        return new JobValidationException(JobValidationException.CODE_INVALID_CALENDAR_RULES, message, cause);
    }

    private record ParsedTimestamp(Instant instant, String normalizedText) {
    }

    private record CompiledRange(Instant startInclusive, Instant endExclusive) {
    }

    private record CompiledDailyWindow(LocalTime start, LocalTime end) {

        boolean crossesMidnight() {
            return start.isAfter(end);
        }

        boolean contains(LocalTime time) {
            if (crossesMidnight()) {
                return !time.isBefore(start) || time.isBefore(end);
            }
            return !time.isBefore(start) && time.isBefore(end);
        }
    }
}
