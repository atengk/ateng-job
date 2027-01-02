/**
 * 运行大盘总览页：作为默认首页呈现全局/按工作组聚合的 4 张可下钻 KPI 卡片、
 * 可点击分桶下钻的 ECharts 6 趋势图、窗口终态构成，以及「待处理异常焦点」实时排查面板。
 *
 * <p>相对时间窗预设支持手动刷新与 30s 自动刷新时自动滚动窗口右边界至当前服务端时间，
 * 并在无有效样本时准确展示“—”而非误导性的 100.0%。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { lazy, Suspense, useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useNavigate, useSearchParams } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  Ban,
  CalendarClock,
  CheckCircle2,
  Cpu,
  Layers,
  RefreshCw,
  Slash,
  Timer,
  XCircle,
} from 'lucide-react';
import { adminApi } from '../api/client';
import type { ExecutionMetricBucket } from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { formatDurationMs, formatRelativeAge } from '../utils/format';
import { getServerNowMs, useServerNowTick } from '../utils/serverClock';
import { Button } from '../components/ui/Button';
import { QueryErrorBanner, SkeletonBlock } from '../components/ui/TableStates';
import { cn } from '../components/ui/cn';
import {
  DEFAULT_TIME_RANGE_PRESETS,
  DateTimeRangePicker,
  type DateTimeRangeValue,
} from '../components/ui/DateTimeRangePicker';

const OverviewTrendChart = lazy(() => import('../components/overview/OverviewTrendChart'));

const MAX_METRICS_SPAN_MS = 31 * 24 * 60 * 60_000;
const DEFAULT_SPAN_MS = 24 * 60 * 60_000;
const AUTO_REFRESH_INTERVAL_MS = 30_000;

function buildSlidingRange(spanMs: number): DateTimeRangeValue {
  const end = Math.ceil(getServerNowMs() / 1000) * 1000;
  return { fromMs: end - spanMs, toMs: end };
}

function detectPresetSpanMs(next: DateTimeRangeValue): number | null {
  if (next.fromMs === undefined || next.toMs === undefined) {
    return null;
  }
  const span = next.toMs - next.fromMs;
  const nowMs = getServerNowMs();
  // 只有跨度命中快捷预设且右边界贴近当前时间时才视为滚动相对窗口
  if (Math.abs(next.toMs - nowMs) > 10_000) {
    return null;
  }
  const matched = DEFAULT_TIME_RANGE_PRESETS.find((preset) => Math.abs(span - preset.spanMs) <= 1_500);
  return matched ? matched.spanMs : null;
}

export function OverviewPage() {
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const { bootstrap, effectiveTheme, globalWorkerGroup, setGlobalWorkerGroup } = useConsole();
  const tenant = bootstrap?.tenantScope?.current ?? 'default';
  const serverNowMs = useServerNowTick(15_000);

  const initialWindow = useMemo(() => {
    const rawFrom = Number(searchParams.get('from'));
    const rawTo = Number(searchParams.get('to'));
    if (Number.isFinite(rawFrom) && Number.isFinite(rawTo) && rawFrom > 0 && rawTo > rawFrom) {
      return {
        spanMs: null as number | null,
        range: { fromMs: rawFrom, toMs: rawTo } as DateTimeRangeValue,
      };
    }
    const rawSpan = Number(searchParams.get('span'));
    const matchedPreset = DEFAULT_TIME_RANGE_PRESETS.find((p) => p.spanMs === rawSpan);
    const spanMs = matchedPreset ? matchedPreset.spanMs : DEFAULT_SPAN_MS;
    return {
      spanMs,
      range: buildSlidingRange(spanMs),
    };
    // 仅首屏从 URL 初始化时间窗
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const [activeSpanMs, setActiveSpanMs] = useState<number | null>(initialWindow.spanMs);
  const [range, setRange] = useState<DateTimeRangeValue>(initialWindow.range);
  const [buckets, setBuckets] = useState(() => {
    const b = Number(searchParams.get('buckets'));
    return b === 12 || b === 24 || b === 48 ? b : 12;
  });
  const [autoRefresh, setAutoRefresh] = useState(true);

  // 同步时间窗与分桶参数至 URL（相对预设写 span，自定义绝对窗口写 from/to）
  useEffect(() => {
    const next = new URLSearchParams();
    if (activeSpanMs !== null) {
      if (activeSpanMs !== DEFAULT_SPAN_MS) {
        next.set('span', String(activeSpanMs));
      }
    } else if (range.fromMs !== undefined && range.toMs !== undefined) {
      next.set('from', String(range.fromMs));
      next.set('to', String(range.toMs));
    }
    if (buckets !== 12) {
      next.set('buckets', String(buckets));
    }
    if (next.toString() !== searchParams.toString()) {
      setSearchParams(next, { replace: true });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeSpanMs, range.fromMs, range.toMs, buckets]);

  const workerGroupFilter = globalWorkerGroup || undefined;

  const metricsQuery = useQuery({
    queryKey: ['overview-metrics', tenant, workerGroupFilter ?? '', range.fromMs, range.toMs, buckets],
    queryFn: () =>
      adminApi.getOverviewMetrics({
        from: range.fromMs,
        to: range.toMs,
        buckets,
        workerGroup: workerGroupFilter,
      }),
  });

  // 待处理异常焦点：最近失败执行（Top 6）
  const recentFailedQuery = useQuery({
    queryKey: ['overview-recent-failed', tenant, workerGroupFilter ?? ''],
    queryFn: () =>
      adminApi.listExecutions({
        status: 'FAILED',
        workerGroup: workerGroupFilter,
        page: 1,
        size: 6,
      }),
    refetchInterval: autoRefresh ? AUTO_REFRESH_INTERVAL_MS : false,
  });

  // 待处理异常焦点：需关注的任务定义（连续失败 / 孤儿处理器 / 启用但工作组无在线节点）
  const definitionsHealthQuery = useQuery({
    queryKey: ['overview-attention-definitions', tenant, workerGroupFilter ?? ''],
    queryFn: () =>
      adminApi.listDefinitions({
        workerGroup: workerGroupFilter,
        page: 1,
        size: 100,
      }),
    refetchInterval: autoRefresh ? AUTO_REFRESH_INTERVAL_MS : false,
  });

  const handleRefresh = useCallback(() => {
    if (activeSpanMs !== null) {
      // 相对预设模式下推进窗口右边界至当前服务端时间，避免始终停留在首次打开页面时刻
      setRange(buildSlidingRange(activeSpanMs));
    } else {
      void metricsQuery.refetch();
    }
    void recentFailedQuery.refetch();
    void definitionsHealthQuery.refetch();
  }, [activeSpanMs, definitionsHealthQuery, metricsQuery, recentFailedQuery]);

  // 自动刷新：若处于相对预设窗口则同步向前滚动窗口，否则原地重拉指标
  useEffect(() => {
    if (!autoRefresh) {
      return;
    }
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'hidden') {
        return;
      }
      if (activeSpanMs !== null) {
        setRange(buildSlidingRange(activeSpanMs));
      } else {
        void metricsQuery.refetch();
      }
    }, AUTO_REFRESH_INTERVAL_MS);
    return () => window.clearInterval(timer);
  }, [activeSpanMs, autoRefresh, metricsQuery]);

  const handleRangeChange = (next: DateTimeRangeValue) => {
    setActiveSpanMs(detectPresetSpanMs(next));
    setRange(next);
  };

  const buildExecutionDrillUrl = useCallback(
    (extra: Record<string, string | number | undefined>) => {
      const sp = new URLSearchParams();
      if (workerGroupFilter) {
        sp.set('workerGroup', workerGroupFilter);
      }
      for (const [key, val] of Object.entries(extra)) {
        if (val !== undefined && val !== '') {
          sp.set(key, String(val));
        }
      }
      const qs = sp.toString();
      return qs ? `/executions?${qs}` : '/executions';
    },
    [workerGroupFilter],
  );

  const handleSelectBucket = useCallback(
    (bucket: ExecutionMetricBucket) => {
      navigate(
        buildExecutionDrillUrl({
          from: bucket.bucketStartMs,
          to: bucket.bucketEndMs,
        }),
      );
    },
    [buildExecutionDrillUrl, navigate],
  );

  const m = metricsQuery.data;
  const totalInWindow = m?.totalInWindow ?? 0;
  const succeededInWindow = m?.succeededInWindow ?? 0;
  const failedInWindow = m?.failedInWindow ?? 0;
  const cancelledInWindow = m?.cancelledInWindow ?? 0;
  const discardedInWindow = m?.discardedInWindow ?? 0;
  const effectiveSamples = succeededInWindow + failedInWindow;

  // 严格区分“加载中 / 无有效执行样本”与“真实成功率”，杜绝零样本误显示 100.0%
  const successRateNum =
    m && effectiveSamples > 0 && m.successRate !== undefined ? m.successRate * 100 : undefined;
  const successRatePct = successRateNum !== undefined ? successRateNum.toFixed(1) : '—';

  const totalCap = m?.totalNodeCapacity ?? 0;
  const activeSlots = m?.totalNodeActiveCount ?? 0;
  const slotLoadPct = totalCap > 0 ? Math.min(100, Math.round((activeSlots / totalCap) * 100)) : 0;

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

  const attentionDefinitions = useMemo(() => {
    const items = definitionsHealthQuery.data?.items ?? [];
    return items
      .filter((def) => {
        const hasConsecutiveFailures = (def.consecutiveFailures ?? 0) > 0;
        const isOrphan = !def.handlerRegistered;
        const noOnlineWorker = Boolean(def.enabled) && (def.onlineWorkerCount ?? 0) === 0;
        return hasConsecutiveFailures || isOrphan || noOnlineWorker;
      })
      .sort((a, b) => (b.consecutiveFailures ?? 0) - (a.consecutiveFailures ?? 0))
      .slice(0, 6);
  }, [definitionsHealthQuery.data?.items]);

  const recentFailedExecutions = recentFailedQuery.data?.items ?? [];

  return (
    <div className="space-y-5">
      {/* 顶部紧凑单行工具栏 */}
      <div className="console-card flex flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <DateTimeRangePicker
          value={range}
          maxSpanMs={MAX_METRICS_SPAN_MS}
          now={getServerNowMs}
          onChange={handleRangeChange}
          className="flex-1"
        />

        <div className="flex flex-wrap items-center gap-2">
          {workerGroupFilter && (
            <span className="inline-flex h-8 items-center gap-1.5 rounded-lg border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2.5 text-xs font-medium text-[var(--brand)]">
              <Layers className="size-3.5" aria-hidden="true" />
              工作组：{workerGroupFilter}
              <button
                type="button"
                onClick={() => setGlobalWorkerGroup('')}
                className="ml-0.5 rounded px-1 text-[11px] hover:bg-[var(--brand)]/15 cursor-pointer"
                title="恢复全局工作组视角"
              >
                ×
              </button>
            </span>
          )}

          <label className="inline-flex h-8 cursor-pointer items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-secondary)]">
            <input
              type="checkbox"
              checked={autoRefresh}
              onChange={(e) => setAutoRefresh(e.target.checked)}
              className="accent-[var(--brand)]"
            />
            30s 自动刷新
          </label>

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
            onClick={handleRefresh}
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
        <QueryErrorBanner
          title="加载大盘指标失败"
          error={metricsQuery.error}
          retrying={metricsQuery.isFetching}
          onRetry={handleRefresh}
        />
      )}

      {/* 顶部 4 张核心健康 KPI 卡片（全量支持点击下钻，首屏以骨架占位避免闪烁假 0） */}
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 xl:grid-cols-4">
        <HeroMetricCard
          title="窗口成功率"
          titleHint="有效执行成功率 = 成功 / (成功 + 失败)，不含人工取消与策略丢弃"
          loading={metricsQuery.isLoading && !m}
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
          onClick={() =>
            navigate(
              buildExecutionDrillUrl({
                from: range.fromMs,
                to: range.toMs,
                status: failedInWindow > 0 ? 'FAILED' : undefined,
              }),
            )
          }
          actionLabel={failedInWindow > 0 ? '排查失败记录' : '查看窗口记录'}
          footer={
            <div className="flex items-center justify-between text-[11px] font-mono-tabular text-[var(--text-muted)]">
              <span className="inline-flex items-center gap-1">
                <Timer className="size-3 text-[var(--brand)]" aria-hidden="true" />
                {effectiveSamples === 0 && !metricsQuery.isLoading
                  ? '无有效执行样本'
                  : `均耗 ${formatDurationMs(m?.avgDurationMs ?? 0)}`}
              </span>
              <span>窗口 {totalInWindow} 次</span>
            </div>
          }
        />

        <HeroMetricCard
          title="活跃热表实例"
          loading={metricsQuery.isLoading && !m}
          value={
            <span className="inline-flex items-baseline gap-1.5 whitespace-nowrap">
              <span>{m?.runningActive ?? 0}</span>
              <span className="text-xs font-normal text-[var(--text-muted)]">运行中</span>
              <span className="text-sm font-normal text-[var(--text-muted)]">/</span>
              <span className="text-lg text-[var(--text-secondary)]">{m?.pendingActive ?? 0}</span>
              <span className="text-xs font-normal text-[var(--text-muted)]">待执行</span>
            </span>
          }
          tone={(m?.runningActive ?? 0) > 0 ? 'info' : 'neutral'}
          icon={<Activity className="size-4" aria-hidden="true" />}
          onClick={() =>
            navigate(
              buildExecutionDrillUrl({
                status:
                  (m?.runningActive ?? 0) > 0
                    ? 'RUNNING'
                    : (m?.pendingActive ?? 0) > 0
                      ? 'PENDING'
                      : undefined,
              }),
            )
          }
          actionLabel="查看在途实例"
          footer={
            <div className="flex items-center gap-1.5 text-[11px] text-[var(--text-muted)]">
              <span
                className={cn(
                  'size-1.5 rounded-full',
                  (m?.runningActive ?? 0) > 0 ? 'bg-sky-500 animate-pulse' : 'bg-emerald-500',
                )}
                aria-hidden="true"
              />
              <span>点击直接定位当前运行中 / 待执行任务</span>
            </div>
          }
        />

        <HeroMetricCard
          title="任务定义配置"
          loading={metricsQuery.isLoading && !m}
          value={m?.totalDefinitions ?? 0}
          tone={(m?.unregisteredDefinitions ?? 0) > 0 ? 'warn' : 'neutral'}
          icon={<CalendarClock className="size-4" aria-hidden="true" />}
          onClick={() => {
            const sp = new URLSearchParams();
            if (workerGroupFilter) {
              sp.set('workerGroup', workerGroupFilter);
            }
            if ((m?.unregisteredDefinitions ?? 0) > 0) {
              sp.set('health', 'orphan');
            }
            navigate(sp.toString() ? `/definitions?${sp.toString()}` : '/definitions');
          }}
          actionLabel={(m?.unregisteredDefinitions ?? 0) > 0 ? '定位孤儿定义' : '管理任务定义'}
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
          loading={metricsQuery.isLoading && !m}
          value={
            <span className="inline-flex items-baseline gap-1.5 whitespace-nowrap">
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
          onClick={() => {
            const sp = new URLSearchParams();
            if (workerGroupFilter) {
              sp.set('workerGroup', workerGroupFilter);
            }
            if ((m?.onlineNodes ?? 0) === 0 && (m?.offlineNodes ?? 0) > 0) {
              sp.set('status', 'OFFLINE');
            }
            navigate(sp.toString() ? `/nodes?${sp.toString()}` : '/nodes');
          }}
          actionLabel="查看节点拓扑"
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

      {/* 主次分层：左 9 列趋势图 + 右 3 列窗口终态构成（点击任一终态直接下钻） */}
      <div className="grid grid-cols-1 gap-4 xl:grid-cols-12">
        <div className="xl:col-span-9">
          <Suspense
            fallback={
              <div className="console-card flex h-96 items-center justify-center rounded-2xl text-xs text-[var(--text-muted)]">
                正在按需加载趋势图表模块...
              </div>
            }
          >
            <OverviewTrendChart
              trend={m?.trend ?? []}
              theme={effectiveTheme}
              onSelectBucket={handleSelectBucket}
            />
          </Suspense>
        </div>

        <aside className="console-card flex flex-col justify-between rounded-2xl p-5 xl:col-span-3">
          <div className="space-y-4">
            <div className="flex items-center justify-between">
              <div>
                <h2 className="text-sm font-semibold tracking-tight text-[var(--text-primary)]">
                  窗口执行构成
                </h2>
                <p className="mt-0.5 text-xs text-[var(--text-muted)]">点击任一终态下钻执行明细</p>
              </div>
              <span className="rounded-lg bg-[var(--surface-elevated)] px-2.5 py-1 font-mono-tabular text-xs font-semibold text-[var(--text-primary)]">
                {totalInWindow}
              </span>
            </div>

            <div className="space-y-2.5 pt-1">
              {breakdownItems.map((item) => {
                const Icon = item.icon;
                return (
                  <button
                    key={item.code}
                    type="button"
                    onClick={() =>
                      navigate(
                        buildExecutionDrillUrl({
                          status: item.code,
                          from: range.fromMs,
                          to: range.toMs,
                        }),
                      )
                    }
                    className="group block w-full rounded-xl border border-transparent px-2 py-2 text-left transition-colors hover:border-[var(--border-subtle)] hover:bg-[var(--surface-canvas)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
                  >
                    <div className="flex items-center justify-between text-xs">
                      <span className="inline-flex items-center gap-1.5 font-medium text-[var(--text-secondary)] group-hover:text-[var(--text-primary)]">
                        <Icon className={cn('size-3.5', item.textClass)} aria-hidden="true" />
                        {item.label}
                      </span>
                      <span className="font-mono-tabular">
                        <strong className={cn('font-semibold', item.textClass)}>{item.count}</strong>
                        <span className="ml-1.5 text-[11px] text-[var(--text-muted)]">{item.pct}%</span>
                      </span>
                    </div>
                    <div className="mt-1.5 h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-elevated)]">
                      <div
                        className={cn('h-full rounded-full transition-all duration-300', item.barClass)}
                        style={{ width: `${item.count > 0 ? Math.max(4, item.pct) : 0}%` }}
                      />
                    </div>
                  </button>
                );
              })}
            </div>
          </div>

          <div className="mt-5 space-y-1.5 border-t border-[var(--border-subtle)] pt-3.5 text-xs">
            <p className="text-[11px] font-medium text-[var(--text-muted)]">快捷排障入口</p>
            <button
              type="button"
              onClick={() => navigate(buildExecutionDrillUrl({ status: 'FAILED' }))}
              className="flex w-full items-center justify-between rounded-lg px-2 py-1.5 text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
            >
              <span>全部失败执行记录</span>
              <ArrowRight className="size-3.5 text-[var(--text-muted)]" aria-hidden="true" />
            </button>
            <button
              type="button"
              onClick={() =>
                navigate(
                  workerGroupFilter
                    ? `/nodes?workerGroup=${encodeURIComponent(workerGroupFilter)}&status=OFFLINE`
                    : '/nodes?status=OFFLINE',
                )
              }
              className="flex w-full items-center justify-between rounded-lg px-2 py-1.5 text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
            >
              <span>检查离线节点并清理</span>
              <ArrowRight className="size-3.5 text-[var(--text-muted)]" aria-hidden="true" />
            </button>
          </div>
        </aside>
      </div>

      {/* 待处理异常焦点：最近失败执行 + 需关注任务定义 */}
      <section className="grid grid-cols-1 gap-4 xl:grid-cols-2" aria-label="待处理异常焦点">
        {/* 最近失败执行 */}
        <div className="console-card flex flex-col rounded-2xl p-5">
          <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] pb-3">
            <div className="flex items-center gap-2">
              <span className="flex size-7 items-center justify-center rounded-lg bg-rose-500/12 text-rose-600 dark:text-rose-400">
                <XCircle className="size-4" aria-hidden="true" />
              </span>
              <div>
                <h2 className="text-sm font-semibold text-[var(--text-primary)]">最近失败执行</h2>
                <p className="text-[11px] text-[var(--text-muted)]">点击直接打开执行日志定位根因</p>
              </div>
            </div>
            <button
              type="button"
              onClick={() => navigate(buildExecutionDrillUrl({ status: 'FAILED' }))}
              className="inline-flex items-center gap-1 text-xs font-medium text-[var(--brand)] hover:underline cursor-pointer"
            >
              查看全部
              <ArrowRight className="size-3.5" aria-hidden="true" />
            </button>
          </div>

          <div className="mt-3 flex-1">
            {recentFailedQuery.isLoading ? (
              <div className="space-y-2.5 py-2" aria-busy="true">
                <span role="status" className="visually-hidden">正在加载失败记录...</span>
                {Array.from({ length: 3 }).map((_, idx) => (
                  <div key={idx} className="flex items-center justify-between gap-3 py-1.5">
                    <div className="flex-1 space-y-1.5">
                      <SkeletonBlock className="h-3.5 w-44" />
                      <SkeletonBlock className="h-2.5 w-3/4 opacity-75" />
                    </div>
                    <SkeletonBlock className="h-3 w-12" />
                  </div>
                ))}
              </div>
            ) : recentFailedQuery.isError ? (
              <QueryErrorBanner
                title="加载最近失败记录失败"
                error={recentFailedQuery.error}
                retrying={recentFailedQuery.isFetching}
                onRetry={() => void recentFailedQuery.refetch()}
                className="my-2"
              />
            ) : recentFailedExecutions.length === 0 ? (
              <div className="flex flex-col items-center justify-center gap-1.5 py-8 text-center text-xs text-[var(--text-muted)]">
                <CheckCircle2 className="size-6 text-emerald-500" aria-hidden="true" />
                <p className="font-medium text-[var(--text-secondary)]">近期暂无失败执行</p>
                <p>当前视角下所有任务运行平稳</p>
              </div>
            ) : (
              <ul className="divide-y divide-[var(--border-subtle)]">
                {recentFailedExecutions.map((exec) => (
                  <li key={exec.id}>
                    <button
                      type="button"
                      onClick={() =>
                        navigate(
                          buildExecutionDrillUrl({
                            executionId: exec.id,
                            tab: 'logs',
                          }),
                        )
                      }
                      className="flex w-full items-start justify-between gap-3 py-2.5 text-left transition-colors hover:bg-[var(--surface-hover)]/45 rounded-lg px-2 -mx-2 cursor-pointer"
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="truncate font-mono-tabular text-xs font-semibold text-[var(--text-primary)]">
                            {exec.definitionKey}
                          </span>
                          <span className="rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 font-mono-tabular text-[10px] text-[var(--text-muted)]">
                            {exec.workerGroup}
                          </span>
                        </div>
                        <p className="mt-0.5 truncate text-[11px] text-rose-600 dark:text-rose-400">
                          {exec.errorMessage?.trim() || '执行失败（点击查看日志与堆栈详情）'}
                        </p>
                      </div>
                      <span className="shrink-0 font-mono-tabular text-[11px] text-[var(--text-muted)]">
                        {formatRelativeAge(exec.finishedAt ?? exec.scheduledAt ?? exec.createdAt, serverNowMs)}
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
            )}
          </div>
        </div>

        {/* 需关注任务定义 */}
        <div className="console-card flex flex-col rounded-2xl p-5">
          <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] pb-3">
            <div className="flex items-center gap-2">
              <span className="flex size-7 items-center justify-center rounded-lg bg-amber-500/12 text-amber-600 dark:text-amber-400">
                <AlertTriangle className="size-4" aria-hidden="true" />
              </span>
              <div>
                <h2 className="text-sm font-semibold text-[var(--text-primary)]">需关注任务定义</h2>
                <p className="text-[11px] text-[var(--text-muted)]">连续失败、孤儿处理器或工作组无在线节点</p>
              </div>
            </div>
            <button
              type="button"
              onClick={() =>
                navigate(
                  workerGroupFilter
                    ? `/definitions?workerGroup=${encodeURIComponent(workerGroupFilter)}`
                    : '/definitions',
                )
              }
              className="inline-flex items-center gap-1 text-xs font-medium text-[var(--brand)] hover:underline cursor-pointer"
            >
              全部定义
              <ArrowRight className="size-3.5" aria-hidden="true" />
            </button>
          </div>

          <div className="mt-3 flex-1">
            {definitionsHealthQuery.isLoading ? (
              <div className="space-y-2.5 py-2" aria-busy="true">
                <span role="status" className="visually-hidden">正在检查定义健康度...</span>
                {Array.from({ length: 3 }).map((_, idx) => (
                  <div key={idx} className="flex items-center justify-between gap-3 py-1.5">
                    <div className="flex-1 space-y-1.5">
                      <SkeletonBlock className="h-3.5 w-40" />
                      <SkeletonBlock className="h-2.5 w-2/3 opacity-75" />
                    </div>
                    <SkeletonBlock className="h-5 w-16 rounded-md" />
                  </div>
                ))}
              </div>
            ) : definitionsHealthQuery.isError ? (
              <QueryErrorBanner
                title="检查任务定义健康度失败"
                error={definitionsHealthQuery.error}
                retrying={definitionsHealthQuery.isFetching}
                onRetry={() => void definitionsHealthQuery.refetch()}
                className="my-2"
              />
            ) : attentionDefinitions.length === 0 ? (
              <div className="flex flex-col items-center justify-center gap-1.5 py-8 text-center text-xs text-[var(--text-muted)]">
                <CheckCircle2 className="size-6 text-emerald-500" aria-hidden="true" />
                <p className="font-medium text-[var(--text-secondary)]">所有任务定义状态健康</p>
                <p>无连续失败、无孤儿处理器且工作组均有在线节点</p>
              </div>
            ) : (
              <ul className="divide-y divide-[var(--border-subtle)]">
                {attentionDefinitions.map((def) => {
                  const consecutiveFailures = def.consecutiveFailures ?? 0;
                  const isOrphan = !def.handlerRegistered;
                  const noOnlineWorker = Boolean(def.enabled) && (def.onlineWorkerCount ?? 0) === 0;
                  return (
                    <li key={def.definitionKey}>
                      <button
                        type="button"
                        onClick={() =>
                          navigate(`/definitions?inspect=${encodeURIComponent(def.definitionKey ?? '')}`)
                        }
                        className="flex w-full items-center justify-between gap-3 py-2.5 text-left transition-colors hover:bg-[var(--surface-hover)]/45 rounded-lg px-2 -mx-2 cursor-pointer"
                      >
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5">
                            <span className="truncate text-xs font-semibold text-[var(--text-primary)]">
                              {def.displayName || def.definitionKey}
                            </span>
                            <span className="rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 font-mono-tabular text-[10px] text-[var(--text-muted)]">
                              {def.workerGroup}
                            </span>
                          </div>
                          <p className="mt-0.5 truncate font-mono-tabular text-[11px] text-[var(--text-muted)]">
                            {def.definitionKey} · {def.handlerName}
                          </p>
                        </div>
                        <div className="flex shrink-0 flex-wrap justify-end gap-1">
                          {consecutiveFailures > 0 && (
                            <span className="rounded-md bg-rose-500/15 px-1.5 py-0.5 text-[10px] font-medium text-rose-600 dark:text-rose-400">
                              连败 {consecutiveFailures}
                            </span>
                          )}
                          {isOrphan && (
                            <span className="rounded-md bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300">
                              处理器未注册
                            </span>
                          )}
                          {noOnlineWorker && (
                            <span className="rounded-md bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300">
                              无在线节点
                            </span>
                          )}
                        </div>
                      </button>
                    </li>
                  );
                })}
              </ul>
            )}
          </div>
        </div>
      </section>
    </div>
  );
}

function HeroMetricCard({
  title,
  titleHint,
  value,
  icon,
  tone = 'neutral',
  loading = false,
  footer,
  onClick,
  actionLabel,
}: {
  title: string;
  titleHint?: string;
  value: ReactNode;
  icon: ReactNode;
  tone?: 'neutral' | 'info' | 'ok' | 'warn' | 'danger';
  loading?: boolean;
  footer?: ReactNode;
  onClick?: () => void;
  actionLabel?: string;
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

  const inner = (
    <>
      <div className="flex items-start justify-between gap-2">
        <p
          title={titleHint}
          className={cn(
            'text-xs font-medium text-[var(--text-secondary)]',
            titleHint &&
              'underline decoration-dotted decoration-[var(--border-strong)] underline-offset-4',
          )}
        >
          {title}
        </p>
        <div className={cn('flex size-8 shrink-0 items-center justify-center rounded-xl', iconToneClass)}>
          {icon}
        </div>
      </div>
      <div
        className={cn(
          'mt-2.5 flex flex-wrap items-baseline justify-between gap-x-2 gap-y-1 font-mono-tabular text-[26px] font-bold leading-8 tracking-tight',
          valueToneClass,
        )}
      >
        <div className="shrink-0 whitespace-nowrap">
          {loading ? <SkeletonBlock className="h-7 w-24 rounded-md" /> : value}
        </div>
        {actionLabel && (
          <span className="inline-flex shrink-0 items-center gap-0.5 whitespace-nowrap text-[11px] font-normal text-[var(--text-muted)] opacity-70 transition-all group-hover:text-[var(--brand)] group-hover:opacity-100 group-focus-visible:text-[var(--brand)] group-focus-visible:opacity-100">
            {actionLabel}
            <ArrowRight
              className="size-3 transition-transform group-hover:translate-x-0.5"
              aria-hidden="true"
            />
          </span>
        )}
      </div>
      {footer && (
        <div className="mt-3 border-t border-[var(--border-subtle)] pt-2.5">
          {loading ? <SkeletonBlock className="h-3.5 w-3/4" /> : footer}
        </div>
      )}
    </>
  );

  if (onClick) {
    return (
      <button
        type="button"
        onClick={onClick}
        className="console-card group flex flex-col justify-between rounded-2xl p-4 text-left transition-all hover:border-[var(--brand)]/50 hover:shadow-sm cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
      >
        {inner}
      </button>
    );
  }

  return (
    <div className="console-card flex flex-col justify-between rounded-2xl p-4 transition-colors hover:border-[var(--border-strong)]">
      {inner}
    </div>
  );
}
