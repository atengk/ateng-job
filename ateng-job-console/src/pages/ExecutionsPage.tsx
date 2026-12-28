/**
 * JobExecution 多维检索与排障列表页（支持精确到秒时间窗与右侧详情/实时日志抽屉）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import { ChevronLeft, ChevronRight, Eye, RefreshCw, RotateCcw, Search } from 'lucide-react';
import { adminApi, type ExecutionListParams } from '../api/client';
import type {
  JobExecutionResponse,
  JobExecutionStatus,
  TriggerSource,
} from '../api/types';
import { formatEpochMs, formatExecutionDuration } from '../utils/format';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import {
  DateTimeRangePicker,
  type DateTimeRangeValue,
} from '../components/ui/DateTimeRangePicker';
import {
  EXECUTION_STATUS_META,
  ExecutionDetailDrawer,
} from '../components/executions/ExecutionDetailDrawer';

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

export function ExecutionsPage() {
  const [draftDefKey, setDraftDefKey] = useState('');
  const [draftBizKey, setDraftBizKey] = useState('');
  const [draftWorkerGroup, setDraftWorkerGroup] = useState('');
  const [draftStatus, setDraftStatus] = useState<JobExecutionStatus | ''>('');
  const [draftSource, setDraftSource] = useState<TriggerSource | ''>('');
  const [draftRange, setDraftRange] = useState<DateTimeRangeValue>({});

  const [rangeError, setRangeError] = useState<string | null>(null);
  const [applied, setApplied] = useState<ExecutionListParams>({ page: 1, size: 20 });
  const [selectedExecId, setSelectedExecId] = useState<string | null>(null);

  const execQuery = useQuery({
    queryKey: ['executions', applied],
    queryFn: () => adminApi.listExecutions(applied),
  });

  const columns = useMemo(
    () => [
      columnHelper.accessor('id', {
        header: '执行 ID',
        cell: (info) => (
          <span className="font-mono-tabular text-xs text-[var(--text-primary)]">
            {info.getValue()}
          </span>
        ),
      }),
      columnHelper.accessor('definitionKey', {
        header: '定义键 / 工作组',
        cell: (info) => {
          const row = info.row.original;
          return (
            <div className="min-w-0">
              <p className="font-mono-tabular text-xs font-medium text-[var(--text-primary)]">
                {row.definitionKey}
              </p>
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
          return (
            <Badge tone={meta.tone}>
              {status === 'RUNNING' && (
                <span className="size-1.5 rounded-full bg-current animate-pulse" aria-hidden="true" />
              )}
              {status}
            </Badge>
          );
        },
      }),
      columnHelper.accessor('bizKey', {
        header: 'bizKey',
        cell: (info) => (
          <span className="font-mono-tabular text-xs text-[var(--text-secondary)]">
            {info.getValue() || '—'}
          </span>
        ),
      }),
      columnHelper.accessor('attempt', {
        header: 'Attempt',
        cell: (info) => (
          <span className="font-mono-tabular text-xs text-[var(--text-secondary)]">
            #{info.getValue() ?? 1}
          </span>
        ),
      }),
      columnHelper.accessor('triggerSource', {
        header: '来源',
        cell: (info) => (
          <span className="text-xs text-[var(--text-secondary)]">{info.getValue() ?? '—'}</span>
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
            <span className="whitespace-nowrap font-mono-tabular text-xs text-[var(--text-secondary)]">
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
                if (row.id) setSelectedExecId(row.id);
              }}
            >
              <Eye className="size-3.5" aria-hidden="true" />
              详情
            </Button>
          );
        },
      }),
    ],
    [],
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
    setDraftRange({});
    setRangeError(null);
    setApplied({ page: 1, size });
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-xs text-[var(--text-secondary)]">
          点击任意执行行展开右侧上下文详情抽屉、Attempt 分段轨迹与 50,000 行原生 SSE 实时日志。
        </p>
        <Button
          type="button"
          size="sm"
          variant="secondary"
          onClick={() => void execQuery.refetch()}
          disabled={execQuery.isFetching}
        >
          <RefreshCw className="size-3.5" aria-hidden="true" />
          刷新
        </Button>
      </div>

      {/* 多维筛选表单 */}
      <form
        onSubmit={handleSearch}
        className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4"
      >
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-5">
          <div className="space-y-1">
            <label htmlFor="exec-filter-def" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              定义键 (definitionKey)
            </label>
            <input
              id="exec-filter-def"
              type="text"
              value={draftDefKey}
              onChange={(e) => setDraftDefKey(e.target.value)}
              placeholder="order-dispatch"
              className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-bizkey" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              业务幂等键 (bizKey)
            </label>
            <input
              id="exec-filter-bizkey"
              type="text"
              value={draftBizKey}
              onChange={(e) => setDraftBizKey(e.target.value)}
              placeholder="ORD-202601"
              className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-group" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              工作组 (WorkerGroup)
            </label>
            <input
              id="exec-filter-group"
              type="text"
              value={draftWorkerGroup}
              onChange={(e) => setDraftWorkerGroup(e.target.value)}
              placeholder="default"
              className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-status" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              执行状态
            </label>
            <select
              id="exec-filter-status"
              value={draftStatus}
              onChange={(e) => setDraftStatus(e.target.value as JobExecutionStatus | '')}
              className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs text-[var(--text-primary)]"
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
            <label htmlFor="exec-filter-source" className="block text-[11px] font-medium text-[var(--text-secondary)]">
              触发来源
            </label>
            <select
              id="exec-filter-source"
              value={draftSource}
              onChange={(e) => setDraftSource(e.target.value as TriggerSource | '')}
              className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs text-[var(--text-primary)]"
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

        <div className="flex flex-wrap items-end justify-between gap-3">
          <DateTimeRangePicker
            value={draftRange}
            onChange={(next) => setDraftRange(next)}
            onValidationChange={setRangeError}
            className="flex-1"
          />
          <div className="flex items-center gap-2">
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
          className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300"
        >
          加载执行历史失败：{execQuery.error instanceof Error ? execQuery.error.message : '未知错误'}
        </div>
      )}

      <div
        tabIndex={0}
        role="region"
        aria-label="执行历史列表"
        className="overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]"
      >
        <table className="w-full border-separate border-spacing-0 text-left text-sm">
          <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-xs font-medium text-[var(--text-secondary)]">
            {table.getHeaderGroups().map((hg) => (
              <tr key={hg.id}>
                {hg.headers.map((header) => (
                  <th
                    key={header.id}
                    scope="col"
                    className="border-b border-[var(--border-subtle)] px-4 py-3 whitespace-nowrap"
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
                <td colSpan={columns.length} className="px-4 py-12 text-center text-sm text-[var(--text-secondary)]">
                  正在加载执行历史...
                </td>
              </tr>
            ) : items.length === 0 ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-12 text-center text-sm text-[var(--text-muted)]">
                  未检索到匹配的 JobExecution 记录
                </td>
              </tr>
            ) : (
              table.getRowModel().rows.map((row) => (
                <tr
                  key={row.original.id}
                  onClick={() => row.original.id && setSelectedExecId(row.original.id)}
                  className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50"
                >
                  {row.getVisibleCells().map((cell) => (
                    <td
                      key={cell.id}
                      className="border-b border-[var(--border-subtle)] px-4 py-3 align-middle"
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

      {/* 分页器 */}
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-[var(--text-secondary)]">
        <span className="font-mono-tabular">
          共 {total} 条 · 第 {page} / {totalPages} 页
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
        onOpenChange={(open) => {
          if (!open) setSelectedExecId(null);
        }}
        onSelectExecution={(nextId) => setSelectedExecId(nextId)}
      />
    </div>
  );
}
