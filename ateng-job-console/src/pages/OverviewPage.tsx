/**
 * 运行大盘总览页：核心 KPI 摘要 + 精确到秒时间窗筛选 + 按需懒加载 Apache ECharts 6 趋势图。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { lazy, Suspense, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { RefreshCw } from 'lucide-react';
import { adminApi } from '../api/client';
import { useConsole } from '../context/ConsoleContext';
import { formatDurationMs } from '../utils/format';
import { Button } from '../components/ui/Button';
import {
  DateTimeRangePicker,
  type DateTimeRangeValue,
} from '../components/ui/DateTimeRangePicker';

const OverviewTrendChart = lazy(() => import('../components/overview/OverviewTrendChart'));

const MAX_METRICS_SPAN_MS = 31 * 24 * 60 * 60_000;

export function OverviewPage() {
  const { effectiveTheme } = useConsole();
  const [range, setRange] = useState<DateTimeRangeValue>(() => {
    const end = Math.ceil(Date.now() / 1000) * 1000;
    return { fromMs: end - 24 * 60 * 60_000, toMs: end };
  });
  const [buckets, setBuckets] = useState(12);

  const metricsQuery = useQuery({
    queryKey: ['overview-metrics', range.fromMs, range.toMs, buckets],
    queryFn: () =>
      adminApi.getOverviewMetrics({
        from: range.fromMs,
        to: range.toMs,
        buckets,
      }),
  });

  const m = metricsQuery.data;
  const successRatePct = m?.successRate !== undefined
    ? (m.successRate * 100).toFixed(1)
    : metricsQuery.isLoading
      ? '—'
      : '100.0';

  return (
    <div className="space-y-4">
      {/* 顶部时间窗与分桶控制 */}
      <div className="flex flex-wrap items-end justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
        <DateTimeRangePicker
          value={range}
          maxSpanMs={MAX_METRICS_SPAN_MS}
          onChange={(next) => setRange(next)}
          className="flex-1"
        />

        <div className="flex items-center gap-2">
          <label htmlFor="overview-buckets" className="text-xs text-[var(--text-secondary)]">
            趋势分桶
          </label>
          <select
            id="overview-buckets"
            value={buckets}
            onChange={(e) => setBuckets(Number(e.target.value))}
            className="h-8 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
          >
            <option value={12}>12 桶</option>
            <option value={24}>24 桶</option>
            <option value={48}>48 桶</option>
          </select>
          <Button
            type="button"
            size="sm"
            variant="secondary"
            onClick={() => void metricsQuery.refetch()}
            disabled={metricsQuery.isFetching}
          >
            <RefreshCw className="size-3.5" aria-hidden="true" />
            刷新
          </Button>
        </div>
      </div>

      {metricsQuery.isError && (
        <div
          role="alert"
          className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300"
        >
          加载大盘指标失败：{metricsQuery.error instanceof Error ? metricsQuery.error.message : '未知错误'}
        </div>
      )}

      {/* 核心 KPI 卡片矩阵 */}
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <KpiCard
          label="任务定义（启用 / 孤儿）"
          value={m?.totalDefinitions ?? 0}
          sub={`启用 ${m?.enabledDefinitions ?? 0} · 停用 ${m?.disabledDefinitions ?? 0} · 孤儿 ${m?.unregisteredDefinitions ?? 0}`}
        />
        <KpiCard
          label="活跃实例（待执行 / 运行中）"
          value={`${m?.pendingActive ?? 0} / ${m?.runningActive ?? 0}`}
          sub="热表实时驻留统计"
        />
        <KpiCard
          label="窗口成功率 / 平均耗时"
          value={successRatePct === '—' ? '—' : `${successRatePct}%`}
          sub={`均耗 ${formatDurationMs(m?.avgDurationMs ?? 0)}`}
          accent={m?.successRate !== undefined ? (m.successRate >= 0.95 ? 'ok' : 'warn') : undefined}
        />
        <KpiCard
          label="集群节点（在线 / 离线）"
          value={`${m?.onlineNodes ?? 0} / ${m?.offlineNodes ?? 0}`}
          sub={`槽位占用 ${m?.totalNodeActiveCount ?? 0} / ${m?.totalNodeCapacity ?? 0}`}
        />
        <KpiCard label="窗口执行总数" value={m?.totalInWindow ?? 0} />
        <KpiCard label="窗口成功数" value={m?.succeededInWindow ?? 0} accent="ok" />
        <KpiCard
          label="窗口失败数"
          value={m?.failedInWindow ?? 0}
          accent={(m?.failedInWindow ?? 0) > 0 ? 'danger' : undefined}
        />
        <KpiCard
          label="取消 / 丢弃"
          value={`${m?.cancelledInWindow ?? 0} / ${m?.discardedInWindow ?? 0}`}
        />
      </div>

      {/* 按需懒加载 Apache ECharts 6 趋势图 */}
      <Suspense
        fallback={
          <div className="flex h-80 items-center justify-center rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] text-xs text-[var(--text-secondary)]">
            正在按需加载趋势图表模块...
          </div>
        }
      >
        <OverviewTrendChart trend={m?.trend ?? []} theme={effectiveTheme} />
      </Suspense>
    </div>
  );
}

function KpiCard({
  label,
  value,
  sub,
  accent,
}: {
  label: string;
  value: string | number;
  sub?: string;
  accent?: 'ok' | 'warn' | 'danger';
}) {
  const colorClass =
    accent === 'ok'
      ? 'text-emerald-700 dark:text-emerald-300'
      : accent === 'warn'
        ? 'text-amber-700 dark:text-amber-300'
        : accent === 'danger'
          ? 'text-rose-700 dark:text-rose-300'
          : 'text-[var(--text-primary)]';
  return (
    <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4">
      <p className="text-xs text-[var(--text-secondary)]">{label}</p>
      <p className={`mt-2 font-mono-tabular text-2xl font-semibold ${colorClass}`}>{value}</p>
      {sub && <p className="mt-1 text-[11px] font-mono-tabular text-[var(--text-muted)]">{sub}</p>}
    </div>
  );
}
