/**
 * 新建与编辑 ExclusionCalendar 右侧抽屉：可视化编排 4 类结构化排除规则（固定日期、每周星期、每日时段、精确时间区间）并透传乐观锁 version。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useEffect, useRef, useState } from 'react';
import { AlertCircle, Plus, Trash2, X } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { ExclusionCalendarResponse } from '../../api/types';
import {
  WEEKDAY_OPTIONS,
  createEmptyCalendarRulesDraft,
  fromCalendarRulesPayload,
  parseStrictIsoDate,
  validateAndNormalizeCalendarRules,
  type CalendarRulesDraft,
} from '../../utils/calendarRules';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Badge';

export interface CalendarFormDrawerProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  editing: ExclusionCalendarResponse | null;
  canTenantAdmin: boolean;
  onSaved: (saved: ExclusionCalendarResponse, isNew: boolean) => void;
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

const COMMON_ZONES = ['Asia/Shanghai', 'UTC', 'Asia/Tokyo', 'America/New_York', 'Europe/London'];

export function CalendarFormDrawer({
  open,
  onOpenChange,
  editing,
  canTenantAdmin,
  onSaved,
}: CalendarFormDrawerProps) {
  const isNew = editing === null;
  const isGlobalRecord = editing?.tenantId === 'global';

  const [calendarKey, setCalendarKey] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [description, setDescription] = useState('');
  const [zoneId, setZoneId] = useState('Asia/Shanghai');
  const [isGlobal, setIsGlobal] = useState(false);
  const [rules, setRules] = useState<CalendarRulesDraft>(() => createEmptyCalendarRulesDraft());
  const [newDateInput, setNewDateInput] = useState('');
  const [dateHintError, setDateHintError] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [submitting, setSubmitting] = useState(false);
  const sessionSeqRef = useRef(0);
  const rowSeqRef = useRef(0);
  const [windowRowIds, setWindowRowIds] = useState<string[]>([]);
  const [rangeRowIds, setRangeRowIds] = useState<string[]>([]);

  useEffect(() => {
    const seq = ++sessionSeqRef.current;
    if (!open) {
      setSubmitting(false);
      return;
    }
    void seq;
    setFormError(null);
    setFieldErrors({});
    setDateHintError(null);
    setNewDateInput('');
    if (editing) {
      const hydrated = fromCalendarRulesPayload(editing.rules, editing.rulesJson);
      setCalendarKey(editing.calendarKey ?? '');
      setDisplayName(editing.displayName ?? '');
      setDescription(editing.description ?? '');
      setZoneId(editing.zoneId ?? 'Asia/Shanghai');
      setIsGlobal(editing.tenantId === 'global');
      setRules(hydrated);
      setWindowRowIds(hydrated.excludedDailyWindows.map(() => `win-${++rowSeqRef.current}`));
      setRangeRowIds(hydrated.excludedRanges.map(() => `rng-${++rowSeqRef.current}`));
    } else {
      setCalendarKey('');
      setDisplayName('');
      setDescription('');
      setZoneId('Asia/Shanghai');
      setIsGlobal(false);
      setRules(createEmptyCalendarRulesDraft());
      setWindowRowIds([]);
      setRangeRowIds([]);
    }
  }, [open, editing]);

  const handleAddDate = () => {
    const normalized = parseStrictIsoDate(newDateInput);
    if (!normalized) {
      setDateHintError('请输入合法的公历日期（YYYY-MM-DD）');
      return;
    }
    setDateHintError(null);
    setRules((prev) => ({
      ...prev,
      excludedDates: Array.from(new Set([...prev.excludedDates, normalized])).sort(),
    }));
    setNewDateInput('');
  };

  const toggleWeekday = (dayValue: string) => {
    setRules((prev) => {
      const exists = prev.excludedDaysOfWeek.includes(dayValue);
      const next = exists
        ? prev.excludedDaysOfWeek.filter((d) => d !== dayValue)
        : [...prev.excludedDaysOfWeek, dayValue];
      return { ...prev, excludedDaysOfWeek: next };
    });
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setFormError(null);
    const nextFieldErrors: Record<string, string> = {};

    if (isNew && calendarKey.trim().length === 0) {
      nextFieldErrors.calendarKey = 'calendarKey 不能为空';
    }
    if (zoneId.trim().length === 0) {
      nextFieldErrors.zoneId = 'zoneId 不能为空';
    }

    const validated = validateAndNormalizeCalendarRules(rules);
    if (!validated.ok) {
      nextFieldErrors.rules = validated.errors[0];
    }

    setFieldErrors(nextFieldErrors);
    const firstErr = Object.values(nextFieldErrors)[0];
    if (firstErr || !validated.ok) {
      setFormError(firstErr ?? '排除日历规则校验失败');
      return;
    }

    const activeSession = sessionSeqRef.current;
    setSubmitting(true);
    try {
      if (isNew) {
        const created = await adminApi.createCalendar({
          calendarKey: calendarKey.trim(),
          displayName: displayName.trim() || calendarKey.trim(),
          description: description.trim() || undefined,
          zoneId: zoneId.trim(),
          global: canTenantAdmin && isGlobal ? true : undefined,
          rules: validated.rules,
        });
        onSaved(created, true);
        if (sessionSeqRef.current === activeSession) {
          onOpenChange(false);
        }
      } else {
        const updated = await adminApi.updateCalendar(editing.calendarKey ?? '', {
          displayName: displayName.trim() || editing.calendarKey,
          description: description.trim(),
          zoneId: zoneId.trim(),
          global: isGlobalRecord ? true : undefined,
          rules: validated.rules,
          version: editing.version,
        });
        onSaved(updated, false);
        if (sessionSeqRef.current === activeSession) {
          onOpenChange(false);
        }
      }
    } catch (err) {
      if (sessionSeqRef.current !== activeSession) {
        return;
      }
      if (err instanceof AdminApiError && err.status === 409) {
        setFormError(`保存冲突（${err.message}），请刷新日历列表后重试。`);
      } else if (err instanceof AdminApiError) {
        setFormError(err.message);
      } else {
        setFormError('保存 ExclusionCalendar 失败，请稍后重试');
      }
    } finally {
      if (sessionSeqRef.current === activeSession) {
        setSubmitting(false);
      }
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      maxWidthClass="max-w-2xl"
      title={isNew ? '新建排除日历' : `编辑排除日历：${editing.calendarKey}`}
      description={
        isNew
          ? '配置结构化法定节假日、封窗区间与维护时段（零脚本，原生接入 Cron 调度跳过）'
          : `所属域：${editing.tenantId ?? 'default'} · 乐观锁版本 v${editing.version ?? 0}，保存将自动重算关联定义的下次触发时间`
      }
      footer={
        <>
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
            取消
          </Button>
          <Button type="submit" form="ateng-calendar-form" variant="primary" disabled={submitting}>
            {submitting ? '保存中...' : isNew ? '创建日历' : '保存变更'}
          </Button>
        </>
      }
    >
      <form id="ateng-calendar-form" onSubmit={handleSubmit} noValidate className="space-y-4">
        {formError && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{formError}</span>
          </div>
        )}

        <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor="cal-key" className="block text-xs font-medium text-[var(--text-primary)]">
              日历键 (calendarKey) <span className="text-[var(--status-danger)]">*</span>
            </label>
            <input
              id="cal-key"
              type="text"
              value={calendarKey}
              disabled={!isNew}
              aria-invalid={fieldErrors.calendarKey ? 'true' : 'false'}
              aria-describedby={fieldErrors.calendarKey ? 'cal-key-err' : undefined}
              onChange={(e) => {
                setCalendarKey(e.target.value);
                setFieldErrors((prev) => ({ ...prev, calendarKey: '' }));
              }}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              placeholder="cn-holidays-2026"
              className={`${INPUT_CLASS} font-mono-tabular disabled:opacity-60`}
            />
            {fieldErrors.calendarKey && (
              <p id="cal-key-err" className="text-xs text-[var(--status-danger)]">
                {fieldErrors.calendarKey}
              </p>
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor="cal-display-name" className="block text-xs font-medium text-[var(--text-primary)]">
              展示名称
            </label>
            <input
              id="cal-display-name"
              type="text"
              value={displayName}
              onChange={(e) => setDisplayName(e.target.value)}
              placeholder="中国法定节假日 2026"
              className={INPUT_CLASS}
            />
          </div>
        </div>

        <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-[12rem_1fr]">
          <div className="space-y-1">
            <label htmlFor="cal-zone-id" className="block text-xs font-medium text-[var(--text-primary)]">
              生效 IANA 时区 (zoneId) <span className="text-[var(--status-danger)]">*</span>
            </label>
            <input
              id="cal-zone-id"
              list="ateng-cal-zones"
              value={zoneId}
              aria-invalid={fieldErrors.zoneId ? 'true' : 'false'}
              aria-describedby={fieldErrors.zoneId ? 'cal-zone-err' : undefined}
              onChange={(e) => {
                setZoneId(e.target.value);
                setFieldErrors((prev) => ({ ...prev, zoneId: '' }));
              }}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
            <datalist id="ateng-cal-zones">
              {COMMON_ZONES.map((z) => (
                <option key={z} value={z} />
              ))}
            </datalist>
            {fieldErrors.zoneId && (
              <p id="cal-zone-err" className="text-xs text-[var(--status-danger)]">
                {fieldErrors.zoneId}
              </p>
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor="cal-description" className="block text-xs font-medium text-[var(--text-primary)]">
              日历说明
            </label>
            <input
              id="cal-description"
              type="text"
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="适用财务结算与日终批处理跳过窗口"
              className={INPUT_CLASS}
            />
          </div>
        </div>

        {isNew && canTenantAdmin && (
          <label
            htmlFor="cal-global-scope"
            className="flex items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3 py-2 text-xs text-[var(--text-secondary)] cursor-pointer"
          >
            <input
              id="cal-global-scope"
              type="checkbox"
              checked={isGlobal}
              onChange={(e) => setIsGlobal(e.target.checked)}
              className="size-4 accent-[var(--brand)]"
            />
            <span>
              写入平台公共域（<code className="font-mono-tabular">global</code>，所有租户只读引用，仅 TENANT_ADMIN 可维护）
            </span>
          </label>
        )}

        {/* 1. 固定排除日期 */}
        <fieldset className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
          <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
            1. 固定排除日期 (excludedDates)
          </legend>
          <p className="text-[11px] text-[var(--text-muted)]">
            按日历时区跳过指定自然日全天（格式 YYYY-MM-DD，适合法定节假日与封网日）。
          </p>
          <div className="flex flex-wrap items-center gap-2">
            <label htmlFor="cal-add-date" className="visually-hidden">
              新增固定排除日期
            </label>
            <input
              id="cal-add-date"
              type="date"
              value={newDateInput}
              onChange={(e) => {
                setNewDateInput(e.target.value);
                if (dateHintError) setDateHintError(null);
              }}
              className="console-field-input h-8 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
            <Button type="button" size="sm" variant="secondary" onClick={handleAddDate}>
              <Plus className="size-3.5" aria-hidden="true" />
              添加日期
            </Button>
          </div>
          {dateHintError && (
            <p role="alert" className="text-xs text-[var(--status-danger)]">
              {dateHintError}
            </p>
          )}
          {rules.excludedDates.length === 0 ? (
            <p className="text-xs text-[var(--text-muted)]">暂未添加固定排除日期</p>
          ) : (
            <div className="flex flex-wrap gap-1.5">
              {rules.excludedDates.map((d) => (
                <Badge key={d} tone="info" className="gap-1 font-mono-tabular">
                  {d}
                  <button
                    type="button"
                    aria-label={`移除日期 ${d}`}
                    onClick={() =>
                      setRules((prev) => ({
                        ...prev,
                        excludedDates: prev.excludedDates.filter((item) => item !== d),
                      }))
                    }
                    className="rounded-full p-0.5 hover:bg-sky-500/20 cursor-pointer"
                  >
                    <X className="size-3" aria-hidden="true" />
                  </button>
                </Badge>
              ))}
            </div>
          )}
        </fieldset>

        {/* 2. 每周排除星期 */}
        <fieldset className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
          <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
            2. 每周排除星期 (excludedDaysOfWeek)
          </legend>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <p className="text-[11px] text-[var(--text-muted)]">
              勾选每周固定跳过执行的星期（例如仅工作日调度时勾选周六、周日）。
            </p>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() =>
                setRules((prev) => ({
                  ...prev,
                  excludedDaysOfWeek: ['SATURDAY', 'SUNDAY'],
                }))
              }
            >
              快捷勾选周末
            </Button>
          </div>
          <div className="flex flex-wrap gap-2">
            {WEEKDAY_OPTIONS.map((day) => {
              const checked = rules.excludedDaysOfWeek.includes(day.value);
              return (
                <label
                  key={day.value}
                  htmlFor={`cal-dow-${day.value}`}
                  className={`inline-flex items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-xs font-medium transition-colors cursor-pointer ${
                    checked
                      ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                      : 'border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                  }`}
                >
                  <input
                    id={`cal-dow-${day.value}`}
                    type="checkbox"
                    checked={checked}
                    onChange={() => toggleWeekday(day.value)}
                    className="size-3.5 accent-[var(--brand)]"
                  />
                  <span>{day.shortLabel}</span>
                </label>
              );
            })}
          </div>
        </fieldset>

        {/* 3. 每日排除时段 */}
        <fieldset className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
          <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
            3. 每日排除时段 (excludedDailyWindows)
          </legend>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <p className="text-[11px] text-[var(--text-muted)]">
              半开区间 [start, end)，支持跨午夜维护窗（如 22:00:00 ~ 06:00:00）。
            </p>
            <Button
              type="button"
              size="sm"
              variant="secondary"
              onClick={() => {
                setWindowRowIds((prev) => [...prev, `win-${++rowSeqRef.current}`]);
                setRules((prev) => ({
                  ...prev,
                  excludedDailyWindows: [...prev.excludedDailyWindows, { start: '22:00:00', end: '06:00:00' }],
                }));
              }}
            >
              <Plus className="size-3.5" aria-hidden="true" />
              添加时段
            </Button>
          </div>
          {rules.excludedDailyWindows.length === 0 ? (
            <p className="text-xs text-[var(--text-muted)]">暂未配置每日排除时段</p>
          ) : (
            <div className="space-y-2">
              {rules.excludedDailyWindows.map((win, idx) => (
                <div key={windowRowIds[idx] ?? `win-fb-${idx}`} className="flex flex-wrap items-center gap-2">
                  <input
                    type="text"
                    aria-label={`第 ${idx + 1} 条每日时段开始时刻`}
                    value={win.start}
                    onChange={(e) => {
                      const val = e.target.value;
                      setRules((prev) => {
                        const next = [...prev.excludedDailyWindows];
                        next[idx] = { ...next[idx], start: val };
                        return { ...prev, excludedDailyWindows: next };
                      });
                    }}
                    placeholder="22:00:00"
                    className="console-field-input h-8 w-32 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
                  />
                  <span className="text-xs text-[var(--text-muted)]">至</span>
                  <input
                    type="text"
                    aria-label={`第 ${idx + 1} 条每日时段结束时刻`}
                    value={win.end}
                    onChange={(e) => {
                      const val = e.target.value;
                      setRules((prev) => {
                        const next = [...prev.excludedDailyWindows];
                        next[idx] = { ...next[idx], end: val };
                        return { ...prev, excludedDailyWindows: next };
                      });
                    }}
                    placeholder="06:00:00"
                    className="console-field-input h-8 w-32 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
                  />
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    aria-label={`删除第 ${idx + 1} 条每日时段`}
                    onClick={() => {
                      setWindowRowIds((prev) => prev.filter((_, i) => i !== idx));
                      setRules((prev) => ({
                        ...prev,
                        excludedDailyWindows: prev.excludedDailyWindows.filter((_, i) => i !== idx),
                      }));
                    }}
                  >
                    <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                  </Button>
                </div>
              ))}
            </div>
          )}
        </fieldset>

        {/* 4. 精确日期时间排除区间 */}
        <fieldset className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
          <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
            4. 精确日期时间区间 (excludedRanges)
          </legend>
          <div className="flex items-start justify-between gap-3">
            <p className="min-w-0 flex-1 text-[11px] leading-relaxed text-[var(--text-muted)]">
              ISO-8601 半开区间 [start, end)，例如大促封网窗口 2026-11-10T20:00:00 ~ 2026-11-12T08:00:00。
            </p>
            <Button
              type="button"
              size="sm"
              variant="secondary"
              className="shrink-0"
              onClick={() => {
                setRangeRowIds((prev) => [...prev, `rng-${++rowSeqRef.current}`]);
                setRules((prev) => ({
                  ...prev,
                  excludedRanges: [
                    ...prev.excludedRanges,
                    { start: '2026-11-10T20:00:00', end: '2026-11-12T08:00:00' },
                  ],
                }));
              }}
            >
              <Plus className="size-3.5" aria-hidden="true" />
              添加区间
            </Button>
          </div>
          {rules.excludedRanges.length === 0 ? (
            <p className="text-xs text-[var(--text-muted)]">暂未配置精确时间区间</p>
          ) : (
            <div className="space-y-2">
              {rules.excludedRanges.map((range, idx) => (
                <div key={rangeRowIds[idx] ?? `rng-fb-${idx}`} className="flex flex-wrap items-center gap-2">
                  <input
                    type="text"
                    aria-label={`第 ${idx + 1} 条排除区间开始时间`}
                    value={range.start}
                    onChange={(e) => {
                      const val = e.target.value;
                      setRules((prev) => {
                        const next = [...prev.excludedRanges];
                        next[idx] = { ...next[idx], start: val };
                        return { ...prev, excludedRanges: next };
                      });
                    }}
                    placeholder="2026-11-10T20:00:00"
                    className="console-field-input h-8 min-w-44 flex-1 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
                  />
                  <span className="text-xs text-[var(--text-muted)]">至</span>
                  <input
                    type="text"
                    aria-label={`第 ${idx + 1} 条排除区间结束时间`}
                    value={range.end}
                    onChange={(e) => {
                      const val = e.target.value;
                      setRules((prev) => {
                        const next = [...prev.excludedRanges];
                        next[idx] = { ...next[idx], end: val };
                        return { ...prev, excludedRanges: next };
                      });
                    }}
                    placeholder="2026-11-12T08:00:00"
                    className="console-field-input h-8 min-w-44 flex-1 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
                  />
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    aria-label={`删除第 ${idx + 1} 条排除区间`}
                    onClick={() => {
                      setRangeRowIds((prev) => prev.filter((_, i) => i !== idx));
                      setRules((prev) => ({
                        ...prev,
                        excludedRanges: prev.excludedRanges.filter((_, i) => i !== idx),
                      }));
                    }}
                  >
                    <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                  </Button>
                </div>
              ))}
            </div>
          )}
        </fieldset>
      </form>
    </Dialog>
  );
}
