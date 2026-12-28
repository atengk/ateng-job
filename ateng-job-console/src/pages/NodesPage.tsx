/**
 * 集群 WorkerNode 健康状态、并发槽位负载与心跳观测页。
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
import { RefreshCw } from 'lucide-react';
import { adminApi } from '../api/client';
import type { WorkerNodeResponse, WorkerNodeStatus } from '../api/types';
import { formatEpochMs, formatRelativeAge } from '../utils/format';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';

const columnHelper = createColumnHelper<WorkerNodeResponse>();

export function NodesPage() {
  const [workerGroup, setWorkerGroup] = useState('');
  const [statusFilter, setStatusFilter] = useState<WorkerNodeStatus | ''>('');
  const [autoRefresh, setAutoRefresh] = useState(true);

  const nodesQuery = useQuery({
    queryKey: ['nodes', workerGroup.trim(), statusFilter],
    queryFn: () =>
      adminApi.listNodes({
        workerGroup: workerGroup.trim() || undefined,
        status: statusFilter,
        page: 1,
        size: 100,
      }),
    refetchInterval: autoRefresh ? 10_000 : false,
  });

  const items = nodesQuery.data?.items ?? [];

  const summary = useMemo(() => {
    let online = 0;
    let offline = 0;
    let capacity = 0;
    let active = 0;
    for (const node of items) {
      if (node.status === 'ONLINE') {
        online++;
        capacity += node.maxConcurrency ?? 0;
        active += node.activeCount ?? 0;
      } else {
        offline++;
      }
    }
    const loadPct = capacity > 0 ? Math.min(100, Math.round((active / capacity) * 100)) : 0;
    return { online, offline, capacity, active, loadPct };
  }, [items]);

  const columns = useMemo(
    () => [
      columnHelper.accessor('nodeId', {
        header: '节点 ID / 主机',
        cell: (info) => {
          const row = info.row.original;
          return (
            <div className="min-w-0">
              <p className="font-mono-tabular text-xs font-medium text-[var(--text-primary)]">
                {row.nodeId}
              </p>
              <p className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                {row.hostName ?? '—'} · {row.ipAddress ?? '—'}
              </p>
            </div>
          );
        },
      }),
      columnHelper.accessor('workerGroup', {
        header: '工作组',
        cell: (info) => (
          <span className="font-mono-tabular text-xs text-[var(--text-primary)]">
            {info.getValue() ?? 'default'}
          </span>
        ),
      }),
      columnHelper.accessor('roles', {
        header: '角色',
        cell: (info) => {
          const roles = info.getValue() ?? [];
          return (
            <div className="flex flex-wrap gap-1">
              {roles.map((role) => (
                <Badge key={role} tone={role === 'WORKER' ? 'ok' : role === 'SCHEDULER' ? 'info' : 'neutral'}>
                  {role}
                </Badge>
              ))}
            </div>
          );
        },
      }),
      columnHelper.accessor('status', {
        header: '状态',
        cell: (info) => {
          const st = info.getValue();
          return <Badge tone={st === 'ONLINE' ? 'ok' : 'danger'}>{st ?? 'UNKNOWN'}</Badge>;
        },
      }),
      columnHelper.display({
        id: 'load',
        header: '并发槽位负载',
        cell: (info) => {
          const row = info.row.original;
          const active = row.activeCount ?? 0;
          const max = row.maxConcurrency ?? 0;
          const pct = max > 0 ? Math.min(100, Math.round((active / max) * 100)) : 0;
          return (
            <div className="min-w-32 space-y-1">
              <div className="flex items-center justify-between font-mono-tabular text-[11px]">
                <span className="text-[var(--text-primary)]">
                  {active} / {max}
                </span>
                <span className="text-[var(--text-muted)]">{pct}%</span>
              </div>
              <progress
                aria-label={`节点 ${row.nodeId} 并发槽位占用率`}
                value={pct}
                max={100}
                className="h-1.5 w-full overflow-hidden rounded-full accent-[var(--brand)]"
              />
            </div>
          );
        },
      }),
      columnHelper.accessor('registeredHandlers', {
        header: '已注册 JobHandler',
        cell: (info) => {
          const handlers = info.getValue() ?? [];
          if (handlers.length === 0) {
            return <span className="text-xs text-[var(--text-muted)]">无</span>;
          }
          return (
            <div className="flex max-w-64 flex-wrap gap-1">
              {handlers.slice(0, 4).map((name) => (
                <Badge key={name} tone="neutral" className="font-mono-tabular text-[10px]">
                  {name}
                </Badge>
              ))}
              {handlers.length > 4 && (
                <Badge tone="neutral" className="text-[10px]">
                  +{handlers.length - 4}
                </Badge>
              )}
            </div>
          );
        },
      }),
      columnHelper.accessor('lastHeartbeatAt', {
        header: '最后心跳',
        cell: (info) => {
          const ts = info.getValue();
          return (
            <div className="whitespace-nowrap font-mono-tabular">
              <p className="text-xs text-[var(--text-primary)]">{formatRelativeAge(ts)}</p>
              <p className="text-[11px] text-[var(--text-muted)]">{formatEpochMs(ts)}</p>
            </div>
          );
        },
      }),
      columnHelper.accessor('startedAt', {
        header: '启动时间',
        cell: (info) => (
          <span className="whitespace-nowrap font-mono-tabular text-xs text-[var(--text-secondary)]">
            {formatEpochMs(info.getValue())}
          </span>
        ),
      }),
    ],
    [],
  );

  const table = useReactTable({
    data: items,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  return (
    <div className="space-y-4">
      {/* 汇总 KPI 卡片 */}
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <SummaryCard label="在线节点" value={summary.online} tone="ok" />
        <SummaryCard label="离线节点" value={summary.offline} tone={summary.offline > 0 ? 'danger' : 'neutral'} />
        <SummaryCard label="在线活跃 / 总槽位" value={`${summary.active} / ${summary.capacity}`} />
        <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4">
          <p className="text-xs text-[var(--text-secondary)]">集群整体负载率</p>
          <p className="mt-1.5 font-mono-tabular text-2xl font-semibold text-[var(--text-primary)]">
            {summary.loadPct}%
          </p>
          <progress
            aria-label="集群整体负载率"
            value={summary.loadPct}
            max={100}
            className="mt-2 h-1.5 w-full overflow-hidden rounded-full accent-[var(--brand)]"
          />
        </div>
      </div>

      {/* 筛选与刷新条 */}
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
        <div className="flex flex-wrap items-center gap-3">
          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-group" className="text-xs text-[var(--text-secondary)]">
              工作组
            </label>
            <input
              id="node-filter-group"
              type="text"
              value={workerGroup}
              onChange={(e) => setWorkerGroup(e.target.value)}
              placeholder="全部工作组"
              className="h-8 w-36 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-status" className="text-xs text-[var(--text-secondary)]">
              状态
            </label>
            <select
              id="node-filter-status"
              value={statusFilter}
              onChange={(e) => setStatusFilter(e.target.value as WorkerNodeStatus | '')}
              className="h-8 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部</option>
              <option value="ONLINE">ONLINE（在线）</option>
              <option value="OFFLINE">OFFLINE（离线）</option>
            </select>
          </div>
        </div>

        <div className="flex items-center gap-3">
          <label className="inline-flex items-center gap-1.5 text-xs text-[var(--text-secondary)] cursor-pointer">
            <input
              type="checkbox"
              checked={autoRefresh}
              onChange={(e) => setAutoRefresh(e.target.checked)}
              className="size-3.5 accent-[var(--brand)]"
            />
            10s 自动刷新
          </label>
          <Button
            type="button"
            size="sm"
            variant="secondary"
            onClick={() => void nodesQuery.refetch()}
            disabled={nodesQuery.isFetching}
          >
            <RefreshCw className="size-3.5" aria-hidden="true" />
            刷新
          </Button>
        </div>
      </div>

      {nodesQuery.isError && (
        <div
          role="alert"
          className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300"
        >
          加载节点列表失败：{nodesQuery.error instanceof Error ? nodesQuery.error.message : '未知错误'}
        </div>
      )}

      <div
        tabIndex={0}
        role="region"
        aria-label="集群节点列表"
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
            {nodesQuery.isLoading ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-12 text-center text-sm text-[var(--text-secondary)]">
                  正在加载集群节点...
                </td>
              </tr>
            ) : items.length === 0 ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-12 text-center text-sm text-[var(--text-muted)]">
                  暂无匹配的 WorkerNode 记录
                </td>
              </tr>
            ) : (
              table.getRowModel().rows.map((row) => (
                <tr key={row.original.nodeId} className="hover:bg-[var(--surface-hover)]/45">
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
    </div>
  );
}

function SummaryCard({
  label,
  value,
  tone,
}: {
  label: string;
  value: string | number;
  tone?: 'ok' | 'danger' | 'neutral';
}) {
  const valueClass =
    tone === 'ok'
      ? 'text-emerald-700 dark:text-emerald-300'
      : tone === 'danger'
        ? 'text-rose-700 dark:text-rose-300'
        : 'text-[var(--text-primary)]';
  return (
    <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4">
      <p className="text-xs text-[var(--text-secondary)]">{label}</p>
      <p className={`mt-1.5 font-mono-tabular text-2xl font-semibold ${valueClass}`}>{value}</p>
    </div>
  );
}
