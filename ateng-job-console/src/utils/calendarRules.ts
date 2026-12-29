/**
 * ExclusionCalendar 4 类结构化排除规则的草稿转换、前端校验、规范化序列化与年度批量导入 JSON 解析工具。
 *
 * 主流程与后端 `ExclusionCalendarEvaluator` 保持严格语义一致：
 * 1. `excludedDates`：严格校验真实公历 `YYYY-MM-DD`（拒绝 `2026-02-31`），去重并升序排列；
 * 2. `excludedRanges`：支持本地 ISO-8601 或带时区偏移字符串（偏移上限 `±18:00`），校验半开区间 `start < end`；
 * 3. `excludedDaysOfWeek`：兼容 3 字母简写与完整英文星期并按周一至周日顺序归一化；
 * 4. `excludedDailyWindows`：支持跨午夜时段（如 `22:00:00~06:00:00`），拒绝起止时刻相同。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import type { CalendarBundleItem, ExclusionCalendarRulesPayload } from '../api/types';

export interface CalendarDateTimeRangeDraft {
  start: string;
  end: string;
}

export interface CalendarDailyWindowDraft {
  start: string;
  end: string;
}

export interface CalendarRulesDraft {
  excludedDates: string[];
  excludedRanges: CalendarDateTimeRangeDraft[];
  excludedDaysOfWeek: string[];
  excludedDailyWindows: CalendarDailyWindowDraft[];
}

export interface WeekdayOption {
  value: string;
  shortLabel: string;
  fullLabel: string;
}

export const WEEKDAY_OPTIONS: readonly WeekdayOption[] = [
  { value: 'MONDAY', shortLabel: '周一', fullLabel: '星期一' },
  { value: 'TUESDAY', shortLabel: '周二', fullLabel: '星期二' },
  { value: 'WEDNESDAY', shortLabel: '周三', fullLabel: '星期三' },
  { value: 'THURSDAY', shortLabel: '周四', fullLabel: '星期四' },
  { value: 'FRIDAY', shortLabel: '周五', fullLabel: '星期五' },
  { value: 'SATURDAY', shortLabel: '周六', fullLabel: '星期六' },
  { value: 'SUNDAY', shortLabel: '周日', fullLabel: '星期日' },
] as const;

const DAY_ALIASES: Record<string, string> = {
  MON: 'MONDAY',
  MONDAY: 'MONDAY',
  TUE: 'TUESDAY',
  TUESDAY: 'TUESDAY',
  WED: 'WEDNESDAY',
  WEDNESDAY: 'WEDNESDAY',
  THU: 'THURSDAY',
  THURSDAY: 'THURSDAY',
  FRI: 'FRIDAY',
  FRIDAY: 'FRIDAY',
  SAT: 'SATURDAY',
  SATURDAY: 'SATURDAY',
  SUN: 'SUNDAY',
  SUNDAY: 'SUNDAY',
};

const WEEKDAY_ORDER = new Map<string, number>(
  WEEKDAY_OPTIONS.map((item, index) => [item.value, index]),
);

const ISO_DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;
const LOCAL_TIME_RE = /^(\d{2}):(\d{2})(?::(\d{2}))?$/;
const ISO_DATETIME_RE =
  /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?(?:(Z|[+-]\d{2}:\d{2}))?$/;

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

function isValidCalendarDate(year: number, month: number, day: number): boolean {
  if (month < 1 || month > 12 || day < 1 || day > 31) {
    return false;
  }
  const d = new Date(Date.UTC(year, month - 1, day));
  return (
    d.getUTCFullYear() === year &&
    d.getUTCMonth() === month - 1 &&
    d.getUTCDate() === day
  );
}

/**
 * 解析并校验固定日期（严格 YYYY-MM-DD，拦截 2026-02-31 类非法公历日期）。
 */
export function parseStrictIsoDate(raw: string): string | null {
  const trimmed = raw.trim();
  const match = ISO_DATE_RE.exec(trimmed);
  if (!match) {
    return null;
  }
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  if (!isValidCalendarDate(year, month, day)) {
    return null;
  }
  return `${year}-${pad2(month)}-${pad2(day)}`;
}

/**
 * 解析并归一化每日时刻（允许 HH:mm 或 HH:mm:ss，统一输出 HH:mm:ss）。
 */
export function parseStrictLocalTime(raw: string): string | null {
  const trimmed = raw.trim();
  const match = LOCAL_TIME_RE.exec(trimmed);
  if (!match) {
    return null;
  }
  const hour = Number(match[1]);
  const minute = Number(match[2]);
  const second = match[3] !== undefined ? Number(match[3]) : 0;
  if (hour > 23 || minute > 59 || second > 59) {
    return null;
  }
  return `${pad2(hour)}:${pad2(minute)}:${pad2(second)}`;
}

interface ParsedRangeBound {
  normalized: string;
  hasOffset: boolean;
  comparableMs: number;
}

function parseRangeBound(raw: string): ParsedRangeBound | null {
  const trimmed = raw.trim();
  const match = ISO_DATETIME_RE.exec(trimmed);
  if (!match) {
    return null;
  }
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = match[6] !== undefined ? Number(match[6]) : 0;
  const offset = match[7];

  if (
    !isValidCalendarDate(year, month, day) ||
    hour > 23 ||
    minute > 59 ||
    second > 59
  ) {
    return null;
  }

  const base = `${year}-${pad2(month)}-${pad2(day)}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}`;
  if (offset) {
    // 校验偏移小时/分钟范围（与 Java ZoneOffset 上限 ±18:00 对齐，拒绝 +18:30 或 +25:99）
    if (offset !== 'Z') {
      const offH = Number(offset.slice(1, 3));
      const offM = Number(offset.slice(4, 6));
      if (offH > 18 || offM > 59 || (offH === 18 && offM > 0)) {
        return null;
      }
    }
    const ms = Date.parse(`${base}${offset}`);
    if (!Number.isFinite(ms)) {
      return null;
    }
    return { normalized: `${base}${offset}`, hasOffset: true, comparableMs: ms };
  }

  // 无偏移本地日期时间使用 UTC 基准毫秒数做同口径序关系比较
  const ms = Date.UTC(year, month - 1, day, hour, minute, second);
  return { normalized: base, hasOffset: false, comparableMs: ms };
}

export function createEmptyCalendarRulesDraft(): CalendarRulesDraft {
  return {
    excludedDates: [],
    excludedRanges: [],
    excludedDaysOfWeek: [],
    excludedDailyWindows: [],
  };
}

/**
 * 从控制面返回的 rules 对象或 rulesJson 字符串回填表单草稿，自动归一星期简写。
 */
export function fromCalendarRulesPayload(
  rules?: ExclusionCalendarRulesPayload | null,
  rulesJson?: string | null,
): CalendarRulesDraft {
  let source: ExclusionCalendarRulesPayload | null | undefined = rules;
  if (!source && rulesJson && rulesJson.trim().length > 0) {
    try {
      const parsed = JSON.parse(rulesJson) as unknown;
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        source = parsed as ExclusionCalendarRulesPayload;
      }
    } catch {
      return createEmptyCalendarRulesDraft();
    }
  }
  if (!source) {
    return createEmptyCalendarRulesDraft();
  }

  const normalizedDays = Array.from(
    new Set(
      (source.excludedDaysOfWeek ?? [])
        .map((day) => DAY_ALIASES[day.trim().toUpperCase()])
        .filter((v): v is string => Boolean(v)),
    ),
  ).sort((a, b) => (WEEKDAY_ORDER.get(a) ?? 99) - (WEEKDAY_ORDER.get(b) ?? 99));

  return {
    excludedDates: [...(source.excludedDates ?? [])],
    excludedRanges: (source.excludedRanges ?? []).map((item) => ({
      start: item.start ?? '',
      end: item.end ?? '',
    })),
    excludedDaysOfWeek: normalizedDays,
    excludedDailyWindows: (source.excludedDailyWindows ?? []).map((item) => ({
      start: item.start ?? '',
      end: item.end ?? '',
    })),
  };
}

export type CalendarRulesValidationResult =
  | {
      ok: true;
      rules: ExclusionCalendarRulesPayload;
      summaryCount: number;
    }
  | {
      ok: false;
      errors: string[];
    };

/**
 * 严格校验并规范化 4 类排除规则，输出可直接提交给控制面 REST API 的标准载荷。
 */
export function validateAndNormalizeCalendarRules(
  draft: CalendarRulesDraft,
): CalendarRulesValidationResult {
  const errors: string[] = [];

  // 1. 固定排除日期：校验公历合法性并去重排序
  const dateSet = new Set<string>();
  for (const rawDate of draft.excludedDates) {
    const trimmed = rawDate.trim();
    if (trimmed.length === 0) {
      continue;
    }
    const normalized = parseStrictIsoDate(trimmed);
    if (!normalized) {
      errors.push(`固定排除日期格式非法（期望 YYYY-MM-DD）：${rawDate}`);
      continue;
    }
    dateSet.add(normalized);
  }
  const excludedDates = Array.from(dateSet).sort();

  // 2. 精确日期时间区间：校验 ISO-8601 与 start < end
  const excludedRanges: Array<{ start: string; end: string }> = [];
  draft.excludedRanges.forEach((range, idx) => {
    const startRaw = range.start.trim();
    const endRaw = range.end.trim();
    if (startRaw.length === 0 && endRaw.length === 0) {
      return;
    }
    if (startRaw.length === 0 || endRaw.length === 0) {
      errors.push(`第 ${idx + 1} 条排除区间的开始与结束时间均不能为空`);
      return;
    }
    const parsedStart = parseRangeBound(startRaw);
    const parsedEnd = parseRangeBound(endRaw);
    if (!parsedStart) {
      errors.push(`第 ${idx + 1} 条排除区间开始时间格式非法（期望 YYYY-MM-DDTHH:mm:ss）：${startRaw}`);
      return;
    }
    if (!parsedEnd) {
      errors.push(`第 ${idx + 1} 条排除区间结束时间格式非法（期望 YYYY-MM-DDTHH:mm:ss）：${endRaw}`);
      return;
    }
    if (parsedStart.hasOffset === parsedEnd.hasOffset && parsedStart.comparableMs >= parsedEnd.comparableMs) {
      errors.push(`第 ${idx + 1} 条排除区间开始时间必须严格早于结束时间：[${startRaw}, ${endRaw})`);
      return;
    }
    excludedRanges.push({ start: parsedStart.normalized, end: parsedEnd.normalized });
  });

  // 3. 每周排除星期：校验并归一至 MONDAY..SUNDAY 顺序
  const daySet = new Set<string>();
  for (const rawDay of draft.excludedDaysOfWeek) {
    const trimmed = rawDay.trim();
    if (trimmed.length === 0) {
      continue;
    }
    const canonical = DAY_ALIASES[trimmed.toUpperCase()];
    if (!canonical) {
      errors.push(`非法排除星期值（仅支持 MONDAY..SUNDAY）：${rawDay}`);
      continue;
    }
    daySet.add(canonical);
  }
  const excludedDaysOfWeek = Array.from(daySet).sort(
    (a, b) => (WEEKDAY_ORDER.get(a) ?? 99) - (WEEKDAY_ORDER.get(b) ?? 99),
  );

  // 4. 每日排除时段：支持跨午夜（start > end），拒绝起止相同
  const excludedDailyWindows: Array<{ start: string; end: string }> = [];
  draft.excludedDailyWindows.forEach((win, idx) => {
    const startRaw = win.start.trim();
    const endRaw = win.end.trim();
    if (startRaw.length === 0 && endRaw.length === 0) {
      return;
    }
    if (startRaw.length === 0 || endRaw.length === 0) {
      errors.push(`第 ${idx + 1} 条每日排除时段的开始与结束时刻均不能为空`);
      return;
    }
    const parsedStart = parseStrictLocalTime(startRaw);
    const parsedEnd = parseStrictLocalTime(endRaw);
    if (!parsedStart) {
      errors.push(`第 ${idx + 1} 条每日排除时段开始时刻格式非法（期望 HH:mm 或 HH:mm:ss）：${startRaw}`);
      return;
    }
    if (!parsedEnd) {
      errors.push(`第 ${idx + 1} 条每日排除时段结束时刻格式非法（期望 HH:mm 或 HH:mm:ss）：${endRaw}`);
      return;
    }
    if (parsedStart === parsedEnd) {
      errors.push(`第 ${idx + 1} 条每日排除时段起止时刻不能相同（全天排除请使用固定日期或星期）：${startRaw}`);
      return;
    }
    excludedDailyWindows.push({ start: parsedStart, end: parsedEnd });
  });

  if (errors.length > 0) {
    return { ok: false, errors };
  }

  const summaryCount =
    excludedDates.length +
    excludedRanges.length +
    excludedDaysOfWeek.length +
    excludedDailyWindows.length;

  return {
    ok: true,
    rules: {
      excludedDates,
      excludedRanges,
      excludedDaysOfWeek,
      excludedDailyWindows,
    },
    summaryCount,
  };
}

/**
 * 将日历规则汇总为高可读中文摘要（用于列表页紧凑展示）。
 */
export function summarizeCalendarRules(rules?: ExclusionCalendarRulesPayload | null): string {
  if (!rules) {
    return '未配置排除规则';
  }
  const parts: string[] = [];
  if ((rules.excludedDates?.length ?? 0) > 0) {
    parts.push(`${rules.excludedDates!.length} 个日期`);
  }
  if ((rules.excludedRanges?.length ?? 0) > 0) {
    parts.push(`${rules.excludedRanges!.length} 个区间`);
  }
  if ((rules.excludedDaysOfWeek?.length ?? 0) > 0) {
    parts.push(`${rules.excludedDaysOfWeek!.length} 个星期`);
  }
  if ((rules.excludedDailyWindows?.length ?? 0) > 0) {
    parts.push(`${rules.excludedDailyWindows!.length} 个时段`);
  }
  return parts.length > 0 ? parts.join(' · ') : '未配置排除规则';
}

export type CalendarImportParseResult =
  | {
      ok: true;
      calendars: CalendarBundleItem[];
    }
  | {
      ok: false;
      error: string;
    };

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/**
 * 解析年度节假日批量导入 JSON（兼容导出封套 { calendars: [...] }、日历数组与单个日历对象）。
 */
export function parseCalendarImportBundle(rawJson: string): CalendarImportParseResult {
  const trimmed = rawJson.trim();
  if (trimmed.length === 0) {
    return { ok: false, error: '请先粘贴或选择年度节假日 JSON 内容' };
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch (err) {
    return {
      ok: false,
      error: `JSON 语法错误：${err instanceof Error ? err.message : String(err)}`,
    };
  }

  let rawItems: unknown[];
  if (Array.isArray(parsed)) {
    rawItems = parsed;
  } else if (isPlainRecord(parsed) && Array.isArray(parsed.calendars)) {
    rawItems = parsed.calendars;
  } else if (isPlainRecord(parsed) && typeof parsed.calendarKey === 'string') {
    rawItems = [parsed];
  } else {
    return {
      ok: false,
      error: 'JSON 结构非法：期望导出封套 { "calendars": [...] } 或日历条目数组',
    };
  }

  if (rawItems.length === 0) {
    return { ok: false, error: '导入日历列表不能为空' };
  }

  const seenKeys = new Set<string>();
  const calendars: CalendarBundleItem[] = [];

  for (let i = 0; i < rawItems.length; i++) {
    const item = rawItems[i];
    if (!isPlainRecord(item)) {
      return { ok: false, error: `第 ${i + 1} 条日历必须为 JSON 对象` };
    }
    const calendarKey = typeof item.calendarKey === 'string' ? item.calendarKey.trim() : '';
    if (!calendarKey) {
      return { ok: false, error: `第 ${i + 1} 条日历缺少必填字段 calendarKey` };
    }
    if (seenKeys.has(calendarKey)) {
      return { ok: false, error: `导入数据包含重复的 calendarKey：${calendarKey}` };
    }
    seenKeys.add(calendarKey);

    const zoneId =
      typeof item.zoneId === 'string' && item.zoneId.trim().length > 0
        ? item.zoneId.trim()
        : 'Asia/Shanghai';

    let rawRules: ExclusionCalendarRulesPayload | undefined;
    if (item.rules !== undefined && item.rules !== null) {
      if (!isPlainRecord(item.rules)) {
        return { ok: false, error: `日历 ${calendarKey} 的 rules 字段必须为 JSON 对象` };
      }
      rawRules = item.rules as ExclusionCalendarRulesPayload;
    }

    const rawExcludedRanges = rawRules?.excludedRanges;
    const excludedRanges: CalendarDateTimeRangeDraft[] = [];
    if (rawExcludedRanges !== undefined && rawExcludedRanges !== null) {
      if (!Array.isArray(rawExcludedRanges)) {
        return { ok: false, error: `日历 ${calendarKey} 的 excludedRanges 必须为数组` };
      }
      for (let rIdx = 0; rIdx < rawExcludedRanges.length; rIdx++) {
        const r = rawExcludedRanges[rIdx];
        if (!isPlainRecord(r) || typeof r.start !== 'string' || typeof r.end !== 'string') {
          return {
            ok: false,
            error: `日历 ${calendarKey} 的第 ${rIdx + 1} 条 excludedRanges 必须为包含字符串 start/end 的对象`,
          };
        }
        if (r.start.trim().length === 0 || r.end.trim().length === 0) {
          return {
            ok: false,
            error: `日历 ${calendarKey} 的第 ${rIdx + 1} 条 excludedRanges 起止时间不能为空`,
          };
        }
        excludedRanges.push({ start: r.start, end: r.end });
      }
    }

    const rawDailyWindows = rawRules?.excludedDailyWindows;
    const excludedDailyWindows: CalendarDailyWindowDraft[] = [];
    if (rawDailyWindows !== undefined && rawDailyWindows !== null) {
      if (!Array.isArray(rawDailyWindows)) {
        return { ok: false, error: `日历 ${calendarKey} 的 excludedDailyWindows 必须为数组` };
      }
      for (let wIdx = 0; wIdx < rawDailyWindows.length; wIdx++) {
        const w = rawDailyWindows[wIdx];
        if (!isPlainRecord(w) || typeof w.start !== 'string' || typeof w.end !== 'string') {
          return {
            ok: false,
            error: `日历 ${calendarKey} 的第 ${wIdx + 1} 条 excludedDailyWindows 必须为包含字符串 start/end 的对象`,
          };
        }
        if (w.start.trim().length === 0 || w.end.trim().length === 0) {
          return {
            ok: false,
            error: `日历 ${calendarKey} 的第 ${wIdx + 1} 条 excludedDailyWindows 起止时刻不能为空`,
          };
        }
        excludedDailyWindows.push({ start: w.start, end: w.end });
      }
    }

    const draft: CalendarRulesDraft = {
      excludedDates: Array.isArray(rawRules?.excludedDates)
        ? rawRules!.excludedDates.map((d) => String(d))
        : [],
      excludedRanges,
      excludedDaysOfWeek: Array.isArray(rawRules?.excludedDaysOfWeek)
        ? rawRules!.excludedDaysOfWeek.map((d) => String(d))
        : [],
      excludedDailyWindows,
    };

    const validated = validateAndNormalizeCalendarRules(draft);
    if (!validated.ok) {
      return { ok: false, error: `日历 ${calendarKey} 规则非法：${validated.errors[0]}` };
    }

    calendars.push({
      calendarKey,
      displayName:
        typeof item.displayName === 'string' && item.displayName.trim().length > 0
          ? item.displayName.trim()
          : calendarKey,
      description:
        typeof item.description === 'string' && item.description.trim().length > 0
          ? item.description.trim()
          : undefined,
      zoneId,
      rules: validated.rules,
    });
  }

  return { ok: true, calendars };
}

/**
 * 构造安全的年度节假日导出 JSON 文件名。
 */
export function formatCalendarExportFilename(tenantId?: string, keys?: string[]): string {
  const sanitize = (text: string) => text.replace(/[^a-zA-Z0-9._-]+/g, '_');
  if (keys && keys.length === 1 && keys[0].trim().length > 0) {
    return `ateng-job-calendar-${sanitize(keys[0].trim())}.json`;
  }
  const now = new Date();
  const stamp = `${now.getFullYear()}${pad2(now.getMonth() + 1)}${pad2(now.getDate())}`;
  const tenantPart = tenantId && tenantId.trim().length > 0 ? sanitize(tenantId.trim()) : 'default';
  return `ateng-job-calendars-${tenantPart}-${stamp}.json`;
}
