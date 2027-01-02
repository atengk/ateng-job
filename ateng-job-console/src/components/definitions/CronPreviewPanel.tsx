/**
 * 6 位 Cron 实时未来 N 次触发时刻预览组件（调用 POST /cron/preview）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useState } from 'react';
import { AlertCircle, CalendarOff, Clock } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { CronPreviewResponse } from '../../api/types';
import { formatEpochWithWeekday, formatFutureCountdown } from '../../utils/format';
import { Badge } from '../ui/Badge';

export interface CronPreviewPanelProps {
  expression: string;
  zoneId: string;
  calendarKey?: string;
  count?: number;
}

export function CronPreviewPanel({
  expression,
  zoneId,
  calendarKey,
  count = 5,
}: CronPreviewPanelProps) {
  const [preview, setPreview] = useState<CronPreviewResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    const trimmed = expression.trim();
    if (!trimmed) {
      setPreview(null);
      setError(null);
      setLoading(false);
      return;
    }

    let cancelled = false;
    const timer = window.setTimeout(() => {
      setLoading(true);
      adminApi
        .previewCron({
          expression: trimmed,
          zoneId: zoneId || 'UTC',
          calendarKey: calendarKey?.trim() || undefined,
          count,
        })
        .then((res) => {
          if (!cancelled) {
            setPreview(res);
            setError(null);
          }
        })
        .catch((err: unknown) => {
          if (!cancelled) {
            setPreview(null);
            setError(err instanceof AdminApiError ? err.message : 'Cron 预览请求失败');
          }
        })
        .finally(() => {
          if (!cancelled) {
            setLoading(false);
          }
        });
    }, 250);

    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [expression, zoneId, calendarKey, count]);

  return (
    <div
      data-testid="cron-preview-panel"
      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3 space-y-2"
    >
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs font-medium text-[var(--text-secondary)]">
        <span className="inline-flex items-center gap-1.5">
          <Clock className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
          未来 {count} 次触发预览
          {calendarKey?.trim() && (
            <Badge tone="info" className="font-mono-tabular">
              <CalendarOff className="size-3" aria-hidden="true" />
              已排除：{calendarKey.trim()}
            </Badge>
          )}
        </span>
        {loading && <span className="text-[11px] text-[var(--text-muted)]">计算中...</span>}
      </div>

      {!error && preview?.truncated && (
        <p role="status" className="text-[11px] text-amber-700 dark:text-amber-300">
          提示：排除日历封窗跨度较大，已触及最大探查上限，仅返回部分有效触发时刻。
        </p>
      )}

      {error && (
        <p role="alert" className="flex items-start gap-1.5 text-xs text-[var(--status-danger)]">
          <AlertCircle className="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
          <span>{error}</span>
        </p>
      )}

      {!error && preview?.nextTimes && preview.nextTimes.length > 0 && (
        <ol className="space-y-1 font-mono-tabular text-xs text-[var(--text-primary)]">
          {preview.nextTimes.map((item, idx) => {
            const countdown = formatFutureCountdown(item.epochMs);
            return (
              <li
                key={`${item.epochMs}-${idx}`}
                className="flex flex-wrap items-center justify-between gap-2 rounded bg-[var(--surface-panel)] px-2.5 py-1"
              >
                <span className="text-[var(--text-muted)]">#{idx + 1}</span>
                <div className="flex flex-wrap items-center gap-2">
                  <span title={item.iso}>
                    {item.epochMs
                      ? formatEpochWithWeekday(item.epochMs, preview.zoneId || zoneId || 'UTC')
                      : item.iso}
                  </span>
                  {countdown && (
                    <span className="rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                      {countdown}
                    </span>
                  )}
                </div>
              </li>
            );
          })}
        </ol>
      )}

      {!error && !loading && (!preview?.nextTimes || preview.nextTimes.length === 0) && (
        <p className="text-xs text-[var(--text-muted)]">请输入合法 6 位 Cron 表达式以预览未来触发时刻。</p>
      )}
    </div>
  );
}
