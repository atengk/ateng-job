/**
 * 精确到秒的受控时间范围选择器（零第三方日期库依赖）。
 *
 * <p>采用分段快捷时间窗胶囊（近 15m / 1h / 24h / 7d）+ 自定义现代月历与时/分/秒精密浮层
 * （基于 @base-ui/react/popover，彻底替换原生 datetime-local 丑陋日历）；同时支持键盘直输与实时跨度校验。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useId, useRef, useState } from 'react';
import { CalendarClock, X } from 'lucide-react';
import { cn } from './cn';
import { DateTimePickerField } from './DateTimePickerField';

function findMatchingPresetId(
  value: DateTimeRangeValue,
  presets: readonly DateTimeRangePreset[],
): string | null {
  if (value.fromMs === undefined || value.toMs === undefined) {
    return null;
  }
  const span = value.toMs - value.fromMs;
  if (span <= 0) {
    return null;
  }
  const matched = presets.find((preset) => Math.abs(span - preset.spanMs) <= 1_000);
  return matched?.id ?? null;
}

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

  const [error, setError] = useState<string | null>(null);
  const [activePresetId, setActivePresetId] = useState<string | null>(() =>
    findMatchingPresetId(value, presets),
  );
  const manualCommitRef = useRef(false);

  const updateError = (msg: string | null) => {
    setError(msg);
    onValidationChange?.(msg);
  };

  useEffect(() => {
    updateError(null);
    if (manualCommitRef.current) {
      manualCommitRef.current = false;
      return;
    }
    if (value.fromMs === undefined && value.toMs === undefined) {
      setActivePresetId(null);
      return;
    }
    setActivePresetId(findMatchingPresetId(value, presets));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [value.fromMs, value.toMs, presets]);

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

  const validateAndCommit = (nextFromMs: number | undefined, nextToMs: number | undefined) => {
    if (nextFromMs !== undefined && Number.isNaN(nextFromMs)) {
      updateError('起始时间格式非法，请使用精确到秒的日期时间');
      return;
    }
    if (nextToMs !== undefined && Number.isNaN(nextToMs)) {
      updateError('截止时间格式非法，请使用精确到秒的日期时间');
      return;
    }
    if (nextFromMs !== undefined && nextToMs !== undefined) {
      if (nextFromMs > nextToMs) {
        updateError('起始时间不能晚于截止时间');
        return;
      }
      if (maxSpanMs !== undefined && nextToMs - nextFromMs > maxSpanMs) {
        updateError(`查询时间跨度不能超过 ${formatMaxSpanLabel(maxSpanMs)}`);
        return;
      }
    }

    updateError(null);
    manualCommitRef.current = true;
    setActivePresetId(null);
    onChange({
      fromMs: nextFromMs,
      toMs: nextToMs,
    });
  };

  const applyPreset = (preset: DateTimeRangePreset) => {
    if (maxSpanMs !== undefined && preset.spanMs > maxSpanMs) {
      updateError(`查询时间跨度不能超过 ${formatMaxSpanLabel(maxSpanMs)}`);
      return;
    }
    const endMs = Math.ceil(now() / 1000) * 1000;
    const startMs = endMs - preset.spanMs;
    updateError(null);
    setActivePresetId(preset.id);
    onChange({ fromMs: startMs, toMs: endMs });
  };

  const handleClear = () => {
    updateError(null);
    setActivePresetId(null);
    onChange({ fromMs: undefined, toMs: undefined });
  };

  const hasAnyValue = value.fromMs !== undefined || value.toMs !== undefined;

  return (
    <div role="group" aria-label={label} className={cn('space-y-1.5', className)}>
      <div className="flex flex-wrap items-center gap-2">
        {/* 分段快捷时间窗胶囊 */}
        <div className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-0.5">
          <span className="inline-flex items-center px-1.5 text-[var(--text-muted)]" aria-hidden="true">
            <CalendarClock className="size-3.5 text-[var(--brand)]" />
          </span>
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
                  'h-7 rounded-md px-2 text-xs font-medium transition-all cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                  pressed
                    ? 'bg-[var(--brand-soft)] font-semibold text-[var(--brand)] shadow-xs ring-1 ring-[var(--brand)]/40'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                )}
              >
                {preset.label}
              </button>
            );
          })}
        </div>

        {/* 精确到秒起止时间输入 + 定制月历拨盘浮层 */}
        <div className="flex flex-wrap items-center gap-1.5">
          <label htmlFor={fromId} className="text-[11px] font-medium text-[var(--text-muted)] whitespace-nowrap">
            起始
          </label>
          <DateTimePickerField
            id={fromId}
            label="起始时间"
            epochMs={value.fromMs}
            rangeStartMs={value.fromMs}
            rangeEndMs={value.toMs}
            disabled={disabled}
            invalid={Boolean(error)}
            describedBy={error ? errorId : undefined}
            now={now}
            onCommit={(nextMs) => validateAndCommit(nextMs, value.toMs)}
          />

          <span className="px-0.5 text-xs text-[var(--text-muted)]" aria-hidden="true">
            →
          </span>

          <label htmlFor={toId} className="text-[11px] font-medium text-[var(--text-muted)] whitespace-nowrap">
            截止
          </label>
          <DateTimePickerField
            id={toId}
            label="截止时间"
            epochMs={value.toMs}
            rangeStartMs={value.fromMs}
            rangeEndMs={value.toMs}
            disabled={disabled}
            invalid={Boolean(error)}
            describedBy={error ? errorId : undefined}
            now={now}
            onCommit={(nextMs) => validateAndCommit(value.fromMs, nextMs)}
          />

          {hasAnyValue && (
            <button
              type="button"
              disabled={disabled}
              aria-label="清空时间范围"
              onClick={handleClear}
              className="inline-flex h-8 items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 text-xs text-[var(--text-secondary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer disabled:opacity-50 focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
            >
              <X className="size-3.5" aria-hidden="true" />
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
    </div>
  );
}
