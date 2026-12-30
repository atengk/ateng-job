/**
 * 广播父执行详情内嵌子执行明细面板：按目标节点展示子实例状态、一键跳转子执行实时 SSE 日志、
 * 对失败/终态子实例执行单节点定向重跑，并清晰提示 409 TARGET_NODE_OFFLINE 节点离线冲突。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useEffect, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { AlertCircle, Eye, Radio, RefreshCw, RotateCcw, Terminal } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { JobExecutionResponse, JobExecutionStatus } from '../../api/types';
import { formatExecutionDuration, formatShortId } from '../../utils/format';
import { useConsole } from '../../context/ConsoleContext';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { BroadcastProgressBar } from './BroadcastProgressBar';
import { EXECUTION_STATUS_META } from './ExecutionDetailDrawer';

export interface BroadcastChildrenPanelProps {
  parentExecutionId: string;
  parentStatus?: JobExecutionStatus;
  canTrigger: boolean;
  canReadLog: boolean;
  onSelectChild: (childId: string, initialTab: 'context' | 'logs') => void;
}

export function BroadcastChildrenPanel({
  parentExecutionId,
  parentStatus,
  canTrigger,
  canReadLog,
  onSelectChild,
}: BroadcastChildrenPanelProps) {
  const { notify } = useConsole();
  const queryClient = useQueryClient();
  const [rerunError, setRerunError] = useState<string | null>(null);
  const [rerunningChildId, setRerunningChildId] = useState<string | null>(null);
  const parentIdRef = useRef<string>(parentExecutionId);

  useEffect(() => {
    parentIdRef.current = parentExecutionId;
    setRerunError(null);
    setRerunningChildId(null);
  }, [parentExecutionId]);

  const isParentActive = parentStatus === 'PENDING' || parentStatus === 'RUNNING';

  const childrenQuery = useQuery({
    queryKey: ['execution-children', parentExecutionId],
    queryFn: () => adminApi.listExecutionChildren(parentExecutionId),
    refetchInterval: isParentActive ? 2000 : false,
  });

  const childRerunMutation = useMutation({
    mutationFn: ({ child }: { parentId: string; child: JobExecutionResponse }) =>
      adminApi.rerunExecution(child.id!, {}),
    onMutate: ({ child }) => {
      setRerunError(null);
      setRerunningChildId(child.id ?? null);
    },
    onSuccess: (res, { parentId, child }) => {
      void queryClient.invalidateQueries({ queryKey: ['execution-children', parentId] });
      void queryClient.invalidateQueries({ queryKey: ['executions'] });
      const newId = res.execution?.id ?? '';
      notify(
        'success',
        `已为节点 ${child.targetNodeId ?? '目标节点'} 定向派生重跑实例 ${formatShortId(newId)}`,
      );
      if (parentIdRef.current !== parentId) return;
      if (newId) {
        onSelectChild(newId, 'context');
      }
    },
    onError: (err, { parentId, child }) => {
      if (parentIdRef.current !== parentId) return;
      if (err instanceof AdminApiError && err.code === 'TARGET_NODE_OFFLINE') {
        setRerunError(
          `目标节点 ${child.targetNodeId ?? ''} 已离线或不再提供目标处理器（409 TARGET_NODE_OFFLINE）：${err.message}`,
        );
      } else {
        setRerunError(err instanceof AdminApiError ? err.message : '单节点定向重跑失败');
      }
    },
    onSettled: (_data, _error, { parentId }) => {
      if (parentIdRef.current === parentId) {
        setRerunningChildId(null);
      }
    },
  });

  const summary = childrenQuery.data;
  const children = summary?.items ?? [];

  return (
    <section
      data-testid="broadcast-children-panel"
      className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-1.5">
          <Radio className="size-4 text-[var(--brand)]" aria-hidden="true" />
          <h3 className="text-xs font-semibold text-[var(--text-primary)]">
            广播子执行明细（按目标节点扇出）
          </h3>
        </div>
        <Button
          type="button"
          size="sm"
          variant="ghost"
          disabled={childrenQuery.isFetching}
          onClick={() => void childrenQuery.refetch()}
        >
          <RefreshCw
            className={cn('size-3.5', childrenQuery.isFetching && 'animate-spin')}
            aria-hidden="true"
          />
          刷新子节点
        </Button>
      </div>

      {summary && <BroadcastProgressBar summary={summary} />}

      {rerunError && (
        <div
          role="alert"
          data-testid="broadcast-rerun-error"
          className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
        >
          <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>{rerunError}</span>
        </div>
      )}

      {childrenQuery.isLoading ? (
        <p className="py-4 text-center text-xs text-[var(--text-muted)]">正在加载广播子执行列表...</p>
      ) : childrenQuery.isError ? (
        <p role="alert" className="text-xs text-[var(--status-danger)]">
          加载广播子执行失败：{childrenQuery.error instanceof Error ? childrenQuery.error.message : '未知错误'}
        </p>
      ) : children.length === 0 ? (
        <p className="py-4 text-center text-xs text-[var(--text-muted)]">
          暂无广播子执行记录（可能尚未到期扇出或当时工作组无在线节点）。
        </p>
      ) : (
        <div className="space-y-2">
          {children.map((child) => {
            const stMeta = child.status ? EXECUTION_STATUS_META[child.status] : undefined;
            const isChildActive = child.status === 'PENDING' || child.status === 'RUNNING';
            const canRerunThisChild = canTrigger && !isChildActive && Boolean(child.id);
            return (
              <div
                key={child.id}
                data-testid={`broadcast-child-row-${child.targetNodeId ?? child.id}`}
                className="flex flex-wrap items-start justify-between gap-2.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3 py-2.5 text-xs sm:items-center"
              >
                <div className="min-w-0 flex-1 space-y-1">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Badge tone="neutral" className="font-mono-tabular font-semibold">
                      {child.targetNodeId ?? '未指定节点'}
                    </Badge>
                    {stMeta && <Badge tone={stMeta.tone}>{stMeta.label}</Badge>}
                    <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                      ID: {formatShortId(child.id)}
                    </span>
                    <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                      耗时：{formatExecutionDuration(child.startedAt, child.finishedAt)}
                    </span>
                  </div>
                  {child.errorMessage && (
                    <p
                      title={`${child.errorCode ? `[${child.errorCode}] ` : ''}${child.errorMessage}`}
                      className="break-words font-mono-tabular text-[11px] leading-relaxed text-rose-700 dark:text-rose-300"
                    >
                      {child.errorCode ? `[${child.errorCode}] ` : ''}
                      {child.errorMessage}
                    </p>
                  )}
                  {!child.errorMessage && child.resultSummary && (
                    <p
                      title={child.resultSummary}
                      className="break-words font-mono-tabular text-[11px] leading-relaxed text-[var(--text-secondary)]"
                    >
                      {child.resultSummary}
                    </p>
                  )}
                </div>

                <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                  {canReadLog && child.id && (
                    <Button
                      type="button"
                      size="sm"
                      variant="secondary"
                      aria-label={`查看节点 ${child.targetNodeId ?? child.id} 实时日志`}
                      onClick={() => onSelectChild(child.id!, 'logs')}
                    >
                      <Terminal className="size-3.5" aria-hidden="true" />
                      子日志
                    </Button>
                  )}
                  {child.id && (
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      aria-label={`查看节点 ${child.targetNodeId ?? child.id} 子执行详情`}
                      onClick={() => onSelectChild(child.id!, 'context')}
                    >
                      <Eye className="size-3.5" aria-hidden="true" />
                      详情
                    </Button>
                  )}
                  {canRerunThisChild && (
                    <Button
                      type="button"
                      size="sm"
                      variant={child.status === 'FAILED' ? 'primary' : 'secondary'}
                      disabled={childRerunMutation.isPending}
                      aria-label={`定向重跑节点 ${child.targetNodeId ?? child.id}`}
                      onClick={() => childRerunMutation.mutate({ parentId: parentExecutionId, child })}
                    >
                      <RotateCcw className="size-3.5" aria-hidden="true" />
                      {rerunningChildId === child.id ? '重跑中...' : '定向重跑'}
                    </Button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
