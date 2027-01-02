/**
 * 动态切片父执行详情内嵌分片监控与钻取面板。
 *
 * <p>主流程概览：1) 按 parentExecutionId 分页/按状态拉取 SHARD_TASK 明细与聚合进度（活跃态轮询、
 * 异常退避、收敛终态自动补拉最终快照）；2) 展示 ShardingProgressBar 与可键盘滚动的分片表格，支持单分片
 * 日志与结构化 output_json 钻取；3) 对终态 FAILED/CANCELLED 父实例提供受 execution:trigger 权限控制的
 * 一键「续跑失败分片」并跳转至新派生父实例。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useRef, useState } from 'react';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  Braces,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Eye,
  History,
  LayoutGrid,
  RefreshCw,
  RotateCcw,
  Terminal,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { JobExecutionStatus } from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { formatExecutionDuration, formatShortId, prettyPrintJson } from '../../utils/format';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { EXECUTION_STATUS_META } from './executionStatusMeta';
import { ShardingProgressBar } from './ShardingProgressBar';

// ===== 组件契约与筛选常量 =====

export interface ShardingShardsPanelProps {
  parentExecutionId: string;
  parentStatus?: JobExecutionStatus;
  canTrigger: boolean;
  canReadLog: boolean;
  onSelectExecution: (executionId: string, initialTab: 'context' | 'logs') => void;
  onResumedParent: (newParentId: string) => void;
}

const SHARD_STATUS_FILTERS: Array<{ value: JobExecutionStatus | ''; label: string }> = [
  { value: '', label: '全部状态' },
  { value: 'SUCCEEDED', label: 'SUCCEEDED 成功' },
  { value: 'FAILED', label: 'FAILED 失败' },
  { value: 'RUNNING', label: 'RUNNING 运行中' },
  { value: 'PENDING', label: 'PENDING 待执行' },
  { value: 'CANCELLED', label: 'CANCELLED 已取消' },
  { value: 'DISCARDED', label: 'DISCARDED 已丢弃' },
];

const PAGE_SIZE_OPTIONS = [5, 10, 20] as const;

export function ShardingShardsPanel({
  parentExecutionId,
  parentStatus,
  canTrigger,
  canReadLog,
  onSelectExecution,
  onResumedParent,
}: ShardingShardsPanelProps) {
  // ===== 状态、分页查询与续跑变更 =====
  const { notify } = useConsole();
  const queryClient = useQueryClient();

  const [statusFilter, setStatusFilter] = useState<JobExecutionStatus | ''>('');
  const [page, setPage] = useState(1);
  const [size, setSize] = useState<number>(10);
  const [resumeError, setResumeError] = useState<string | null>(null);
  const [expandedOutputId, setExpandedOutputId] = useState<string | null>(null);
  const parentIdRef = useRef<string>(parentExecutionId);

  const isParentActive = parentStatus === 'PENDING' || parentStatus === 'RUNNING';
  const prevActiveRef = useRef(isParentActive);
  const canShowResumeButton =
    canTrigger && (parentStatus === 'FAILED' || parentStatus === 'CANCELLED');

  useEffect(() => {
    parentIdRef.current = parentExecutionId;
    prevActiveRef.current = isParentActive;
    setStatusFilter('');
    setPage(1);
    setResumeError(null);
    setExpandedOutputId(null);
  }, [parentExecutionId]);

  const shardsQuery = useQuery({
    queryKey: ['execution-shards', parentExecutionId, statusFilter, page, size],
    queryFn: () =>
      adminApi.listExecutionShards(parentExecutionId, {
        status: statusFilter,
        page,
        size,
      }),
    placeholderData: keepPreviousData,
    refetchInterval: (q) => (isParentActive && q.state.status !== 'error' ? 2000 : false),
  });

  // 父实例由活跃态进入终态瞬间补拉一次，确保进度条与分片列表收敛到最终状态
  useEffect(() => {
    if (prevActiveRef.current && !isParentActive) {
      void shardsQuery.refetch();
    }
    prevActiveRef.current = isParentActive;
  }, [isParentActive, parentExecutionId, shardsQuery.refetch]);

  const resumeMutation = useMutation({
    mutationFn: (id: string) => adminApi.resumeFailedShards(id, {}),
    onMutate: () => {
      setResumeError(null);
    },
    onSuccess: (res, sourceId) => {
      void queryClient.invalidateQueries({ queryKey: ['executions'] });
      void queryClient.invalidateQueries({ queryKey: ['execution-shards', sourceId] });
      void queryClient.invalidateQueries({ queryKey: ['execution-shards-summary', sourceId] });
      const newId = res.execution?.id ?? '';
      notify('success', `已派生续跑父实例 ${formatShortId(newId)}，仅重跑失败/取消分片`);
      if (parentIdRef.current !== sourceId) return;
      if (newId) {
        onResumedParent(newId);
      }
    },
    onError: (err, sourceId) => {
      if (parentIdRef.current !== sourceId) return;
      setResumeError(err instanceof AdminApiError ? err.message : '续跑失败分片失败');
    },
  });

  const summary = shardsQuery.data;
  const items = summary?.items ?? [];
  const filteredTotal = summary?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(filteredTotal / size));

  return (
    <section
      data-testid="sharding-shards-panel"
      className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5"
    >
      {/* 标题栏与一键续跑失败分片操作 */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <LayoutGrid className="size-4 text-[var(--brand)]" aria-hidden="true" />
          <h3 className="text-xs font-semibold text-[var(--text-primary)]">
            动态切片分片进度与明细 (SHARD_TASK)
          </h3>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          {canShowResumeButton && (
            <Button
              type="button"
              size="sm"
              variant="primary"
              data-testid="resume-failed-shards-btn"
              disabled={resumeMutation.isPending}
              onClick={() => resumeMutation.mutate(parentExecutionId)}
            >
              <RotateCcw className="size-3.5" aria-hidden="true" />
              {resumeMutation.isPending ? '派发续跑中...' : '续跑失败分片'}
            </Button>
          )}
          <Button
            type="button"
            size="sm"
            variant="ghost"
            disabled={shardsQuery.isFetching}
            onClick={() => void shardsQuery.refetch()}
          >
            <RefreshCw
              className={cn('size-3.5', shardsQuery.isFetching && 'animate-spin')}
              aria-hidden="true"
            />
            刷新分片
          </Button>
        </div>
      </div>

      {/* 实时百分比进度条与状态分布 */}
      {summary && <ShardingProgressBar summary={summary} />}

      {resumeError && (
        <div
          role="alert"
          data-testid="sharding-resume-error"
          className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
        >
          <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>{resumeError}</span>
        </div>
      )}

      {/* 分片状态筛选与分页大小控制 */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] pt-2.5">
        <div className="flex flex-wrap items-center gap-2">
          <label htmlFor="shard-status-filter" className="text-[11px] font-medium text-[var(--text-muted)]">
            分片状态
          </label>
          <select
            id="shard-status-filter"
            value={statusFilter}
            onChange={(e) => {
              setStatusFilter(e.target.value as JobExecutionStatus | '');
              setPage(1);
            }}
            className="console-field-input h-8 min-w-36 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            {SHARD_STATUS_FILTERS.map((opt) => (
              <option key={opt.value || 'ALL'} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </select>
        </div>

        <div className="flex items-center gap-2 text-[11px] text-[var(--text-muted)]">
          <label htmlFor="shard-page-size">每页</label>
          <select
            id="shard-page-size"
            value={String(size)}
            onChange={(e) => {
              setSize(Number(e.target.value));
              setPage(1);
            }}
            className="console-field-input h-7 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
          >
            {PAGE_SIZE_OPTIONS.map((opt) => (
              <option key={opt} value={String(opt)}>
                {opt} 条
              </option>
            ))}
          </select>
        </div>
      </div>

      {/* 可键盘滚动的分片子实例表格 */}
      {shardsQuery.isLoading ? (
        <p className="py-6 text-center text-xs text-[var(--text-muted)]">正在加载分片列表...</p>
      ) : shardsQuery.isError ? (
        <p role="alert" className="text-xs text-[var(--status-danger)]">
          加载分片明细失败：{shardsQuery.error instanceof Error ? shardsQuery.error.message : '未知错误'}
        </p>
      ) : items.length === 0 ? (
        <p className="py-6 text-center text-xs text-[var(--text-muted)]">
          {statusFilter
            ? `当前筛选状态（${statusFilter}）下暂无分片记录`
            : '暂无分片子执行记录（可能尚未完成 SHARD_MAP 拆片或返回 0 分片空作业）'}
        </p>
      ) : (
        <div
          tabIndex={0}
          role="region"
          aria-label="动态切片子分片列表"
          className="console-table-scroll max-h-80 overflow-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)]"
        >
          <table className="w-full border-separate border-spacing-0 text-left text-xs">
            <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold text-[var(--text-muted)]">
              <tr>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2 whitespace-nowrap">
                  分片索引
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2 whitespace-nowrap">
                  状态 / 来源
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2 whitespace-nowrap">
                  耗时 / 节点
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2">
                  结构化输出 / 摘要
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2 text-right whitespace-nowrap">
                  钻取操作
                </th>
              </tr>
            </thead>
            <tbody>
              {items.map((shard) => {
                const stMeta = shard.status ? EXECUTION_STATUS_META[shard.status] : undefined;
                const shardLabel =
                  shard.shardIndex !== undefined && shard.shardIndex !== null
                    ? `索引 ${shard.shardIndex}${shard.shardTotal ? ` / 共 ${shard.shardTotal} 片` : ''}`
                    : formatShortId(shard.id);
                const isExpanded = Boolean(shard.id && expandedOutputId === shard.id);
                const logTargetId =
                  shard.reusedSnapshot && shard.resumedFromExecutionId
                    ? shard.resumedFromExecutionId
                    : shard.id;
                return (
                  <tr
                    key={shard.id}
                    data-testid={`shard-row-${shard.shardIndex ?? shard.id}`}
                    onClick={() => shard.id && onSelectExecution(shard.id, 'context')}
                    className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50"
                  >
                    <td className="border-b border-[var(--border-subtle)] px-2.5 py-2.5 align-middle whitespace-nowrap">
                      <div className="space-y-0.5">
                        <span className="font-mono-tabular font-semibold text-[var(--text-primary)]">
                          {shardLabel}
                        </span>
                        <p className="font-mono-tabular text-[10px] text-[var(--text-muted)]">
                          {formatShortId(shard.id)}
                        </p>
                      </div>
                    </td>
                    <td className="border-b border-[var(--border-subtle)] px-2.5 py-2.5 align-middle whitespace-nowrap">
                      <div className="flex flex-wrap items-center gap-1">
                        {stMeta ? <Badge tone={stMeta.tone}>{stMeta.label}</Badge> : '—'}
                        {shard.reusedSnapshot ? (
                          <Badge
                            tone="info"
                            className="border-violet-500/35 bg-violet-500/12 text-violet-700 dark:border-violet-400/35 dark:bg-violet-400/15 dark:text-violet-300"
                          >
                            <History className="size-2.5" aria-hidden="true" />
                            复用快照
                          </Badge>
                        ) : shard.resumedFromExecutionId ? (
                          <Badge tone="warn">补跑</Badge>
                        ) : null}
                      </div>
                    </td>
                    <td className="border-b border-[var(--border-subtle)] px-2.5 py-2.5 align-middle whitespace-nowrap">
                      <p className="font-mono-tabular text-[var(--text-primary)]">
                        {formatExecutionDuration(shard.startedAt, shard.finishedAt)}
                      </p>
                      <p
                        title={shard.leaseOwner ?? undefined}
                        className="max-w-28 truncate font-mono-tabular text-[10px] text-[var(--text-muted)]"
                      >
                        {shard.leaseOwner ?? '—'}
                      </p>
                    </td>
                    <td className="border-b border-[var(--border-subtle)] px-2.5 py-2.5 align-middle">
                      <div className="min-w-[10.5rem] max-w-[19rem] space-y-1.5">
                        {shard.outputJson && (
                          <div className="space-y-1.5">
                            <div className="flex items-center gap-1.5">
                              <Badge tone="ok" className="shrink-0">
                                <Braces className="size-2.5" aria-hidden="true" />
                                output_json
                              </Badge>
                              <span
                                title={shard.outputJson}
                                className="min-w-0 flex-1 truncate font-mono-tabular text-[11px] text-[var(--text-secondary)]"
                              >
                                {shard.outputJson}
                              </span>
                              {shard.id && (
                                <button
                                  type="button"
                                  aria-expanded={isExpanded}
                                  aria-label={isExpanded ? '收起 output_json 预览' : '展开 output_json 预览'}
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    setExpandedOutputId((prev) => (prev === shard.id ? null : shard.id!));
                                  }}
                                  className="inline-flex shrink-0 cursor-pointer items-center gap-0.5 rounded border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--brand)] transition-colors hover:bg-[var(--brand-soft)]"
                                >
                                  {isExpanded ? (
                                    <>
                                      <ChevronUp className="size-3" aria-hidden="true" />
                                      收起
                                    </>
                                  ) : (
                                    <>
                                      <ChevronDown className="size-3" aria-hidden="true" />
                                      预览
                                    </>
                                  )}
                                </button>
                              )}
                            </div>
                            {isExpanded && (
                              <pre
                                onClick={(e) => e.stopPropagation()}
                                className="console-reveal-in max-h-40 overflow-auto rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-2 font-mono-tabular text-[11px] leading-4 text-[var(--text-primary)] whitespace-pre-wrap break-all"
                              >
                                {prettyPrintJson(shard.outputJson)}
                              </pre>
                            )}
                          </div>
                        )}
                        {shard.errorMessage ? (
                          <p
                            title={`${shard.errorCode ? `[${shard.errorCode}] ` : ''}${shard.errorMessage}`}
                            className="truncate font-mono-tabular text-[11px] text-rose-700 dark:text-rose-300"
                          >
                            {shard.errorCode ? `[${shard.errorCode}] ` : ''}
                            {shard.errorMessage}
                          </p>
                        ) : (
                          !shard.outputJson && (
                            <p
                              title={shard.resultSummary ?? undefined}
                              className="truncate font-mono-tabular text-[11px] text-[var(--text-secondary)]"
                            >
                              {shard.resultSummary ?? '—'}
                            </p>
                          )
                        )}
                      </div>
                    </td>
                    <td className="border-b border-[var(--border-subtle)] px-2.5 py-2.5 text-right align-middle whitespace-nowrap">
                      <div
                        className="inline-flex items-center gap-1"
                        onClick={(e) => e.stopPropagation()}
                      >
                        {canReadLog && logTargetId && (
                          <Button
                            type="button"
                            size="sm"
                            variant="secondary"
                            title={
                              shard.reusedSnapshot && shard.resumedFromExecutionId
                                ? '查看复用来源原分片日志'
                                : '查看实时日志'
                            }
                            aria-label={`查看分片 #${shard.shardIndex ?? shard.id} 实时日志`}
                            onClick={() => onSelectExecution(logTargetId, 'logs')}
                          >
                            <Terminal className="size-3.5" aria-hidden="true" />
                            日志
                          </Button>
                        )}
                        {shard.id && (
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            aria-label={`查看分片 #${shard.shardIndex ?? shard.id} 详情与输出`}
                            onClick={() => onSelectExecution(shard.id!, 'context')}
                          >
                            <Eye className="size-3.5" aria-hidden="true" />
                            详情
                          </Button>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {/* 分片分页脚 */}
      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--text-muted)]">
        <span data-testid="sharding-pagination-info" className="font-mono-tabular">
          当前筛选共 <strong className="font-semibold text-[var(--text-primary)]">{filteredTotal}</strong> 片 · 第{' '}
          {page} / {totalPages} 页
        </span>
        <div className="flex items-center gap-1.5">
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={page <= 1}
            onClick={() => setPage((p) => Math.max(1, p - 1))}
          >
            <ChevronLeft className="size-3.5" aria-hidden="true" />
            上一页
          </Button>
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={page >= totalPages}
            onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
          >
            下一页
            <ChevronRight className="size-3.5" aria-hidden="true" />
          </Button>
        </div>
      </div>
    </section>
  );
}
