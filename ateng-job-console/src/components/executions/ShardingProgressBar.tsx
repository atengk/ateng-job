/**
 * 动态切片父执行实时聚合进度条（基于原生 <progress> 与多态计数徽标，支持列表行与详情抽屉复用）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useRef, type CSSProperties } from 'react';
import { useQuery } from '@tanstack/react-query';
import { adminApi } from '../../api/client';
import type { ExecutionShardsResponse, JobExecutionStatus } from '../../api/types';
import { Badge } from '../ui/Badge';

export interface ShardingProgressBarProps {
  summary: ExecutionShardsResponse;
  compact?: boolean;
}

export function ShardingProgressBar({ summary, compact = false }: ShardingProgressBarProps) {
  const total = summary.totalShards ?? 0;
  const succeeded = summary.succeeded ?? 0;
  const failed = summary.failed ?? 0;
  const running = summary.running ?? 0;
  const pending = summary.pending ?? 0;
  const cancelled = summary.cancelled ?? 0;
  const discarded = summary.discarded ?? 0;
  const completed =
    summary.completed !== undefined
      ? Math.min(total, summary.completed)
      : Math.min(total, succeeded + failed + cancelled + discarded);
  const pct =
    summary.progressPercent !== undefined
      ? Math.max(0, Math.min(100, Math.round(summary.progressPercent)))
      : total > 0
        ? Math.round((completed / total) * 100)
        : 0;

  const fillVar =
    failed > 0
      ? 'var(--status-danger)'
      : cancelled > 0
        ? 'var(--status-warn)'
        : completed >= total && total > 0
          ? 'var(--status-ok)'
          : 'var(--brand)';

  const progressStyle = { '--progress-fill': fillVar } as CSSProperties;

  return (
    <div
      data-testid="sharding-progress"
      className={compact ? 'min-w-40 space-y-1' : 'space-y-1.5'}
    >
      <div className="flex flex-wrap items-center justify-between gap-1.5 font-mono-tabular text-[11px]">
        <span className="font-medium text-[var(--text-primary)]">
          已完成 {completed} / {total} 分片
        </span>
        <span data-testid="sharding-progress-percent" className="font-semibold text-[var(--text-secondary)]">
          {pct}%
        </span>
      </div>
      <progress
        className="console-progress block"
        style={progressStyle}
        max={Math.max(1, total)}
        value={total > 0 ? completed : 0}
        aria-label={`动态切片执行进度：已完成 ${completed}/${total} 个分片（${pct}%，成功 ${succeeded}，失败 ${failed}，运行 ${running}，待执行 ${pending}）`}
      />
      <div className="flex flex-wrap items-center gap-1 font-mono-tabular text-[10px]">
        <Badge tone="ok">成功 {succeeded}</Badge>
        {(failed > 0 || !compact) && <Badge tone={failed > 0 ? 'danger' : 'neutral'}>失败 {failed}</Badge>}
        {(running > 0 || !compact) && <Badge tone={running > 0 ? 'info' : 'neutral'}>运行 {running}</Badge>}
        {(pending > 0 || !compact) && <Badge tone="neutral">待执行 {pending}</Badge>}
        {cancelled > 0 && <Badge tone="warn">取消 {cancelled}</Badge>}
        {discarded > 0 && <Badge tone="neutral">丢弃 {discarded}</Badge>}
      </div>
    </div>
  );
}

/**
 * 执行历史列表页内嵌的动态切片父执行实时进度查询单元（轻量仅拉取 1 条分片样本即可获取全量聚合计数）。
 */
export function ShardingRowProgress({
  executionId,
  parentStatus,
}: {
  executionId: string;
  parentStatus?: JobExecutionStatus;
}) {
  const isActive = parentStatus === 'PENDING' || parentStatus === 'RUNNING';
  const prevActiveRef = useRef(isActive);
  const query = useQuery({
    queryKey: ['execution-shards-summary', executionId],
    queryFn: () => adminApi.listExecutionShards(executionId, { page: 1, size: 1 }),
    refetchInterval: (q) => (isActive && q.state.status !== 'error' ? 4000 : false),
    staleTime: isActive ? 3000 : 15_000,
  });

  // 父实例由活跃态收敛至终态瞬间补拉一次，避免列表进度条停留在最后一次轮询的旧快照
  useEffect(() => {
    if (prevActiveRef.current && !isActive) {
      void query.refetch();
    }
    prevActiveRef.current = isActive;
  }, [isActive, executionId, query.refetch]);

  if (query.isLoading) {
    return <span className="text-[11px] text-[var(--text-muted)]">加载分片进度...</span>;
  }
  if (!query.data) {
    return null;
  }
  return <ShardingProgressBar summary={query.data} compact />;
}
