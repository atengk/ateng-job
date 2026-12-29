/**
 * ExclusionCalendar 规则序列化、规范化校验与批量导入 JSON 解析单元测试。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { describe, expect, it } from 'vitest';
import {
  createEmptyCalendarRulesDraft,
  formatCalendarExportFilename,
  fromCalendarRulesPayload,
  parseCalendarImportBundle,
  summarizeCalendarRules,
  validateAndNormalizeCalendarRules,
} from './calendarRules';

describe('calendarRules 规则校验、序列化与批量导入解析', () => {
  it('规范化 4 类规则：日期排序去重、星期简写归一、跨午夜时段放行并补齐秒', () => {
    const result = validateAndNormalizeCalendarRules({
      excludedDates: ['2026-10-01', '2026-01-01', '2026-10-01'],
      excludedRanges: [
        { start: '2026-05-01T00:00:00', end: '2026-05-05T23:59:59' },
        { start: '2026-06-01T09:00', end: '2026-06-01T12:00' },
      ],
      excludedDaysOfWeek: ['SUN', 'saturday', 'SAT'],
      excludedDailyWindows: [
        { start: '22:00', end: '06:00' },
        { start: '12:00:00', end: '13:30:00' },
      ],
    });

    expect(result.ok).toBe(true);
    if (!result.ok) return;
    expect(result.rules).toEqual({
      excludedDates: ['2026-01-01', '2026-10-01'],
      excludedRanges: [
        { start: '2026-05-01T00:00:00', end: '2026-05-05T23:59:59' },
        { start: '2026-06-01T09:00:00', end: '2026-06-01T12:00:00' },
      ],
      excludedDaysOfWeek: ['SATURDAY', 'SUNDAY'],
      excludedDailyWindows: [
        { start: '22:00:00', end: '06:00:00' },
        { start: '12:00:00', end: '13:30:00' },
      ],
    });
    expect(result.summaryCount).toBe(8);
  });

  it('拒绝非法日历日期、倒挂起止区间、非法星期与起止相同的每日时段', () => {
    const result = validateAndNormalizeCalendarRules({
      excludedDates: ['2026-02-31', 'not-a-date'],
      excludedRanges: [{ start: '2026-05-05T10:00:00', end: '2026-05-01T10:00:00' }],
      excludedDaysOfWeek: ['FUNDAY'],
      excludedDailyWindows: [{ start: '09:00', end: '09:00:00' }],
    });

    expect(result.ok).toBe(false);
    if (result.ok) return;
    expect(result.errors.some((e) => e.includes('2026-02-31'))).toBe(true);
    expect(result.errors.some((e) => e.includes('not-a-date'))).toBe(true);
    expect(result.errors.some((e) => e.includes('早于'))).toBe(true);
    expect(result.errors.some((e) => e.includes('FUNDAY'))).toBe(true);
    expect(result.errors.some((e) => e.includes('不能相同'))).toBe(true);
  });

  it('支持从 rules 对象或 rulesJson 字符串回填编辑器草稿并生成中文摘要', () => {
    const fromJson = fromCalendarRulesPayload(
      undefined,
      JSON.stringify({
        excludedDates: ['2026-05-01'],
        excludedDaysOfWeek: ['SAT', 'SUN'],
      }),
    );
    expect(fromJson.excludedDates).toEqual(['2026-05-01']);
    expect(fromJson.excludedDaysOfWeek).toEqual(['SATURDAY', 'SUNDAY']);
    expect(summarizeCalendarRules(fromJson)).toBe('1 个日期 · 2 个星期');
    expect(summarizeCalendarRules(createEmptyCalendarRulesDraft())).toBe('未配置排除规则');
  });

  it('兼容解析标准导出封套、日历数组与单日历对象并拒绝重复 calendarKey', () => {
    const envelope = parseCalendarImportBundle(
      JSON.stringify({
        formatVersion: '1.0',
        calendars: [
          {
            calendarKey: 'cn-holidays-2026',
            displayName: '中国法定节假日 2026',
            zoneId: 'Asia/Shanghai',
            rules: {
              excludedDates: ['2026-10-01', '2026-10-02'],
              excludedDaysOfWeek: ['SAT'],
            },
          },
        ],
      }),
    );
    expect(envelope.ok).toBe(true);
    if (envelope.ok) {
      expect(envelope.calendars).toHaveLength(1);
      expect(envelope.calendars[0].rules?.excludedDaysOfWeek).toEqual(['SATURDAY']);
    }

    const arrayFormat = parseCalendarImportBundle(
      JSON.stringify([
        {
          calendarKey: 'maint-win',
          zoneId: 'UTC',
          rules: { excludedDailyWindows: [{ start: '02:00', end: '04:00' }] },
        },
      ]),
    );
    expect(arrayFormat.ok).toBe(true);

    const dup = parseCalendarImportBundle(
      JSON.stringify({
        calendars: [
          { calendarKey: 'dup-cal', zoneId: 'UTC', rules: {} },
          { calendarKey: 'dup-cal', zoneId: 'UTC', rules: {} },
        ],
      }),
    );
    expect(dup.ok).toBe(false);
    if (!dup.ok) {
      expect(dup.error).toContain('重复');
    }

    // 拒绝畸形空对象区间与超出 ±18:00 的非法时区偏移
    const malformedRange = parseCalendarImportBundle(
      JSON.stringify({
        calendars: [{ calendarKey: 'bad-range', zoneId: 'UTC', rules: { excludedRanges: [{}] } }],
      }),
    );
    expect(malformedRange.ok).toBe(false);

    const badOffset = validateAndNormalizeCalendarRules({
      excludedDates: [],
      excludedRanges: [{ start: '2026-05-01T00:00:00+18:30', end: '2026-05-02T00:00:00+18:30' }],
      excludedDaysOfWeek: [],
      excludedDailyWindows: [],
    });
    expect(badOffset.ok).toBe(false);
  });

  it('生成安全的导出 JSON 文件名', () => {
    expect(formatCalendarExportFilename('tenant-a', ['cn-holidays-2026'])).toBe(
      'ateng-job-calendar-cn-holidays-2026.json',
    );
    expect(formatCalendarExportFilename('tenant/a')).toMatch(/^ateng-job-calendars-tenant_a-\d{8}\.json$/);
  });
});
