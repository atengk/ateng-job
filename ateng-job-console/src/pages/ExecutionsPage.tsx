/**
 * JobExecution 多维检索与排障列表页（支持深链 ?executionId=&tab=logs 自动展开实时日志抽屉、
 * 紧凑折叠 ID 一键复制与无障碍完整 ID 匹配）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useState } from 'react';
import { useSearchParams } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import {
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  Eye,
  History,
  LayoutGrid,
  Radio,
  RefreshCw,
  RotateCcw,
  Search,
} from 'lucide-react';
import { adminApi, type ExecutionListParams } from '../api/client';
import type {
  ExecutionKind,
  JobExecutionResponse,
  JobExecutionStatus,
  TriggerSource,
} from '../api/types';
import { formatEpochMs, formatExecutionDuration, formatShortId } from '../utils/format';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { cn } from '../components/ui/cn';
import {
  DateTimeRangePicker,
  type DateTimeRangeValue,
} from '../components/ui/DateTimeRangePicker';
import {
  EXECUTION_STATUS_META,
  ExecutionDetailDrawer,
} from '../components/executions/ExecutionDetailDrawer';
import { BroadcastRowProgress } from '../components/executions/BroadcastProgressBar';
import { ShardingRowProgress } from '../components/executions/ShardingProgressBar';

function parsePositiveIntParam(raw: string | null): number | null {
  if (!raw) return null;
  const parsed = Number(raw);
  return Number.isInteger(parsed) && parsed > 0 ? parsed : null;
}

const columnHelper = createColumnHelper<JobExecutionResponse>();

const STATUS_OPTIONS: JobExecutionStatus[] = [
  'PENDING',
  'RUNNING',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'DISCARDED',
];

const SOURCE_OPTIONS: TriggerSource[] = [
  'SCHEDULED',
  'MANUAL',
  'ONE_SHOT',
  'RERUN',
];

const EXECUTION_KIND_OPTIONS: Array<{ value: ExecutionKind; label: string; isChild?: boolean }> = [
  { value: 'STANDARD', label: '标准执行 (STANDARD)' },
  { value: 'SHARD_PARENT', label: '切片父实例 (SHARD_PARENT)' },
  { value: 'SHARD_MAP', label: 'Map 拆片 (SHARD_MAP)', isChild: true },
  { value: 'SHARD_TASK', label: '分片任务 (SHARD_TASK)', isChild: true },
  { value: 'SHARD_REDUCE', label: 'Reduce 汇总 (SHARD_REDUCE)', isChild: true },
  { value: 'BROADCAST_PARENT', label: '广播父实例 (BROADCAST_PARENT)' },
  { value: 'BROADCAST_CHILD', label: '广播子节点 (BROADCAST_CHILD)', isChild: true },
  { value: 'WORKFLOW_NODE', label: '工作流节点 (WORKFLOW_NODE)' },
];

const CHILD_EXECUTION_KINDS = new Set<ExecutionKind>(
  EXECUTION_KIND_OPTIONS.filter((opt) => opt.isChild).map((opt) => opt.value),
);

export function ExecutionsPage() {
  const [searchParams, setSearchParams] = useSearchParams();
  const [draftDefKey, setDraftDefKey] = useState('');
  const [draftBizKey, setDraftBizKey] = useState('');
  const [draftWorkerGroup, setDraftWorkerGroup] = useState('');
  const [draftStatus, setDraftStatus] = useState<JobExecutionStatus | ''>('');
  const [draftSource, setDraftSource] = useState<TriggerSource | ''>('');
  const [draftKind, setDraftKind] = useState<ExecutionKind | ''>('');
  const [draftTopLevelOnly, setDraftTopLevelOnly] = useState(true);
  const [draftRange, setDraftRange] = useState<DateTimeRangeValue>({});

  const [rangeError, setRangeError] = useState<string | null>(null);
  const [applied, setApplied] = useState<ExecutionListParams>({
    page: 1,
    size: 20,
    topLevelOnly: true,
  });
  const [selectedExecId, setSelectedExecId] = useState<string | null>(() =>
    searchParams.get('executionId'),
  );
  const [drawerInitialTab, setDrawerInitialTab] = useState<'context' | 'logs'>(() =>
    searchParams.get('tab') === 'logs' ? 'logs' : 'context',
  );
  const [drawerInitialAttempt, setDrawerInitialAttempt] = useState<number | 'ALL'>(
    () => parsePositiveIntParam(searchParams.get('attempt')) ?? 'ALL',
  );
  const [drawerHighlightSeq, setDrawerHighlightSeq] = useState<number | null>(() =>
    parsePositiveIntParam(searchParams.get('seq')),
  );
  const [copiedId, setCopiedId] = useState<string | null>(null);

  // 响应外部跳转带入的 ?executionId=...&tab=logs&attempt=...&seq=...（例如触发弹窗或全文日志检索命中跳转）
  useEffect(() => {
    const queryExecId = searchParams.get('executionId');
    if (queryExecId) {
      setSelectedExecId(queryExecId);
      setDrawerInitialTab(searchParams.get('tab') === 'logs' ? 'logs' : 'context');
      setDrawerInitialAttempt(parsePositiveIntParam(searchParams.get('attempt')) ?? 'ALL');
      setDrawerHighlightSeq(parsePositiveIntParam(searchParams.get('seq')));
    }
  }, [searchParams]);

  const execQuery = useQuery({
    queryKey: ['executions', applied],
    queryFn: () => adminApi.listExecutions(applied),
  });

  const handleCopyId = async (event: React.MouseEvent, id: string) => {
    event.stopPropagation();
    if (!navigator.clipboard?.writeText) return;
    try {
      await navigator.clipboard.writeText(id);
      setCopiedId(id);
      window.setTimeout(() => setCopiedId((prev) => (prev === id ? null : prev)), 1400);
    } catch {
      // 忽略无剪贴板权限环境
    }
  };

  const columns = useMemo(
    () => [
      columnHelper.accessor('id', {
        header: '执行 ID',
        cell: (info) => {
          const fullId = info.getValue() ?? '';
          const isCopied = copiedId === fullId && fullId.length > 0;
          return (
            <div className="relative inline-flex items-center gap-1.5 whitespace-nowrap">
              <span
                title={fullId}
                className="font-mono-tabular text-xs font-medium text-[var(--text-primary)]"
              >
                {formatShortId(fullId)}
              </span>
              {/* 保留完整 ID 供读屏与端到端检索精准定位，同时保持桌面列宽清爽 */}
              <span className="visually-hidden">{fullId}</span>
              {fullId && (
                <button
                  type="button"
                  aria-label={`复制执行 ID ${fullId}`}
                  title="复制完整执行 ID"
                  onClick={(e) => void handleCopyId(e, fullId)}
                  className="rounded p-1 text-[var(--text-muted)] opacity-60 transition-all hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] hover:opacity-100 cursor-pointer"
                >
                  {isCopied ? (
                    <Check className="size-3 text-emerald-500" aria-hidden="true" />
                  ) : (
                    <Copy className="size-3" aria-hidden="true" />
                  )}
                </button>
              )}
            </div>
          );
        },
      }),
      columnHelper.accessor('definitionKey', {
        header: '任务定义 / 工作组',
        cell: (info) => {
          const row = info.row.original;
          return (
            <div className="min-w-0 max-w-[12.5rem] space-y-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <p
                  title={row.definitionKey}
                  className="truncate font-mono-tabular text-xs font-semibold text-[var(--text-primary)]"
                >
                  {row.definitionKey}
                </p>
                {row.executionKind === 'BROADCAST_PARENT' && (
                  <Badge tone="info">
                    <Radio className="size-3" aria-hidden="true" />
                    广播父
                  </Badge>
                )}
                {row.executionKind === 'BROADCAST_CHILD' && (
                  <Badge tone="neutral" className="font-mono-tabular">
                    子 · {row.targetNodeId ?? 'node'}
                  </Badge>
                )}
                {row.executionKind === 'SHARD_PARENT' && (
                  <Badge tone="info">
                    <LayoutGrid className="size-3" aria-hidden="true" />
                    切片父
                  </Badge>
                )}
                {row.executionKind === 'SHARD_MAP' && <Badge tone="neutral">Map 拆片</Badge>}
                {row.executionKind === 'SHARD_TASK' && (
                  <Badge tone="neutral" className="font-mono-tabular">
                    索引 {row.shardIndex ?? 0}
                    {row.shardTotal ? ` / 共 ${row.shardTotal} 片` : ''}
                  </Badge>
                )}
                {row.executionKind === 'SHARD_REDUCE' && <Badge tone="neutral">Reduce 汇总</Badge>}
                {row.reusedSnapshot ? (
                  <Badge
                    tone="info"
                    className="border-violet-500/35 bg-violet-500/12 text-violet-700 dark:border-violet-400/35 dark:bg-violet-400/15 dark:text-violet-300"
                  >
                    <History className="size-3" aria-hidden="true" />
                    复用快照
                  </Badge>
                ) : row.resumedFromExecutionId ? (
                  <Badge tone="warn">{row.executionKind === 'SHARD_TASK' ? '补跑' : '续跑'}</Badge>
                ) : null}
              </div>
              <p className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                {row.workerGroup ?? 'default'}
              </p>
            </div>
          );
        },
      }),
      columnHelper.accessor('status', {
        header: '状态',
        cell: (info) => {
          const status = info.getValue();
          if (!status) return '—';
          const meta = EXECUTION_STATUS_META[status];
          const dotClass =
            status === 'SUCCEEDED'
              ? 'bg-emerald-500'
              : status === 'FAILED'
                ? 'bg-rose-500'
                : status === 'RUNNING'
                  ? 'bg-sky-500 animate-pulse'
                  : status === 'PENDING'
                    ? 'bg-sky-400'
                    : status === 'CANCELLED'
                      ? 'bg-amber-500'
                      : 'bg-slate-400';
          const row = info.row.original;
          return (
            <div className="space-y-1.5">
              <Badge tone={meta.tone}>
                <span className={cn('size-1.5 rounded-full', dotClass)} aria-hidden="true" />
                {status}
              </Badge>
              {row.executionKind === 'BROADCAST_PARENT' && row.id && (
                <BroadcastRowProgress executionId={row.id} parentStatus={row.status} />
              )}
              {row.executionKind === 'SHARD_PARENT' && row.id && (
                <ShardingRowProgress executionId={row.id} parentStatus={row.status} />
              )}
            </div>
          );
        },
      }),
      columnHelper.accessor('bizKey', {
        header: 'bizKey',
        cell: (info) => {
          const val = info.getValue();
          return val ? (
            <span
              title={val}
              className="inline-block max-w-32 truncate rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 font-mono-tabular text-[11px] text-[var(--text-primary)]"
            >
              {val}
            </span>
          ) : (
            <span className="text-xs text-[var(--text-muted)]">—</span>
          );
        },
      }),
      columnHelper.accessor('attempt', {
        header: '尝试',
        cell: (info) => {
          const row = info.row.original;
          if (row.reusedSnapshot) {
            return (
              <span
                title="直接复用原成功分片快照，本轮未重新执行"
                className="font-mono-tabular text-xs font-medium text-violet-600 dark:text-violet-300"
              >
                复用
              </span>
            );
          }
          const att = info.getValue() ?? 1;
          return (
            <span
              className={cn(
                'font-mono-tabular text-xs',
                att > 1 ? 'font-semibold text-amber-600 dark:text-amber-400' : 'text-[var(--text-secondary)]',
              )}
            >
              #{att}
            </span>
          );
        },
      }),
      columnHelper.accessor('triggerSource', {
        header: '来源',
        cell: (info) => (
          <Badge tone={info.getValue() === 'MANUAL' || info.getValue() === 'RERUN' ? 'info' : 'neutral'}>
            {info.getValue() ?? '—'}
          </Badge>
        ),
      }),
      columnHelper.accessor('scheduledAt', {
        header: '计划触发',
        cell: (info) => (
          <span className="whitespace-nowrap font-mono-tabular text-xs text-[var(--text-secondary)]">
            {formatEpochMs(info.getValue())}
          </span>
        ),
      }),
      columnHelper.display({
        id: 'duration',
        header: '耗时',
        cell: (info) => {
          const row = info.row.original;
          return (
            <span className="whitespace-nowrap font-mono-tabular text-xs font-medium text-[var(--text-primary)]">
              {formatExecutionDuration(row.startedAt, row.finishedAt)}
            </span>
          );
        },
      }),
      columnHelper.display({
        id: 'actions',
        header: '操作',
        cell: (info) => {
          const row = info.row.original;
          return (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              aria-label={`查看执行 ${row.id} 详情`}
              onClick={(e) => {
                e.stopPropagation();
                if (row.id) {
                  setDrawerInitialTab('context');
                  setDrawerInitialAttempt('ALL');
                  setDrawerHighlightSeq(null);
                  setSelectedExecId(row.id);
                }
              }}
            >
              <Eye className="size-3.5" aria-hidden="true" />
              详情
            </Button>
          );
        },
      }),
    ],
    [copiedId],
  );

  const items = execQuery.data?.items ?? [];
  const total = execQuery.data?.total ?? 0;
  const page = applied.page ?? 1;
  const size = applied.size ?? 20;
  const totalPages = Math.max(1, Math.ceil(total / size));

  const table = useReactTable({
    data: items,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  const handleSearch = (event?: React.FormEvent) => {
    event?.preventDefault();
    if (rangeError) {
      return;
    }
    setApplied({
      definitionKey: draftDefKey.trim() || undefined,
      bizKey: draftBizKey.trim() || undefined,
      workerGroup: draftWorkerGroup.trim() || undefined,
      status: draftStatus,
      triggerSource: draftSource,
      executionKind: draftKind,
      topLevelOnly: draftTopLevelOnly,
      from: draftRange.fromMs,
      to: draftRange.toMs,
      page: 1,
      size,
    });
  };

  const handleReset = () => {
    setDraftDefKey('');
    setDraftBizKey('');
    setDraftWorkerGroup('');
    setDraftStatus('');
    setDraftSource('');
    setDraftKind('');
    setDraftTopLevelOnly(true);
    setDraftRange({});
    setRangeError(null);
    setApplied({ page: 1, size, topLevelOnly: true });
  };

  const handleCloseDrawer = () => {
    setSelectedExecId(null);
    setDrawerInitialAttempt('ALL');
    setDrawerHighlightSeq(null);
    if (
      searchParams.has('executionId') ||
      searchParams.has('tab') ||
      searchParams.has('attempt') ||
      searchParams.has('seq')
    ) {
      const next = new URLSearchParams(searchParams);
      next.delete('executionId');
      next.delete('tab');
      next.delete('attempt');
      next.delete('seq');
      setSearchParams(next, { replace: true });
    }
  };

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 多维筛选面板 */}
      <form onSubmit={handleSearch} className="console-card shrink-0 space-y-3 rounded-2xl p-4">
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6">
          <div className="space-y-1">
            <label htmlFor="exec-filter-def" className="block text-[11px] font-medium text-[var(--text-muted)]">
              定义键 (definitionKey)
            </label>
            <input
              id="exec-filter-def"
              type="text"
              value={draftDefKey}
              onChange={(e) => setDraftDefKey(e.target.value)}
              placeholder="order-dispatch"
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-bizkey" className="block text-[11px] font-medium text-[var(--text-muted)]">
              业务幂等键 (bizKey)
            </label>
            <input
              id="exec-filter-bizkey"
              type="text"
              value={draftBizKey}
              onChange={(e) => setDraftBizKey(e.target.value)}
              placeholder="ORD-202601"
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-group" className="block text-[11px] font-medium text-[var(--text-muted)]">
              工作组 (WorkerGroup)
            </label>
            <input
              id="exec-filter-group"
              type="text"
              value={draftWorkerGroup}
              onChange={(e) => setDraftWorkerGroup(e.target.value)}
              placeholder="default"
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-kind" className="block text-[11px] font-medium text-[var(--text-muted)]">
              执行形态 (executionKind)
            </label>
            <select
              id="exec-filter-kind"
              value={draftKind}
              onChange={(e) => {
                const nextKind = e.target.value as ExecutionKind | '';
                setDraftKind(nextKind);
                if (nextKind && CHILD_EXECUTION_KINDS.has(nextKind)) {
                  setDraftTopLevelOnly(false);
                }
              }}
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部形态</option>
              {EXECUTION_KIND_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-status" className="block text-[11px] font-medium text-[var(--text-muted)]">
              执行状态
            </label>
            <select
              id="exec-filter-status"
              value={draftStatus}
              onChange={(e) => setDraftStatus(e.target.value as JobExecutionStatus | '')}
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部状态</option>
              {STATUS_OPTIONS.map((st) => (
                <option key={st} value={st}>
                  {st}
                </option>
              ))}
            </select>
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-source" className="block text-[11px] font-medium text-[var(--text-muted)]">
              触发来源
            </label>
            <select
              id="exec-filter-source"
              value={draftSource}
              onChange={(e) => setDraftSource(e.target.value as TriggerSource | '')}
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部来源</option>
              {SOURCE_OPTIONS.map((src) => (
                <option key={src} value={src}>
                  {src}
                </option>
              ))}
            </select>
          </div>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3 border-t border-[var(--border-subtle)] pt-3">
          <div className="flex min-w-0 flex-1 flex-wrap items-center gap-3">
            <label
              htmlFor="exec-filter-top-level"
              className="inline-flex h-8 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-medium text-[var(--text-primary)] select-none"
            >
              <input
                id="exec-filter-top-level"
                type="checkbox"
                checked={draftTopLevelOnly}
                onChange={(e) => {
                  const checked = e.target.checked;
                  setDraftTopLevelOnly(checked);
                  const nextKind =
                    checked && draftKind && CHILD_EXECUTION_KINDS.has(draftKind) ? '' : draftKind;
                  if (nextKind !== draftKind) {
                    setDraftKind(nextKind);
                  }
                  setApplied((prev) => ({
                    ...prev,
                    executionKind: nextKind,
                    topLevelOnly: checked,
                    page: 1,
                  }));
                }}
                className="size-3.5 rounded accent-[var(--brand)]"
              />
              仅看主/父执行
            </label>
            <DateTimeRangePicker
              value={draftRange}
              onChange={(next) => setDraftRange(next)}
              onValidationChange={setRangeError}
              className="min-w-0 flex-1"
            />
          </div>
          <div className="flex items-center gap-2">
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() => void execQuery.refetch()}
              disabled={execQuery.isFetching}
            >
              <RefreshCw className={cn('size-3.5', execQuery.isFetching && 'animate-spin')} aria-hidden="true" />
              刷新
            </Button>
            <Button type="button" size="sm" variant="secondary" onClick={handleReset}>
              <RotateCcw className="size-3.5" aria-hidden="true" />
              重置
            </Button>
            <Button type="submit" size="sm" variant="primary">
              <Search className="size-3.5" aria-hidden="true" />
              检索
            </Button>
          </div>
        </div>
      </form>

      {execQuery.isError && (
        <div
          role="alert"
          className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300"
        >
          加载执行历史失败：{execQuery.error instanceof Error ? execQuery.error.message : '未知错误'}
        </div>
      )}

      {/* 精密执行历史表格（固定视口内部滚动 + 粘性表头） */}
      <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
        <div
          tabIndex={0}
          role="region"
          aria-label="执行历史列表"
          className="console-table-scroll min-h-0 flex-1 overflow-auto"
        >
          <table className="w-full border-separate border-spacing-0 text-left text-sm">
            <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold tracking-wider text-[var(--text-muted)]">
            {table.getHeaderGroups().map((hg) => (
              <tr key={hg.id}>
                {hg.headers.map((header) => (
                  <th
                    key={header.id}
                    scope="col"
                    className="border-b border-[var(--border-subtle)] px-2 py-3 whitespace-nowrap last:text-right"
                  >
                    {header.isPlaceholder
                      ? null
                      : flexRender(header.column.columnDef.header, header.getContext())}
                  </th>
                ))}
              </tr>
            ))}
          </thead>
          <tbody>
            {execQuery.isLoading ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                  正在加载执行历史...
                </td>
              </tr>
            ) : items.length === 0 ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                  未检索到匹配的 JobExecution 记录
                </td>
              </tr>
            ) : (
              table.getRowModel().rows.map((row) => (
                <tr
                  key={row.original.id}
                  onClick={() => {
                    if (row.original.id) {
                      setDrawerInitialTab('context');
                      setDrawerInitialAttempt('ALL');
                      setDrawerHighlightSeq(null);
                      setSelectedExecId(row.original.id);
                    }
                  }}
                  className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50"
                >
                  {row.getVisibleCells().map((cell) => (
                    <td
                      key={cell.id}
                      className="border-b border-[var(--border-subtle)] px-2 py-3 align-middle last:text-right"
                    >
                      {flexRender(cell.column.columnDef.cell, cell.getContext())}
                    </td>
                  ))}
                </tr>
              ))
            )}
            </tbody>
          </table>
        </div>
      </div>

      {/* 分页器（固定底栏，始终可见） */}
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 text-xs text-[var(--text-muted)]">
        <span className="font-mono-tabular">
          共 <strong className="font-semibold text-[var(--text-primary)]">{total}</strong> 条 · 第 {page} / {totalPages} 页
        </span>
        <div className="flex items-center gap-2">
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={page <= 1}
            onClick={() => setApplied((prev) => ({ ...prev, page: Math.max(1, (prev.page ?? 1) - 1) }))}
          >
            <ChevronLeft className="size-3.5" aria-hidden="true" />
            上一页
          </Button>
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={page >= totalPages}
            onClick={() => setApplied((prev) => ({ ...prev, page: (prev.page ?? 1) + 1 }))}
          >
            下一页
            <ChevronRight className="size-3.5" aria-hidden="true" />
          </Button>
        </div>
      </div>

      <ExecutionDetailDrawer
        executionId={selectedExecId}
        initialTab={drawerInitialTab}
        initialAttempt={drawerInitialAttempt}
        highlightSeq={drawerHighlightSeq}
        onOpenChange={(open) => {
          if (!open) handleCloseDrawer();
        }}
        onSelectExecution={(nextId, nextTab = 'context') => {
          setDrawerInitialTab(nextTab);
          setDrawerInitialAttempt('ALL');
          setDrawerHighlightSeq(null);
          setSelectedExecId(nextId);
          // 抽屉内切换至父实例/分片/续跑新实例时同步清理旧深链查询串，避免旧 seq/attempt 残留
          if (
            searchParams.has('executionId') ||
            searchParams.has('tab') ||
            searchParams.has('attempt') ||
            searchParams.has('seq')
          ) {
            const next = new URLSearchParams(searchParams);
            next.delete('executionId');
            next.delete('tab');
            next.delete('attempt');
            next.delete('seq');
            setSearchParams(next, { replace: true });
          }
        }}
      />
    </div>
  );
}
