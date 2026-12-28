/**
 * 运行大盘轻量摘要页（后续切片将接入 Apache ECharts 6 趋势图）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useQuery } from '@tanstack/react-query';
import { adminApi } from '../api/client';

export function OverviewPage() {
  const metricsQuery = useQuery({
    queryKey: ['overview-metrics'],
    queryFn: () => adminApi.getOverviewMetrics(12),
  });

  if (metricsQuery.isLoading) {
    return <p className="text-sm text-[var(--text-secondary)]">正在加载大盘指标...</p>;
  }
  if (metricsQuery.isError) {
    return (
      <div role="alert" className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300">
        加载大盘指标失败：{metricsQuery.error instanceof Error ? metricsQuery.error.message : '未知错误'}
      </div>
    );
  }

  const m = metricsQuery.data;
  const cards = [
    { label: '任务定义总数', value: m?.totalDefinitions ?? 0 },
    { label: '已启用定义', value: m?.enabledDefinitions ?? 0 },
    { label: '孤儿 / 未注册定义', value: m?.unregisteredDefinitions ?? 0 },
    { label: '当前待执行 / 运行中', value: `${m?.pendingActive ?? 0} / ${m?.runningActive ?? 0}` },
    { label: '近 24h 成功率', value: `${(((m?.successRate ?? 1) as number) * 100).toFixed(1)}%` },
    { label: '在线 Worker 节点', value: m?.onlineNodes ?? 0 },
  ];

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
        {cards.map((card) => (
          <div
            key={card.label}
            className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4"
          >
            <p className="text-xs text-[var(--text-secondary)]">{card.label}</p>
            <p className="mt-2 font-mono-tabular text-2xl font-semibold text-[var(--text-primary)]">
              {card.value}
            </p>
          </div>
        ))}
      </div>
    </div>
  );
}
