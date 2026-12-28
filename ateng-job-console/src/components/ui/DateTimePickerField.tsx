/**
 * 现代云原生精密日期时间选择器弹窗（基于 @base-ui/react/popover + 纯原生 Date/Intl，零第三方日期库依赖）。
 *
 * <p>主流程：
 * 1. 输入框支持直接键盘编辑精确到秒的本地时间（YYYY/MM/DD HH:mm:ss 或 YYYY-MM-DDTHH:mm:ss），
 *    同时点击右侧日历图标或聚焦展开优雅的定制月历 + 时/分/秒三列精调浮层；
 * 2. 浮层经 Base UI Popover Positioner 自动翻转定位，彻底替代丑陋且难以统一亮/暗风格的浏览器原生 datetime-local 弹窗；
 * 3. 日历单元格遵循周一至周日中文排布，支持上/下月、上/下年、高亮今天、区间起止范围连线着墨与「此刻 / 清空 / 确定」闭环。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import { Popover } from '@base-ui/react/popover';
import {
  Calendar,
  ChevronLeft,
  ChevronRight,
  ChevronsLeft,
  ChevronsRight,
  Clock,
} from 'lucide-react';
import { cn } from './cn';
import { parseDateTimeLocalSeconds } from '../../utils/format';

export interface DateTimePickerFieldProps {
  id: string;
  label: string;
  /** 精确到秒的受控毫秒时间戳 */
  epochMs?: number;
  /** 另一端区间时间戳（用于高亮展示起止范围背景） */
  rangeStartMs?: number;
  rangeEndMs?: number;
  placeholder?: string;
  disabled?: boolean;
  invalid?: boolean;
  describedBy?: string;
  now?: () => number;
  /** 当用户通过日历或输入修改为合法/清空值时回调（输入格式非法时传 rawText 供父级给出校验提示） */
  onCommit: (nextMs: number | undefined, rawText: string) => void;
}

const WEEKDAY_LABELS = ['一', '二', '三', '四', '五', '六', '日'] as const;
const HOURS = Array.from({ length: 24 }, (_, i) => i);
const MINUTES_SECONDS = Array.from({ length: 60 }, (_, i) => i);

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

/** 格式化为高可读桌面展示串：YYYY/MM/DD HH:mm:ss */
export function formatDisplayDateTimeSeconds(epochMs?: number): string {
  if (epochMs === undefined || !Number.isFinite(epochMs)) {
    return '';
  }
  const d = new Date(epochMs);
  return `${d.getFullYear()}/${pad2(d.getMonth() + 1)}/${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

function dayStartMs(year: number, monthIndex: number, day: number): number {
  return new Date(year, monthIndex, day, 0, 0, 0, 0).getTime();
}

function isSameCalendarDay(a: Date, b: Date): boolean {
  return (
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate()
  );
}

interface CalendarCell {
  year: number;
  monthIndex: number;
  day: number;
  inCurrentMonth: boolean;
  dayStart: number;
}

/** 生成 6 行 × 7 列（42 格）固定高度月历网格，切换月份时浮层零抖动 */
function buildMonthGrid(year: number, monthIndex: number): CalendarCell[] {
  const firstOfMonth = new Date(year, monthIndex, 1);
  // 周一=0 .. 周日=6
  const startWeekday = (firstOfMonth.getDay() + 6) % 7;
  const daysInMonth = new Date(year, monthIndex + 1, 0).getDate();
  const prevMonthDays = new Date(year, monthIndex, 0).getDate();
  const cells: CalendarCell[] = [];

  for (let i = startWeekday - 1; i >= 0; i--) {
    const d = prevMonthDays - i;
    const prevDate = new Date(year, monthIndex - 1, d);
    cells.push({
      year: prevDate.getFullYear(),
      monthIndex: prevDate.getMonth(),
      day: prevDate.getDate(),
      inCurrentMonth: false,
      dayStart: dayStartMs(prevDate.getFullYear(), prevDate.getMonth(), prevDate.getDate()),
    });
  }

  for (let d = 1; d <= daysInMonth; d++) {
    cells.push({
      year,
      monthIndex,
      day: d,
      inCurrentMonth: true,
      dayStart: dayStartMs(year, monthIndex, d),
    });
  }

  let nextDay = 1;
  while (cells.length < 42) {
    const nextDate = new Date(year, monthIndex + 1, nextDay);
    cells.push({
      year: nextDate.getFullYear(),
      monthIndex: nextDate.getMonth(),
      day: nextDate.getDate(),
      inCurrentMonth: false,
      dayStart: dayStartMs(nextDate.getFullYear(), nextDate.getMonth(), nextDate.getDate()),
    });
    nextDay++;
  }
  return cells;
}

export function DateTimePickerField({
  id,
  label,
  epochMs,
  rangeStartMs,
  rangeEndMs,
  placeholder = 'YYYY/MM/DD HH:mm:ss',
  disabled = false,
  invalid = false,
  describedBy,
  now = () => Date.now(),
  onCommit,
}: DateTimePickerFieldProps) {
  const [open, setOpen] = useState(false);
  const [inputText, setInputText] = useState(() => formatDisplayDateTimeSeconds(epochMs));

  const anchorDate = useMemo(() => new Date(epochMs ?? now()), [epochMs, now]);
  const [viewYear, setViewYear] = useState(() => anchorDate.getFullYear());
  const [viewMonth, setViewMonth] = useState(() => anchorDate.getMonth());
  const [draftDate, setDraftDate] = useState<Date>(() => new Date(epochMs ?? now()));

  const hourListRef = useRef<HTMLDivElement | null>(null);
  const minuteListRef = useRef<HTMLDivElement | null>(null);
  const secondListRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    setInputText(formatDisplayDateTimeSeconds(epochMs));
  }, [epochMs]);

  const syncPanelFromValue = () => {
    const base = new Date(epochMs ?? now());
    setDraftDate(base);
    setViewYear(base.getFullYear());
    setViewMonth(base.getMonth());
  };

  const handleOpenChange = (nextOpen: boolean) => {
    if (disabled) return;
    if (nextOpen) {
      syncPanelFromValue();
    }
    setOpen(nextOpen);
  };

  // 打开浮层后将时/分/秒滚动列定位至当前选中项居中位置
  useEffect(() => {
    if (!open) return;
    const raf = window.requestAnimationFrame(() => {
      const scrollActive = (container: HTMLDivElement | null) => {
        const active = container?.querySelector<HTMLElement>('[data-active="true"]');
        if (container && active) {
          container.scrollTop = Math.max(0, active.offsetTop - container.clientHeight / 2 + active.clientHeight / 2);
        }
      };
      scrollActive(hourListRef.current);
      scrollActive(minuteListRef.current);
      scrollActive(secondListRef.current);
    });
    return () => window.cancelAnimationFrame(raf);
  }, [open]);

  const today = useMemo(() => new Date(now()), [now]);
  const grid = useMemo(() => buildMonthGrid(viewYear, viewMonth), [viewYear, viewMonth]);

  const normalizedRange = useMemo(() => {
    if (rangeStartMs === undefined || rangeEndMs === undefined) {
      return null;
    }
    const s = new Date(Math.min(rangeStartMs, rangeEndMs));
    const e = new Date(Math.max(rangeStartMs, rangeEndMs));
    return {
      startDay: dayStartMs(s.getFullYear(), s.getMonth(), s.getDate()),
      endDay: dayStartMs(e.getFullYear(), e.getMonth(), e.getDate()),
    };
  }, [rangeStartMs, rangeEndMs]);

  const shiftMonth = (delta: number) => {
    const next = new Date(viewYear, viewMonth + delta, 1);
    setViewYear(next.getFullYear());
    setViewMonth(next.getMonth());
  };

  const commitDraft = (next: Date, closeAfter = false) => {
    const ms = next.getTime();
    setDraftDate(next);
    setViewYear(next.getFullYear());
    setViewMonth(next.getMonth());
    const formatted = formatDisplayDateTimeSeconds(ms);
    setInputText(formatted);
    onCommit(ms, formatted);
    if (closeAfter) {
      setOpen(false);
    }
  };

  const selectDay = (cell: CalendarCell) => {
    const next = new Date(
      cell.year,
      cell.monthIndex,
      cell.day,
      draftDate.getHours(),
      draftDate.getMinutes(),
      draftDate.getSeconds(),
      0,
    );
    commitDraft(next, false);
  };

  const selectTimePart = (part: 'hour' | 'minute' | 'second', val: number) => {
    const next = new Date(draftDate.getTime());
    if (part === 'hour') next.setHours(val);
    if (part === 'minute') next.setMinutes(val);
    if (part === 'second') next.setSeconds(val);
    next.setMilliseconds(0);
    commitDraft(next, false);
  };

  const handleManualInput = (raw: string) => {
    setInputText(raw);
    const trimmed = raw.trim();
    if (trimmed.length === 0) {
      onCommit(undefined, '');
      return;
    }
    const parsed = parseDateTimeLocalSeconds(trimmed);
    if (parsed === null) {
      onCommit(undefined, trimmed);
      return;
    }
    if (Number.isNaN(parsed)) {
      onCommit(Number.NaN, trimmed);
      return;
    }
    const d = new Date(parsed);
    setDraftDate(d);
    setViewYear(d.getFullYear());
    setViewMonth(d.getMonth());
    onCommit(parsed, trimmed);
  };

  return (
    <Popover.Root open={open} onOpenChange={handleOpenChange}>
      <div className="relative inline-flex items-center">
        <input
          id={id}
          type="text"
          inputMode="numeric"
          autoComplete="off"
          spellCheck={false}
          disabled={disabled}
          value={inputText}
          placeholder={placeholder}
          aria-invalid={invalid ? 'true' : 'false'}
          aria-describedby={describedBy}
          onChange={(e) => handleManualInput(e.target.value)}
          className={cn(
            'console-field-input h-8 w-[11.25rem] rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-2.5 pr-8 text-xs font-mono-tabular text-[var(--text-primary)] placeholder:text-[var(--text-muted)] disabled:opacity-50',
            open && 'border-[var(--brand)] ring-2 ring-[var(--brand-soft)]',
          )}
        />
        <Popover.Trigger
          type="button"
          disabled={disabled}
          aria-label={`打开${label}日历面板`}
          title={`选择${label}`}
          className={cn(
            'absolute right-1 inline-flex size-6 items-center justify-center rounded-md text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--brand)] cursor-pointer disabled:pointer-events-none disabled:opacity-40 focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
            open && 'bg-[var(--brand-soft)] text-[var(--brand)]',
          )}
        >
          <Calendar className="size-3.5" aria-hidden="true" />
        </Popover.Trigger>
      </div>

      <Popover.Portal>
        <Popover.Positioner side="bottom" align="start" sideOffset={8} collisionPadding={12} className="z-50">
          <Popover.Popup
            aria-label={`${label}日期时间选择面板`}
            className="console-calendar-popup w-[min(92vw,428px)] overflow-hidden rounded-2xl border border-[var(--border-strong)] bg-[var(--surface-panel)] text-[var(--text-primary)] shadow-2xl focus:outline-none"
          >
            {/* 主体双栏：左侧月历 + 右侧时分秒精密拨盘 */}
            <div className="grid grid-cols-[1fr_144px] divide-x divide-[var(--border-subtle)]">
              {/* 左侧月历区 */}
              <div className="p-3">
                <div className="mb-2.5 flex items-center justify-between gap-1">
                  <div className="flex items-center gap-0.5">
                    <button
                      type="button"
                      aria-label="上一年"
                      onClick={() => shiftMonth(-12)}
                      className="inline-flex size-7 items-center justify-center rounded-lg text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                    >
                      <ChevronsLeft className="size-3.5" aria-hidden="true" />
                    </button>
                    <button
                      type="button"
                      aria-label="上个月"
                      onClick={() => shiftMonth(-1)}
                      className="inline-flex size-7 items-center justify-center rounded-lg text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                    >
                      <ChevronLeft className="size-3.5" aria-hidden="true" />
                    </button>
                  </div>

                  <span className="font-mono-tabular text-xs font-semibold tracking-tight text-[var(--text-primary)]">
                    {viewYear} 年 {pad2(viewMonth + 1)} 月
                  </span>

                  <div className="flex items-center gap-0.5">
                    <button
                      type="button"
                      aria-label="下个月"
                      onClick={() => shiftMonth(1)}
                      className="inline-flex size-7 items-center justify-center rounded-lg text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                    >
                      <ChevronRight className="size-3.5" aria-hidden="true" />
                    </button>
                    <button
                      type="button"
                      aria-label="下一年"
                      onClick={() => shiftMonth(12)}
                      className="inline-flex size-7 items-center justify-center rounded-lg text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                    >
                      <ChevronsRight className="size-3.5" aria-hidden="true" />
                    </button>
                  </div>
                </div>

                {/* 周抬头 */}
                <div className="mb-1 grid grid-cols-7 text-center">
                  {WEEKDAY_LABELS.map((w) => (
                    <span key={w} className="py-1 text-[11px] font-medium text-[var(--text-muted)]">
                      {w}
                    </span>
                  ))}
                </div>

                {/* 42 格日期矩阵 */}
                <div className="grid grid-cols-7 gap-y-0.5">
                  {grid.map((cell) => {
                    const cellDate = new Date(cell.year, cell.monthIndex, cell.day);
                    const isSelected = epochMs !== undefined && isSameCalendarDay(cellDate, draftDate);
                    const isToday = isSameCalendarDay(cellDate, today);
                    const inRange =
                      normalizedRange !== null &&
                      cell.dayStart >= normalizedRange.startDay &&
                      cell.dayStart <= normalizedRange.endDay;
                    const isRangeEdge =
                      normalizedRange !== null &&
                      (cell.dayStart === normalizedRange.startDay || cell.dayStart === normalizedRange.endDay);

                    return (
                      <div
                        key={`${cell.year}-${cell.monthIndex}-${cell.day}`}
                        className={cn(
                          'flex items-center justify-center py-0.5',
                          inRange && !isRangeEdge && 'bg-[var(--brand-soft)]',
                        )}
                      >
                        <button
                          type="button"
                          onClick={() => selectDay(cell)}
                          aria-pressed={isSelected}
                          aria-label={`${cell.year}年${cell.monthIndex + 1}月${cell.day}日`}
                          className={cn(
                            'relative inline-flex size-8 items-center justify-center rounded-lg font-mono-tabular text-xs transition-all cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                            isSelected
                              ? 'bg-[var(--brand)] font-semibold text-[var(--brand-foreground)] shadow-xs'
                              : isRangeEdge
                                ? 'bg-[var(--brand-soft)] font-semibold text-[var(--brand)]'
                                : cell.inCurrentMonth
                                  ? 'text-[var(--text-primary)] hover:bg-[var(--surface-hover)]'
                                  : 'text-[var(--text-muted)]/45 hover:bg-[var(--surface-hover)]/60',
                            isToday && !isSelected && 'ring-1 ring-inset ring-[var(--brand)]/55 font-semibold text-[var(--brand)]',
                          )}
                        >
                          {cell.day}
                        </button>
                      </div>
                    );
                  })}
                </div>
              </div>

              {/* 右侧精确到秒三列滚动拨盘 */}
              <div className="flex flex-col bg-[var(--surface-canvas)]/55">
                <div className="flex h-10 items-center justify-center gap-1.5 border-b border-[var(--border-subtle)] px-2 text-[11px] font-medium text-[var(--text-secondary)]">
                  <Clock className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                  <span className="font-mono-tabular">
                    {pad2(draftDate.getHours())}:{pad2(draftDate.getMinutes())}:{pad2(draftDate.getSeconds())}
                  </span>
                </div>

                <div className="grid grid-cols-3 border-b border-[var(--border-subtle)] py-1 text-center text-[10px] font-medium text-[var(--text-muted)]">
                  <span>时</span>
                  <span>分</span>
                  <span>秒</span>
                </div>

                <div className="grid h-[216px] grid-cols-3 divide-x divide-[var(--border-subtle)]/70">
                  <TimeColumn
                    refEl={hourListRef}
                    items={HOURS}
                    selected={draftDate.getHours()}
                    unitLabel="小时"
                    onPick={(v) => selectTimePart('hour', v)}
                  />
                  <TimeColumn
                    refEl={minuteListRef}
                    items={MINUTES_SECONDS}
                    selected={draftDate.getMinutes()}
                    unitLabel="分钟"
                    onPick={(v) => selectTimePart('minute', v)}
                  />
                  <TimeColumn
                    refEl={secondListRef}
                    items={MINUTES_SECONDS}
                    selected={draftDate.getSeconds()}
                    unitLabel="秒"
                    onPick={(v) => selectTimePart('second', v)}
                  />
                </div>
              </div>
            </div>

            {/* 底部快捷操作栏 */}
            <div className="flex items-center justify-between border-t border-[var(--border-subtle)] bg-[var(--surface-canvas)]/70 px-3 py-2">
              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => {
                    const current = new Date(Math.ceil(now() / 1000) * 1000);
                    commitDraft(current, true);
                  }}
                  className="rounded-lg px-2.5 py-1 text-xs font-medium text-[var(--brand)] transition-colors hover:bg-[var(--brand-soft)] cursor-pointer"
                >
                  此刻
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setInputText('');
                    onCommit(undefined, '');
                    setOpen(false);
                  }}
                  className="rounded-lg px-2 py-1 text-xs text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                >
                  清空
                </button>
              </div>
              <button
                type="button"
                onClick={() => commitDraft(draftDate, true)}
                className="inline-flex h-7 items-center rounded-lg bg-[var(--brand)] px-3 text-xs font-medium text-[var(--brand-foreground)] transition-colors hover:bg-[var(--brand-hover)] cursor-pointer"
              >
                确定
              </button>
            </div>
          </Popover.Popup>
        </Popover.Positioner>
      </Popover.Portal>
    </Popover.Root>
  );
}

function TimeColumn({
  refEl,
  items,
  selected,
  unitLabel,
  onPick,
}: {
  refEl: React.RefObject<HTMLDivElement | null>;
  items: number[];
  selected: number;
  unitLabel: string;
  onPick: (value: number) => void;
}) {
  return (
    <div
      ref={refEl}
      role="listbox"
      aria-label={`选择${unitLabel}`}
      className="console-table-scroll h-full overflow-y-auto px-1 py-1 space-y-0.5"
    >
      {items.map((n) => {
        const active = n === selected;
        return (
          <button
            key={n}
            type="button"
            role="option"
            aria-selected={active}
            data-active={active ? 'true' : 'false'}
            onClick={() => onPick(n)}
            className={cn(
              'flex h-7 w-full items-center justify-center rounded-md font-mono-tabular text-xs transition-colors cursor-pointer',
              active
                ? 'bg-[var(--brand)] font-semibold text-[var(--brand-foreground)] shadow-2xs'
                : 'text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
            )}
          >
            {pad2(n)}
          </button>
        );
      })}
    </div>
  );
}
