/**
 * 按需懒加载的 Apache ECharts 6 大盘趋势图组件（执行吞吐堆叠柱状 + 成功率折线双轴图）。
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
}

export default function OverviewTrendChart({ trend, theme }: OverviewTrendChartProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const chartRef = useRef<echarts.ECharts | null>(null);

  const seriesData = useMemo(() => {
    const labels: string[] = [];
    const succeeded: number[] = [];
    const failed: number[] = [];
    const cancelled: number[] = [];
    const discarded: number[] = [];
    const successRates: number[] = [];

    for (const bucket of trend) {
      const ok = bucket.succeeded ?? 0;
      const fail = bucket.failed ?? 0;
      const cancel = bucket.cancelled ?? 0;
      const discard = bucket.discarded ?? 0;
      const terminal = ok + fail + cancel + discard;
      labels.push(formatShortBucketTime(bucket.bucketStartMs));
      succeeded.push(ok);
      failed.push(fail);
      cancelled.push(cancel);
      discarded.push(discard);
      successRates.push(terminal > 0 ? Number(((ok / terminal) * 100).toFixed(1)) : 100);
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

    const ro = new ResizeObserver(() => {
      instance.resize();
    });
    ro.observe(el);

    return () => {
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
    const textColor = isDark ? '#94a3b8' : '#475569';
    const splitLineColor = isDark ? '#243044' : '#e2e8f0';
    const tooltipBg = isDark ? '#172033' : '#ffffff';
    const tooltipBorder = isDark ? '#334155' : '#cbd5e1';
    const tooltipText = isDark ? '#f1f5f9' : '#0f172a';

    instance.setOption({
      animationDuration: 300,
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow' },
        backgroundColor: tooltipBg,
        borderColor: tooltipBorder,
        textStyle: { color: tooltipText, fontSize: 12 },
      },
      legend: {
        top: 0,
        textStyle: { color: textColor, fontSize: 12 },
      },
      grid: {
        top: 40,
        left: 48,
        right: 52,
        bottom: 28,
      },
      xAxis: {
        type: 'category',
        data: seriesData.labels,
        axisLine: { lineStyle: { color: splitLineColor } },
        axisLabel: { color: textColor, fontSize: 11 },
      },
      yAxis: [
        {
          type: 'value',
          name: '次数',
          nameTextStyle: { color: textColor, fontSize: 11 },
          minInterval: 1,
          axisLabel: { color: textColor, fontSize: 11 },
          splitLine: { lineStyle: { color: splitLineColor } },
        },
        {
          type: 'value',
          name: '成功率 %',
          nameTextStyle: { color: textColor, fontSize: 11 },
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
          data: seriesData.succeeded,
          itemStyle: { color: isDark ? '#34d399' : '#059669' },
        },
        {
          name: '失败',
          type: 'bar',
          stack: 'throughput',
          data: seriesData.failed,
          itemStyle: { color: isDark ? '#f87171' : '#dc2626' },
        },
        {
          name: '取消',
          type: 'bar',
          stack: 'throughput',
          data: seriesData.cancelled,
          itemStyle: { color: isDark ? '#fbbf24' : '#d97706' },
        },
        {
          name: '丢弃',
          type: 'bar',
          stack: 'throughput',
          data: seriesData.discarded,
          itemStyle: { color: '#64748b' },
        },
        {
          name: '成功率',
          type: 'line',
          yAxisIndex: 1,
          smooth: true,
          symbolSize: 6,
          data: seriesData.successRates,
          itemStyle: { color: isDark ? '#22d3ee' : '#0284c7' },
          lineStyle: { width: 2, color: isDark ? '#22d3ee' : '#0284c7' },
        },
      ],
    });
  }, [seriesData, theme]);

  return (
    <figure className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4">
      <figcaption className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-sm font-semibold text-[var(--text-primary)]">
          执行吞吐与成功率趋势
        </span>
        <span className="text-xs text-[var(--text-muted)]">
          左轴为各状态执行次数堆叠，右轴为终态成功率百分比（Apache ECharts 6 按需加载）
        </span>
      </figcaption>

      <div
        ref={containerRef}
        role="img"
        aria-label="执行吞吐堆叠柱状图与成功率折线图"
        data-testid="overview-echarts-container"
        className="h-80 w-full"
      />

      <details className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 text-xs">
        <summary className="cursor-pointer font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]">
          查看趋势数据明细表（共 {trend.length} 个时间桶）
        </summary>
        <div className="mt-2 overflow-auto">
          <table className="w-full border-separate border-spacing-0 text-left font-mono-tabular text-xs">
            <thead>
              <tr className="text-[var(--text-secondary)]">
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">起始时间</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">总计</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">成功</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">失败</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">取消</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">丢弃</th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2 py-1.5">成功率</th>
              </tr>
            </thead>
            <tbody>
              {trend.map((b, idx) => (
                <tr key={`${b.bucketStartMs}-${idx}`}>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{formatEpochMs(b.bucketStartMs)}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{b.total ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{b.succeeded ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{b.failed ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{b.cancelled ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{b.discarded ?? 0}</td>
                  <td className="border-b border-[var(--border-subtle)] px-2 py-1.5">{seriesData.successRates[idx]}%</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </figure>
  );
}
