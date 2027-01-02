/**
 * 按需懒加载的 Apache ECharts 6 大盘趋势图组件（圆角堆叠吞吐柱状 + 柔光面积成功率折线双轴图）。
 *
 * <p>严格通过 echarts/core 模块化按需引入（避免打入全量包），跟随深/浅主题自动换色，
 * 通过 ResizeObserver 适配容器尺寸，并附带可展开语义数据表满足图表无障碍替代要求。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useRef } from 'react';
import * as echarts from 'echarts/core';
import { BarChart, LineChart } from 'echarts/charts';
import {
  GridComponent,
  LegendComponent,
  TooltipComponent,
} from 'echarts/components';
import { CanvasRenderer } from 'echarts/renderers';
import type { ExecutionMetricBucket } from '../../api/types';
import { formatEpochMs, formatShortBucketTime } from '../../utils/format';

echarts.use([
  BarChart,
  LineChart,
  GridComponent,
  TooltipComponent,
  LegendComponent,
  CanvasRenderer,
]);

export interface OverviewTrendChartProps {
  trend: ExecutionMetricBucket[];
  theme: 'dark' | 'light';
  /** 点击时间桶柱体或明细表行时触发，用于下钻该时段执行历史。 */
  onSelectBucket?: (bucket: ExecutionMetricBucket) => void;
}

export default function OverviewTrendChart({
  trend,
  theme,
  onSelectBucket,
}: OverviewTrendChartProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const chartRef = useRef<echarts.ECharts | null>(null);
  const trendRef = useRef<ExecutionMetricBucket[]>(trend);
  const onSelectBucketRef = useRef<OverviewTrendChartProps['onSelectBucket']>(onSelectBucket);

  trendRef.current = trend;
  onSelectBucketRef.current = onSelectBucket;

  const seriesData = useMemo(() => {
    const labels: string[] = [];
    const succeeded: number[] = [];
    const failed: number[] = [];
    const cancelled: number[] = [];
    const discarded: number[] = [];
    const successRates: Array<number | null> = [];

    for (const bucket of trend) {
      const ok = bucket.succeeded ?? 0;
      const fail = bucket.failed ?? 0;
      const cancel = bucket.cancelled ?? 0;
      const discard = bucket.discarded ?? 0;
      const effective = ok + fail;
      labels.push(formatShortBucketTime(bucket.bucketStartMs));
      succeeded.push(ok);
      failed.push(fail);
      cancelled.push(cancel);
      discarded.push(discard);
      // 仅以 SUCCEEDED + FAILED 作为有效执行分母（剔除 CANCELLED 与 DISCARDED）；无有效样本时置 null 断线留空
      successRates.push(effective > 0 ? Number(((ok / effective) * 100).toFixed(1)) : null);
    }

    return { labels, succeeded, failed, cancelled, discarded, successRates };
  }, [trend]);

  useEffect(() => {
    const el = containerRef.current;
    if (!el) {
      return;
    }
    const instance = echarts.init(el, undefined, { renderer: 'canvas' });
    chartRef.current = instance;

    // 绑定图表时间桶点击下钻（兼容精简测试桩可能未实现 on/off 的场景）
    const handleChartClick = (params: { dataIndex?: number }) => {
      if (typeof params.dataIndex !== 'number') {
        return;
      }
      const bucket = trendRef.current[params.dataIndex];
      if (bucket) {
        onSelectBucketRef.current?.(bucket);
      }
    };
    if (typeof instance.on === 'function') {
      instance.on('click', handleChartClick);
    }

    let resizeRaf = 0;
    const ro = new ResizeObserver(() => {
      if (resizeRaf) {
        return;
      }
      resizeRaf = window.requestAnimationFrame(() => {
        resizeRaf = 0;
        instance.resize();
      });
    });
    ro.observe(el);

    return () => {
      if (resizeRaf) {
        window.cancelAnimationFrame(resizeRaf);
      }
      if (typeof instance.off === 'function') {
        instance.off('click', handleChartClick);
      }
      ro.disconnect();
      instance.dispose();
      chartRef.current = null;
    };
  }, []);

  useEffect(() => {
    const instance = chartRef.current;
    if (!instance) {
      return;
    }
    const isDark = theme === 'dark';
    const textColor = isDark ? '#94a3b8' : '#64748b';
    const splitLineColor = isDark ? 'rgba(148, 163, 184, 0.12)' : 'rgba(148, 163, 184, 0.22)';
    const tooltipBg = isDark ? 'rgba(17, 22, 34, 0.96)' : 'rgba(255, 255, 255, 0.98)';
    const tooltipBorder = isDark ? 'rgba(148, 163, 184, 0.22)' : '#e2e8f0';
    const tooltipText = isDark ? '#f1f5f9' : '#0f172a';
    const rateColor = isDark ? '#38bdf8' : '#0284c7';

    instance.setOption({
      animationDuration: 360,
      animationEasing: 'cubicOut',
      tooltip: {
        trigger: 'axis',
        axisPointer: {
          type: 'shadow',
          shadowStyle: {
            color: isDark ? 'rgba(56, 189, 248, 0.06)' : 'rgba(2, 132, 199, 0.05)',
          },
        },
        backgroundColor: tooltipBg,
        borderColor: tooltipBorder,
        borderWidth: 1,
        padding: [10, 12],
        textStyle: { color: tooltipText, fontSize: 12 },
        extraCssText: 'border-radius: 10px; box-shadow: 0 12px 30px -10px rgba(0,0,0,0.28);',
      },
      legend: {
        top: 0,
        left: 'center',
        icon: 'roundRect',
        itemWidth: 10,
        itemHeight: 10,
        itemGap: 16,
        textStyle: { color: textColor, fontSize: 12 },
      },
      grid: {
        top: 50,
        left: 44,
        right: 50,
        bottom: 26,
      },
      xAxis: {
        type: 'category',
        data: seriesData.labels,
        axisLine: { lineStyle: { color: splitLineColor } },
        axisTick: { show: false },
        axisLabel: { color: textColor, fontSize: 11, margin: 10 },
      },
      yAxis: [
        {
          type: 'value',
          name: '次数',
          nameTextStyle: { color: textColor, fontSize: 11, padding: [0, 20, 4, 0] },
          minInterval: 1,
          axisLabel: { color: textColor, fontSize: 11 },
          splitLine: { lineStyle: { color: splitLineColor, type: 'dashed' } },
        },
        {
          type: 'value',
          name: '成功率',
          nameTextStyle: { color: textColor, fontSize: 11, padding: [0, 0, 4, 16] },
          min: 0,
          max: 100,
          axisLabel: { color: textColor, fontSize: 11, formatter: '{value}%' },
          splitLine: { show: false },
        },
      ],
      series: [
        {
          name: '成功',
          type: 'bar',
          stack: 'throughput',
          barMaxWidth: 26,
          data: seriesData.succeeded,
          itemStyle: {
            color: isDark ? '#10b981' : '#059669',
            borderRadius: [0, 0, 2, 2],
          },
        },
        {
          name: '失败',
          type: 'bar',
          stack: 'throughput',
          barMaxWidth: 26,
          data: seriesData.failed,
          itemStyle: { color: isDark ? '#f43f5e' : '#e11d48' },
        },
        {
          name: '取消',
          type: 'bar',
          stack: 'throughput',
          barMaxWidth: 26,
          data: seriesData.cancelled,
          itemStyle: { color: isDark ? '#f59e0b' : '#d97706' },
        },
        {
          name: '丢弃',
          type: 'bar',
          stack: 'throughput',
          barMaxWidth: 26,
          data: seriesData.discarded,
          itemStyle: {
            color: isDark ? '#64748b' : '#94a3b8',
            borderRadius: [3, 3, 0, 0],
          },
        },
        {
          name: '成功率',
          type: 'line',
          yAxisIndex: 1,
          connectNulls: false,
          smooth: 0.35,
          symbol: 'circle',
          symbolSize: 6,
          showSymbol: seriesData.labels.length <= 24,
          data: seriesData.successRates,
          itemStyle: {
            color: rateColor,
            borderColor: isDark ? '#111622' : '#ffffff',
            borderWidth: 2,
          },
          lineStyle: { width: 2.2, color: rateColor },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: isDark ? 'rgba(56, 189, 248, 0.16)' : 'rgba(2, 132, 199, 0.12)' },
              { offset: 1, color: 'rgba(56, 189, 248, 0.0)' },
            ]),
          },
        },
      ],
    });
  }, [seriesData, theme]);

  return (
    <figure className="console-card flex h-full flex-col space-y-3 rounded-2xl p-5">
      <figcaption className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 className="text-sm font-semibold tracking-tight text-[var(--text-primary)]">
            执行吞吐与成功率趋势
          </h2>
          <p className="mt-0.5 text-xs text-[var(--text-muted)]">
            左轴为各终态执行次数堆叠，右轴为有效执行成功率（成功 / (成功 + 失败)，不含取消与丢弃）
            {onSelectBucket ? ' · 点击柱体或明细行可下钻该时段执行记录' : ''}
          </p>
        </div>
        <span className="rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 py-0.5 text-[10px] font-mono-tabular text-[var(--text-muted)]">
          Apache ECharts 6
        </span>
      </figcaption>

      <div
        ref={containerRef}
        role="img"
        aria-label="执行吞吐堆叠柱状图与成功率折线图"
        data-testid="overview-echarts-container"
        className="h-80 min-h-80 w-full"
      />

      <details className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2 text-xs">
        <summary className="cursor-pointer font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]">
          查看趋势数据明细表（共 {trend.length} 个时间桶）
        </summary>
        <div className="mt-2.5 max-h-56 overflow-auto">
          <table className="w-full border-separate border-spacing-0 text-left font-mono-tabular text-xs">
            <thead className="sticky top-0 bg-[var(--surface-canvas)]">
              <tr className="text-[var(--text-muted)]">
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">起始时间</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">总计</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">成功</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">失败</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">取消</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">丢弃</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-medium">成功率</th>
              </tr>
            </thead>
            <tbody>
              {trend.map((b, idx) => (
                <tr
                  key={`${b.bucketStartMs}-${idx}`}
                  onClick={onSelectBucket ? () => onSelectBucket(b) : undefined}
                  className={
                    onSelectBucket
                      ? 'cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50'
                      : 'hover:bg-[var(--surface-hover)]/40'
                  }
                >
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">
                    {onSelectBucket ? (
                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          onSelectBucket(b);
                        }}
                        className="text-left text-[var(--brand)] underline-offset-2 hover:underline cursor-pointer"
                      >
                        {formatEpochMs(b.bucketStartMs)}
                      </button>
                    ) : (
                      formatEpochMs(b.bucketStartMs)
                    )}
                  </td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{b.total ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5 text-emerald-600 dark:text-emerald-400">{b.succeeded ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5 text-rose-600 dark:text-rose-400">{b.failed ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5 text-amber-600 dark:text-amber-400">{b.cancelled ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5 text-[var(--text-muted)]">{b.discarded ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5 font-semibold">
                    {seriesData.successRates[idx] !== null ? `${seriesData.successRates[idx]}%` : '—'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </figure>
  );
}
