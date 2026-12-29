/**
 * 广播父执行聚合进度条（基于原生 <progress> 元素与高对比语义色，支持表格行与详情抽屉复用）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import type { CSSProperties } from 'react';
import { useQuery } from '@tanstack/react-query';
import { adminApi } from '../../api/client';
import type { ExecutionChildrenResponse, JobExecutionStatus } from '../../api/types';
import { Badge } from '../ui/Badge';

export interface BroadcastProgressBarProps {
  summary: ExecutionChildrenResponse;
  compact?: boolean;
}

export function BroadcastProgressBar({ summary, compact = false }: BroadcastProgressBarProps) {
  const total = summary.total ?? 0;
  const succeeded = summary.succeeded ?? 0;
  const failed = summary.failed ?? 0;
  const cancelled = summary.cancelled ?? 0;
  const discarded = summary.discarded ?? 0;
  const completed = Math.min(total, succeeded + failed + cancelled + discarded);
  const pct = total > 0 ? Math.round((completed / total) * 100) : 0;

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
      data-testid="broadcast-progress"
      className={compact ? 'min-w-36 space-y-1' : 'space-y-1.5'}
    >
      <div className="flex flex-wrap items-center justify-between gap-1.5 font-mono-tabular text-[11px]">
        <span className="font-medium text-[var(--text-primary)]">
          已完成 {completed} / {total} 节点
        </span>
        <span className="text-[var(--text-muted)]">{pct}%</span>
      </div>
      <progress
        className="console-progress block"
        style={progressStyle}
        max={Math.max(1, total)}
        value={total > 0 ? completed : 0}
        aria-label={`广播执行进度：已完成 ${completed}/${total} 个节点（成功 ${succeeded}，失败 ${failed}）`}
      />
      <div className="flex flex-wrap items-center gap-1 font-mono-tabular text-[10px]">
        <Badge tone="ok">成功 {succeeded}</Badge>
        {failed > 0 && <Badge tone="danger">失败 {failed}</Badge>}
        {(summary.running ?? 0) > 0 && <Badge tone="info">运行 {summary.running}</Badge>}
        {(summary.pending ?? 0) > 0 && <Badge tone="neutral">待执行 {summary.pending}</Badge>}
        {cancelled > 0 && <Badge tone="warn">取消 {cancelled}</Badge>}
        {discarded > 0 && <Badge tone="neutral">丢弃 {discarded}</Badge>}
      </div>
    </div>
  );
}

/**
 * 执行历史列表页内嵌的广播父执行实时进度查询单元（与详情抽屉共享 TanStack Query 缓存键）。
 */
export function BroadcastRowProgress({
  executionId,
  parentStatus,
}: {
  executionId: string;
  parentStatus?: JobExecutionStatus;
}) {
  const isActive = parentStatus === 'PENDING' || parentStatus === 'RUNNING';
  const query = useQuery({
    queryKey: ['execution-children', executionId],
    queryFn: () => adminApi.listExecutionChildren(executionId),
    // 列表行适度放宽轮询周期并在异常时暂停，降低大页活跃广播父实例的并发 N+1 放大风险
    refetchInterval: (q) => (isActive && q.state.status !== 'error' ? 5000 : false),
    staleTime: isActive ? 4000 : 15_000,
  });

  if (query.isLoading) {
    return <span className="text-[11px] text-[var(--text-muted)]">加载广播进度...</span>;
  }
  if (!query.data) {
    return null;
  }
  return <BroadcastProgressBar summary={query.data} compact />;
}
