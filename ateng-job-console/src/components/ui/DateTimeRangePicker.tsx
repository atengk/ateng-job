/**
 * 精确到秒的受控时间范围选择器（基于浏览器原生 datetime-local step=1，零第三方日期库依赖）。
 *
 * <p>支持快捷时间窗预设（默认近 15m / 1h / 24h / 7d）、清空重置、起止顺序校验与最大跨度校验；
 * 所有控件均显式关联 label、aria-invalid 与 aria-describedby，并跟随根级 color-scheme 自动适配明暗。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useId, useState } from 'react';
import { CalendarClock, X } from 'lucide-react';
import { cn } from './cn';
import { parseDateTimeLocalSeconds, toDateTimeLocalSeconds } from '../../utils/format';

export interface DateTimeRangeValue {
  fromMs?: number;
  toMs?: number;
}

export interface DateTimeRangePreset {
  id: string;
  label: string;
  spanMs: number;
}

export const DEFAULT_TIME_RANGE_PRESETS: readonly DateTimeRangePreset[] = [
  { id: '15m', label: '近 15m', spanMs: 15 * 60_000 },
  { id: '1h', label: '近 1h', spanMs: 60 * 60_000 },
  { id: '24h', label: '近 24h', spanMs: 24 * 60 * 60_000 },
  { id: '7d', label: '近 7d', spanMs: 7 * 24 * 60 * 60_000 },
];

export interface DateTimeRangePickerProps {
  value: DateTimeRangeValue;
  onChange: (next: DateTimeRangeValue) => void;
  onValidationChange?: (error: string | null) => void;
  presets?: readonly DateTimeRangePreset[];
  maxSpanMs?: number;
  disabled?: boolean;
  label?: string;
  className?: string;
  /** 可选时钟注入，便于单测确定性校验快捷时间窗。 */
  now?: () => number;
}

const INPUT_BASE_CLASS =
  'console-field-input h-8 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)] disabled:opacity-50';

export function DateTimeRangePicker({
  value,
  onChange,
  onValidationChange,
  presets = DEFAULT_TIME_RANGE_PRESETS,
  maxSpanMs,
  disabled = false,
  label = '时间范围（精确到秒）',
  className,
  now = () => Date.now(),
}: DateTimeRangePickerProps) {
  const idPrefix = useId();
  const fromId = `${idPrefix}-from`;
  const toId = `${idPrefix}-to`;
  const errorId = `${idPrefix}-error`;

  const [fromText, setFromText] = useState(() => toDateTimeLocalSeconds(value.fromMs));
  const [toText, setToText] = useState(() => toDateTimeLocalSeconds(value.toMs));
  const [error, setError] = useState<string | null>(null);
  const [activePresetId, setActivePresetId] = useState<string | null>(null);

  const updateError = (msg: string | null) => {
    setError(msg);
    onValidationChange?.(msg);
  };

  // 外部重置或切换筛选值时同步回显本地输入文本并清理历史报错/预设态
  useEffect(() => {
    setFromText(toDateTimeLocalSeconds(value.fromMs));
    setToText(toDateTimeLocalSeconds(value.toMs));
    updateError(null);
    if (value.fromMs === undefined && value.toMs === undefined) {
      setActivePresetId(null);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [value.fromMs, value.toMs]);

  const formatMaxSpanLabel = (spanMs: number): string => {
    if (spanMs % 86_400_000 === 0) {
      return `${spanMs / 86_400_000} 天`;
    }
    if (spanMs % 3_600_000 === 0) {
      return `${spanMs / 3_600_000} 小时`;
    }
    if (spanMs % 60_000 === 0) {
      return `${spanMs / 60_000} 分钟`;
    }
    return `${Math.ceil(spanMs / 1000)} 秒`;
  };

  const validateAndCommit = (nextFromText: string, nextToText: string, badInput = false) => {
    if (badInput) {
      updateError('时间格式非法，请使用精确到秒的日期时间');
      return;
    }
    const parsedFrom = parseDateTimeLocalSeconds(nextFromText);
    const parsedTo = parseDateTimeLocalSeconds(nextToText);

    if (Number.isNaN(parsedFrom)) {
      updateError('起始时间格式非法，请使用精确到秒的日期时间');
      return;
    }
    if (Number.isNaN(parsedTo)) {
      updateError('截止时间格式非法，请使用精确到秒的日期时间');
      return;
    }
    if (parsedFrom !== null && parsedTo !== null) {
      if (parsedFrom > parsedTo) {
        updateError('起始时间不能晚于截止时间');
        return;
      }
      if (maxSpanMs !== undefined && parsedTo - parsedFrom > maxSpanMs) {
        updateError(`查询时间跨度不能超过 ${formatMaxSpanLabel(maxSpanMs)}`);
        return;
      }
    }

    updateError(null);
    setActivePresetId(null);
    onChange({
      fromMs: parsedFrom ?? undefined,
      toMs: parsedTo ?? undefined,
    });
  };

  const applyPreset = (preset: DateTimeRangePreset) => {
    if (maxSpanMs !== undefined && preset.spanMs > maxSpanMs) {
      updateError(`查询时间跨度不能超过 ${formatMaxSpanLabel(maxSpanMs)}`);
      return;
    }
    // 向上取整至整秒，避免刚触发的执行记录（带毫秒尾数）被截止边界截掉
    const endMs = Math.ceil(now() / 1000) * 1000;
    const startMs = endMs - preset.spanMs;
    setFromText(toDateTimeLocalSeconds(startMs));
    setToText(toDateTimeLocalSeconds(endMs));
    updateError(null);
    setActivePresetId(preset.id);
    onChange({ fromMs: startMs, toMs: endMs });
  };

  const handleClear = () => {
    setFromText('');
    setToText('');
    updateError(null);
    setActivePresetId(null);
    onChange({ fromMs: undefined, toMs: undefined });
  };

  const hasAnyValue = fromText.length > 0 || toText.length > 0;

  return (
    <fieldset
      className={cn(
        'rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3 py-2 space-y-2',
        className,
      )}
    >
      <legend className="px-1 inline-flex items-center gap-1.5 text-[11px] font-medium text-[var(--text-secondary)]">
        <CalendarClock className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
        <span>{label}</span>
      </legend>

      <div className="flex flex-wrap items-center gap-2">
        <div className="flex flex-wrap items-center gap-1.5">
          {presets.map((preset) => {
            const pressed = activePresetId === preset.id;
            return (
              <button
                key={preset.id}
                type="button"
                disabled={disabled}
                aria-pressed={pressed}
                onClick={() => applyPreset(preset)}
                className={cn(
                  'h-7 rounded-md border px-2 text-[11px] font-medium transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                  pressed
                    ? 'border-[var(--brand)] bg-[var(--brand)]/15 text-[var(--brand)]'
                    : 'border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
                )}
              >
                {preset.label}
              </button>
            );
          })}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <div className="flex items-center gap-1.5">
            <label htmlFor={fromId} className="text-[11px] text-[var(--text-muted)] whitespace-nowrap">
              起始
            </label>
            <input
              id={fromId}
              type="datetime-local"
              step={1}
              disabled={disabled}
              value={fromText}
              aria-invalid={error ? 'true' : 'false'}
              aria-describedby={error ? errorId : undefined}
              onChange={(e) => {
                const next = e.target.value;
                setFromText(next);
                validateAndCommit(next, toText, e.target.validity?.badInput ?? false);
              }}
              className={INPUT_BASE_CLASS}
            />
          </div>

          <span className="text-xs text-[var(--text-muted)]" aria-hidden="true">
            至
          </span>

          <div className="flex items-center gap-1.5">
            <label htmlFor={toId} className="text-[11px] text-[var(--text-muted)] whitespace-nowrap">
              截止
            </label>
            <input
              id={toId}
              type="datetime-local"
              step={1}
              disabled={disabled}
              value={toText}
              aria-invalid={error ? 'true' : 'false'}
              aria-describedby={error ? errorId : undefined}
              onChange={(e) => {
                const next = e.target.value;
                setToText(next);
                validateAndCommit(fromText, next, e.target.validity?.badInput ?? false);
              }}
              className={INPUT_BASE_CLASS}
            />
          </div>

          {hasAnyValue && (
            <button
              type="button"
              disabled={disabled}
              aria-label="清空时间范围"
              onClick={handleClear}
              className="inline-flex h-7 items-center gap-1 rounded-md border border-[var(--border-subtle)] px-2 text-[11px] text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer disabled:opacity-50 focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
            >
              <X className="size-3" aria-hidden="true" />
              清空
            </button>
          )}
        </div>
      </div>

      {error && (
        <p id={errorId} role="alert" className="text-xs text-[var(--status-danger)]">
          {error}
        </p>
      )}
    </fieldset>
  );
}
