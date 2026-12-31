/**
 * 运行大盘总览页：4 张主健康 KPI 卡片 + 12 列主次分层（左侧 ECharts 6 趋势图 + 右侧窗口终态构成面板）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { lazy, Suspense, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  Activity,
  AlertTriangle,
  CalendarClock,
  CheckCircle2,
  Cpu,
  RefreshCw,
  Timer,
  XCircle,
  Ban,
  Slash,
} from 'lucide-react';
import { adminApi } from '../api/client';
import { useConsole } from '../context/ConsoleContext';
import { formatDurationMs } from '../utils/format';
import { Button } from '../components/ui/Button';
import { cn } from '../components/ui/cn';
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
  const successRateNum = m?.successRate !== undefined ? m.successRate * 100 : undefined;
  const successRatePct =
    successRateNum !== undefined
      ? successRateNum.toFixed(1)
      : metricsQuery.isLoading
        ? '—'
        : '100.0';

  const totalCap = m?.totalNodeCapacity ?? 0;
  const activeSlots = m?.totalNodeActiveCount ?? 0;
  const slotLoadPct = totalCap > 0 ? Math.min(100, Math.round((activeSlots / totalCap) * 100)) : 0;

  const totalInWindow = m?.totalInWindow ?? 0;
  const succeededInWindow = m?.succeededInWindow ?? 0;
  const failedInWindow = m?.failedInWindow ?? 0;
  const cancelledInWindow = m?.cancelledInWindow ?? 0;
  const discardedInWindow = m?.discardedInWindow ?? 0;
  const terminalBase = Math.max(
    1,
    succeededInWindow + failedInWindow + cancelledInWindow + discardedInWindow,
  );

  const breakdownItems = [
    {
      label: '执行成功',
      code: 'SUCCEEDED',
      count: succeededInWindow,
      pct: Math.round((succeededInWindow / terminalBase) * 100),
      barClass: 'bg-emerald-500',
      textClass: 'text-emerald-600 dark:text-emerald-400',
      icon: CheckCircle2,
    },
    {
      label: '执行失败',
      code: 'FAILED',
      count: failedInWindow,
      pct: Math.round((failedInWindow / terminalBase) * 100),
      barClass: 'bg-rose-500',
      textClass: 'text-rose-600 dark:text-rose-400',
      icon: XCircle,
    },
    {
      label: '人工取消',
      code: 'CANCELLED',
      count: cancelledInWindow,
      pct: Math.round((cancelledInWindow / terminalBase) * 100),
      barClass: 'bg-amber-500',
      textClass: 'text-amber-600 dark:text-amber-400',
      icon: Ban,
    },
    {
      label: '策略丢弃',
      code: 'DISCARDED',
      count: discardedInWindow,
      pct: Math.round((discardedInWindow / terminalBase) * 100),
      barClass: 'bg-slate-400 dark:bg-slate-500',
      textClass: 'text-[var(--text-secondary)]',
      icon: Slash,
    },
  ];

  return (
    <div className="space-y-5">
      {/* 顶部紧凑单行工具栏（消除双层套盒） */}
      <div className="console-card flex flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <DateTimeRangePicker
          value={range}
          maxSpanMs={MAX_METRICS_SPAN_MS}
          onChange={(next) => setRange(next)}
          className="flex-1"
        />

        <div className="flex items-center gap-2">
          <label htmlFor="overview-buckets" className="text-xs text-[var(--text-muted)]">
            分桶
          </label>
          <select
            id="overview-buckets"
            value={buckets}
            onChange={(e) => setBuckets(Number(e.target.value))}
            className="console-field-input h-8 min-w-22 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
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
            <RefreshCw
              className={cn('size-3.5', metricsQuery.isFetching && 'animate-spin')}
              aria-hidden="true"
            />
            刷新
          </Button>
        </div>
      </div>

      {metricsQuery.isError && (
        <div
          role="alert"
          className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300"
        >
          加载大盘指标失败：{metricsQuery.error instanceof Error ? metricsQuery.error.message : '未知错误'}
        </div>
      )}

      {/* 顶部 4 张核心健康 KPI 卡片 */}
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 xl:grid-cols-4">
        <HeroMetricCard
          title="窗口成功率"
          titleHint="有效执行成功率 = 成功 / (成功 + 失败)，不含人工取消与策略丢弃"
          value={successRatePct === '—' ? '—' : `${successRatePct}%`}
          tone={
            successRateNum === undefined
              ? 'neutral'
              : successRateNum >= 95
                ? 'ok'
                : successRateNum >= 85
                  ? 'warn'
                  : 'danger'
          }
          icon={<CheckCircle2 className="size-4" aria-hidden="true" />}
          footer={
            <div className="flex items-center justify-between text-[11px] font-mono-tabular text-[var(--text-muted)]">
              <span className="inline-flex items-center gap-1">
                <Timer className="size-3 text-[var(--brand)]" aria-hidden="true" />
                均耗 {formatDurationMs(m?.avgDurationMs ?? 0)}
              </span>
              <span>窗口 {totalInWindow} 次</span>
            </div>
          }
        />

        <HeroMetricCard
          title="活跃热表实例"
          value={
            <span className="inline-flex items-baseline gap-1.5">
              <span>{m?.runningActive ?? 0}</span>
              <span className="text-xs font-normal text-[var(--text-muted)]">运行中</span>
              <span className="text-sm font-normal text-[var(--text-muted)]">/</span>
              <span className="text-lg text-[var(--text-secondary)]">{m?.pendingActive ?? 0}</span>
              <span className="text-xs font-normal text-[var(--text-muted)]">待执行</span>
            </span>
          }
          tone={(m?.runningActive ?? 0) > 0 ? 'info' : 'neutral'}
          icon={<Activity className="size-4" aria-hidden="true" />}
          footer={
            <div className="flex items-center gap-1.5 text-[11px] text-[var(--text-muted)]">
              <span
                className={cn(
                  'size-1.5 rounded-full',
                  (m?.runningActive ?? 0) > 0 ? 'bg-sky-500 animate-pulse' : 'bg-emerald-500',
                )}
                aria-hidden="true"
              />
              <span>热表活跃集恒定扫描 · 无历史膨胀</span>
            </div>
          }
        />

        <HeroMetricCard
          title="任务定义配置"
          value={m?.totalDefinitions ?? 0}
          tone={(m?.unregisteredDefinitions ?? 0) > 0 ? 'warn' : 'neutral'}
          icon={<CalendarClock className="size-4" aria-hidden="true" />}
          footer={
            <div className="flex items-center justify-between text-[11px] font-mono-tabular text-[var(--text-muted)]">
              <span>
                启用 {m?.enabledDefinitions ?? 0} · 停用 {m?.disabledDefinitions ?? 0}
              </span>
              {(m?.unregisteredDefinitions ?? 0) > 0 ? (
                <span className="inline-flex items-center gap-1 font-medium text-amber-600 dark:text-amber-400">
                  <AlertTriangle className="size-3" aria-hidden="true" />
                  孤儿 {m?.unregisteredDefinitions}
                </span>
              ) : (
                <span className="text-emerald-600 dark:text-emerald-400">全部就绪</span>
              )}
            </div>
          }
        />

        <HeroMetricCard
          title="集群节点与槽位"
          value={
            <span className="inline-flex items-baseline gap-1.5">
              <span className="text-emerald-600 dark:text-emerald-400">{m?.onlineNodes ?? 0}</span>
              <span className="text-xs font-normal text-[var(--text-muted)]">在线</span>
              {(m?.offlineNodes ?? 0) > 0 && (
                <>
                  <span className="text-sm font-normal text-[var(--text-muted)]">/</span>
                  <span className="text-lg text-rose-600 dark:text-rose-400">{m?.offlineNodes}</span>
                  <span className="text-xs font-normal text-[var(--text-muted)]">离线</span>
                </>
              )}
            </span>
          }
          tone={(m?.offlineNodes ?? 0) > 0 ? 'warn' : 'ok'}
          icon={<Cpu className="size-4" aria-hidden="true" />}
          footer={
            <div className="space-y-1.5">
              <div className="flex items-center justify-between text-[11px] font-mono-tabular text-[var(--text-muted)]">
                <span>
                  槽位 {activeSlots} / {totalCap}
                </span>
                <span>{slotLoadPct}%</span>
              </div>
              <div className="h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-elevated)]">
                <div
                  className={cn(
                    'h-full rounded-full transition-all duration-300',
                    slotLoadPct >= 85
                      ? 'bg-rose-500'
                      : slotLoadPct >= 60
                        ? 'bg-amber-500'
                        : 'bg-[var(--brand)]',
                  )}
                  style={{ width: `${slotLoadPct}%` }}
                />
              </div>
            </div>
          }
        />
      </div>

      {/* 主次分层：左 9 列趋势图 + 右 3 列窗口终态构成 */}
      <div className="grid grid-cols-1 gap-4 xl:grid-cols-12">
        <div className="xl:col-span-9">
          <Suspense
            fallback={
              <div className="console-card flex h-96 items-center justify-center rounded-2xl text-xs text-[var(--text-muted)]">
                正在按需加载趋势图表模块...
              </div>
            }
          >
            <OverviewTrendChart trend={m?.trend ?? []} theme={effectiveTheme} />
          </Suspense>
        </div>

        <aside className="console-card flex flex-col justify-between rounded-2xl p-5 xl:col-span-3">
          <div className="space-y-4">
            <div className="flex items-center justify-between">
              <div>
                <h2 className="text-sm font-semibold tracking-tight text-[var(--text-primary)]">
                  窗口执行构成
                </h2>
                <p className="mt-0.5 text-xs text-[var(--text-muted)]">所选时间窗内终态统计</p>
              </div>
              <span className="rounded-lg bg-[var(--surface-elevated)] px-2.5 py-1 font-mono-tabular text-xs font-semibold text-[var(--text-primary)]">
                {totalInWindow}
              </span>
            </div>

            <div className="space-y-3.5 pt-1">
              {breakdownItems.map((item) => {
                const Icon = item.icon;
                return (
                  <div key={item.code} className="space-y-1.5">
                    <div className="flex items-center justify-between text-xs">
                      <span className="inline-flex items-center gap-1.5 font-medium text-[var(--text-secondary)]">
                        <Icon className={cn('size-3.5', item.textClass)} aria-hidden="true" />
                        {item.label}
                      </span>
                      <span className="font-mono-tabular">
                        <strong className={cn('font-semibold', item.textClass)}>{item.count}</strong>
                        <span className="ml-1.5 text-[11px] text-[var(--text-muted)]">{item.pct}%</span>
                      </span>
                    </div>
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-elevated)]">
                      <div
                        className={cn('h-full rounded-full transition-all duration-300', item.barClass)}
                        style={{ width: `${item.count > 0 ? Math.max(4, item.pct) : 0}%` }}
                      />
                    </div>
                  </div>
                );
              })}
            </div>
          </div>

          <div className="mt-6 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3 text-[11px] leading-relaxed text-[var(--text-muted)]">
            <p className="font-medium text-[var(--text-secondary)]">架构观测提示</p>
            <p className="mt-1">
              调度抢占与租约心跳恒定扫描活跃热表，历史冷表支持按日自动 Retention 裁剪，避免大表拖慢大盘统计。
            </p>
          </div>
        </aside>
      </div>
    </div>
  );
}

function HeroMetricCard({
  title,
  titleHint,
  value,
  icon,
  tone = 'neutral',
  footer,
}: {
  title: string;
  titleHint?: string;
  value: ReactNode;
  icon: ReactNode;
  tone?: 'neutral' | 'info' | 'ok' | 'warn' | 'danger';
  footer?: ReactNode;
}) {
  const iconToneClass =
    tone === 'ok'
      ? 'bg-emerald-500/12 text-emerald-600 dark:text-emerald-400'
      : tone === 'info'
        ? 'bg-sky-500/12 text-sky-600 dark:text-sky-400'
        : tone === 'warn'
          ? 'bg-amber-500/12 text-amber-600 dark:text-amber-400'
          : tone === 'danger'
            ? 'bg-rose-500/12 text-rose-600 dark:text-rose-400'
            : 'bg-[var(--surface-elevated)] text-[var(--text-secondary)]';

  const valueToneClass =
    tone === 'ok'
      ? 'text-emerald-600 dark:text-emerald-400'
      : tone === 'warn'
        ? 'text-amber-600 dark:text-amber-400'
        : tone === 'danger'
          ? 'text-rose-600 dark:text-rose-400'
          : 'text-[var(--text-primary)]';

  return (
    <div className="console-card flex flex-col justify-between rounded-2xl p-4 transition-colors hover:border-[var(--border-strong)]">
      <div className="flex items-start justify-between gap-2">
        <p
          title={titleHint}
          className={cn(
            'text-xs font-medium text-[var(--text-secondary)]',
            titleHint && 'cursor-help underline decoration-dotted decoration-[var(--border-strong)] underline-offset-4',
          )}
        >
          {title}
        </p>
        <div className={cn('flex size-8 shrink-0 items-center justify-center rounded-xl', iconToneClass)}>
          {icon}
        </div>
      </div>
      <div className={cn('mt-2.5 font-mono-tabular text-[26px] font-bold leading-8 tracking-tight', valueToneClass)}>
        {value}
      </div>
      {footer && <div className="mt-3 border-t border-[var(--border-subtle)] pt-2.5">{footer}</div>}
    </div>
  );
}
