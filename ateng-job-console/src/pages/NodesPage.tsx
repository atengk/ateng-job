/**
 * 集群 WorkerNode 健康状态、并发槽位负载与心跳观测页（现代云原生精密风）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useMemo, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import { Cpu, Database, Gauge, Globe, RefreshCw, Server, ServerOff } from 'lucide-react';
import { adminApi } from '../api/client';
import type { WorkerNodeResponse, WorkerNodeStatus, WorkerTransportMode } from '../api/types';
import { formatEpochMs, formatRelativeAge } from '../utils/format';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { cn } from '../components/ui/cn';

const columnHelper = createColumnHelper<WorkerNodeResponse>();

export function NodesPage() {
  const [workerGroup, setWorkerGroup] = useState('');
  const [statusFilter, setStatusFilter] = useState<WorkerNodeStatus | ''>('');
  const [transportFilter, setTransportFilter] = useState<WorkerTransportMode | ''>('');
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

  const rawItems = nodesQuery.data?.items ?? [];
  const items = useMemo(
    () =>
      transportFilter === ''
        ? rawItems
        : rawItems.filter((n) => (n.transportMode ?? 'DIRECT_JDBC') === transportFilter),
    [rawItems, transportFilter],
  );

  const transportCounts = useMemo(() => {
    let directJdbc = 0;
    let httpPull = 0;
    for (const node of rawItems) {
      if ((node.transportMode ?? 'DIRECT_JDBC') === 'HTTP_PULL') {
        httpPull++;
      } else {
        directJdbc++;
      }
    }
    return { directJdbc, httpPull };
  }, [rawItems]);

  const summary = useMemo(() => {
    let online = 0;
    let offline = 0;
    let capacity = 0;
    let active = 0;
    for (const node of items) {
      if (node.status === 'ONLINE') {
        online++;
        if ((node.roles ?? []).includes('WORKER')) {
          capacity += node.maxConcurrency ?? 0;
          active += node.activeCount ?? 0;
        }
      } else {
        offline++;
      }
    }
    const loadPct = capacity > 0 ? Math.min(100, Math.round((active / capacity) * 100)) : 0;
    return {
      online,
      offline,
      capacity,
      active,
      loadPct,
      directJdbc: transportCounts.directJdbc,
      httpPull: transportCounts.httpPull,
    };
  }, [items, transportCounts]);

  const columns = useMemo(
    () => [
      columnHelper.accessor('nodeId', {
        header: '节点 ID / 主机',
        cell: (info) => {
          const row = info.row.original;
          const isOnline = row.status === 'ONLINE';
          return (
            <div className="flex items-start gap-2.5 min-w-0">
              <span
                aria-hidden="true"
                className={cn(
                  'mt-1.5 size-2 shrink-0 rounded-full',
                  isOnline
                    ? 'bg-emerald-500 shadow-[0_0_8px_rgba(16,185,129,0.65)]'
                    : 'bg-rose-500/80',
                )}
              />
              <div className="min-w-0 max-w-[13rem]">
                <p
                  title={row.nodeId}
                  className="truncate font-mono-tabular text-xs font-semibold text-[var(--text-primary)]"
                >
                  {row.nodeId}
                </p>
                <p
                  title={`${row.hostName ?? '—'} · ${row.ipAddress ?? '—'}`}
                  className="truncate font-mono-tabular text-[11px] text-[var(--text-muted)]"
                >
                  {row.hostName ?? '—'} · {row.ipAddress ?? '—'}
                </p>
              </div>
            </div>
          );
        },
      }),
      columnHelper.accessor('workerGroup', {
        header: '工作组',
        cell: (info) => (
          <Badge tone="neutral" className="font-mono-tabular">
            {info.getValue() ?? 'default'}
          </Badge>
        ),
      }),
      columnHelper.accessor('transportMode', {
        header: '接入模式',
        cell: (info) => {
          const mode = info.getValue() ?? 'DIRECT_JDBC';
          if (mode === 'HTTP_PULL') {
            return (
              <div className="space-y-0.5 whitespace-nowrap" title="HTTP_PULL · 跨库长轮询">
                <Badge tone="info" className="font-mono-tabular">
                  <Globe className="size-3" aria-hidden="true" />
                  HTTP_PULL
                </Badge>
                <span className="visually-hidden"> · </span>
                <p className="text-[11px] text-[var(--text-muted)]">跨库长轮询</p>
              </div>
            );
          }
          return (
            <div className="space-y-0.5 whitespace-nowrap" title="DIRECT_JDBC · 嵌入式直连">
              <Badge tone="neutral" className="font-mono-tabular">
                <Database className="size-3" aria-hidden="true" />
                DIRECT_JDBC
              </Badge>
              <span className="visually-hidden"> · </span>
              <p className="text-[11px] text-[var(--text-muted)]">嵌入式直连</p>
            </div>
          );
        },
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
          return (
            <Badge tone={st === 'ONLINE' ? 'ok' : 'danger'}>
              <span
                className={cn(
                  'size-1.5 rounded-full',
                  st === 'ONLINE' ? 'bg-emerald-500 animate-pulse' : 'bg-rose-500',
                )}
                aria-hidden="true"
              />
              {st ?? 'UNKNOWN'}
            </Badge>
          );
        },
      }),
      columnHelper.display({
        id: 'load',
        header: '并发槽位负载',
        cell: (info) => {
          const row = info.row.original;
          const isWorker = (row.roles ?? []).includes('WORKER');
          if (!isWorker) {
            return (
              <span
                title="纯控制面节点（未启用 WORKER 角色），不参与执行槽位分配"
                className="font-mono-tabular text-xs text-[var(--text-muted)] whitespace-nowrap"
              >
                非执行节点 (0 / 0)
              </span>
            );
          }
          const active = row.activeCount ?? 0;
          const max = row.maxConcurrency ?? 0;
          const pct = max > 0 ? Math.min(100, Math.round((active / max) * 100)) : 0;
          const barTone =
            pct >= 85 ? 'bg-rose-500' : pct >= 60 ? 'bg-amber-500' : 'bg-[var(--brand)]';
          return (
            <div className="min-w-24 space-y-1.5">
              <div className="flex items-center justify-between font-mono-tabular text-[11px]">
                <span className="font-medium text-[var(--text-primary)]">
                  {active} / {max}
                </span>
                <span className="text-[var(--text-muted)]">{pct}%</span>
              </div>
              <div
                role="progressbar"
                aria-label={`节点 ${row.nodeId} 并发槽位占用率`}
                aria-valuenow={pct}
                aria-valuemin={0}
                aria-valuemax={100}
                className="h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-elevated)]"
              >
                <div
                  className={cn('h-full rounded-full transition-all duration-300', barTone)}
                  style={{ width: `${pct}%` }}
                />
              </div>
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
            <div className="flex max-w-44 flex-wrap gap-1">
              {handlers.slice(0, 3).map((name) => (
                <Badge
                  key={name}
                  tone="neutral"
                  className="max-w-40 truncate font-mono-tabular text-[10px]"
                >
                  {name}
                </Badge>
              ))}
              {handlers.length > 3 && (
                <Badge tone="info" className="font-mono-tabular text-[10px]">
                  +{handlers.length - 3}
                </Badge>
              )}
            </div>
          );
        },
      }),
      columnHelper.accessor('lastHeartbeatAt', {
        header: '心跳 / 启动',
        cell: (info) => {
          const ts = info.getValue();
          const startedAt = info.row.original.startedAt;
          return (
            <div className="whitespace-nowrap font-mono-tabular">
              <p className="text-xs font-medium text-[var(--text-primary)]">{formatRelativeAge(ts)}</p>
              <p className="text-[11px] text-[var(--text-muted)]" title={`最近心跳：${formatEpochMs(ts)}`}>
                启于 {formatEpochMs(startedAt)}
              </p>
            </div>
          );
        },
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
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 顶部集群健康摘要卡片 */}
      <div className="grid shrink-0 grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <SummaryCard
          label="在线节点"
          value={summary.online}
          tone="ok"
          icon={<Server className="size-4" aria-hidden="true" />}
        />
        <SummaryCard
          label="离线节点"
          value={summary.offline}
          tone={summary.offline > 0 ? 'danger' : 'neutral'}
          icon={<ServerOff className="size-4" aria-hidden="true" />}
        />
        <SummaryCard
          label="在线活跃 / 总槽位"
          value={`${summary.active} / ${summary.capacity}`}
          icon={<Cpu className="size-4" aria-hidden="true" />}
        />
        <div className="console-card flex flex-col justify-between rounded-2xl p-4">
          <div className="flex items-start justify-between gap-2">
            <p className="text-xs font-medium text-[var(--text-secondary)]">集群整体负载率</p>
            <div className="flex size-8 items-center justify-center rounded-xl bg-[var(--brand-soft)] text-[var(--brand)]">
              <Gauge className="size-4" aria-hidden="true" />
            </div>
          </div>
          <p className="mt-2 font-mono-tabular text-[26px] font-bold leading-8 text-[var(--text-primary)]">
            {summary.loadPct}%
          </p>
          <div
            role="progressbar"
            aria-label="集群整体负载率"
            aria-valuenow={summary.loadPct}
            aria-valuemin={0}
            aria-valuemax={100}
            className="mt-3 h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-elevated)]"
          >
            <div
              className={cn(
                'h-full rounded-full transition-all duration-300',
                summary.loadPct >= 85
                  ? 'bg-rose-500'
                  : summary.loadPct >= 60
                    ? 'bg-amber-500'
                    : 'bg-[var(--brand)]',
              )}
              style={{ width: `${summary.loadPct}%` }}
            />
          </div>
        </div>
      </div>

      {/* 筛选与刷新条 */}
      <div className="console-card flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <div className="flex flex-wrap items-center gap-3">
          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-group" className="text-xs text-[var(--text-muted)]">
              工作组
            </label>
            <input
              id="node-filter-group"
              type="text"
              value={workerGroup}
              onChange={(e) => setWorkerGroup(e.target.value)}
              placeholder="全部工作组"
              className="console-field-input h-8 w-36 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-status" className="text-xs text-[var(--text-muted)]">
              状态
            </label>
            <select
              id="node-filter-status"
              value={statusFilter}
              onChange={(e) => setStatusFilter(e.target.value as WorkerNodeStatus | '')}
              className="console-field-input h-8 min-w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部</option>
              <option value="ONLINE">ONLINE（在线）</option>
              <option value="OFFLINE">OFFLINE（离线）</option>
            </select>
          </div>

          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-transport" className="text-xs text-[var(--text-muted)]">
              接入模式
            </label>
            <select
              id="node-filter-transport"
              value={transportFilter}
              onChange={(e) => setTransportFilter(e.target.value as WorkerTransportMode | '')}
              className="console-field-input h-8 min-w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部模式（直连 {summary.directJdbc} / 远程 {summary.httpPull}）</option>
              <option value="DIRECT_JDBC">DIRECT_JDBC（嵌入式直连）</option>
              <option value="HTTP_PULL">HTTP_PULL（跨库长轮询）</option>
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
            <RefreshCw
              className={cn('size-3.5', nodesQuery.isFetching && 'animate-spin')}
              aria-hidden="true"
            />
            刷新
          </Button>
        </div>
      </div>

      {nodesQuery.isError && (
        <div
          role="alert"
          className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300"
        >
          加载节点列表失败：{nodesQuery.error instanceof Error ? nodesQuery.error.message : '未知错误'}
        </div>
      )}

      <div className="console-card flex min-h-[240px] flex-1 flex-col overflow-hidden rounded-2xl">
        <div
          tabIndex={0}
          role="region"
          aria-label="集群节点列表"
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
                    className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap"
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
                <td colSpan={columns.length} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                  正在加载集群节点...
                </td>
              </tr>
            ) : items.length === 0 ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                  暂无匹配的 WorkerNode 记录
                </td>
              </tr>
            ) : (
              table.getRowModel().rows.map((row) => (
                <tr key={row.original.nodeId} className="transition-colors hover:bg-[var(--surface-hover)]/45">
                  {row.getVisibleCells().map((cell) => (
                    <td
                      key={cell.id}
                      className="border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle"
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
    </div>
  );
}

function SummaryCard({
  label,
  value,
  tone,
  icon,
}: {
  label: string;
  value: string | number;
  tone?: 'ok' | 'danger' | 'neutral';
  icon: ReactNode;
}) {
  const valueClass =
    tone === 'ok'
      ? 'text-emerald-600 dark:text-emerald-400'
      : tone === 'danger'
        ? 'text-rose-600 dark:text-rose-400'
        : 'text-[var(--text-primary)]';
  const iconClass =
    tone === 'ok'
      ? 'bg-emerald-500/12 text-emerald-600 dark:text-emerald-400'
      : tone === 'danger'
        ? 'bg-rose-500/12 text-rose-600 dark:text-rose-400'
        : 'bg-[var(--surface-elevated)] text-[var(--text-secondary)]';
  return (
    <div className="console-card flex flex-col justify-between rounded-2xl p-4">
      <div className="flex items-start justify-between gap-2">
        <p className="text-xs font-medium text-[var(--text-secondary)]">{label}</p>
        <div className={cn('flex size-8 items-center justify-center rounded-xl', iconClass)}>{icon}</div>
      </div>
      <p className={cn('mt-2.5 font-mono-tabular text-[26px] font-bold leading-8', valueClass)}>{value}</p>
    </div>
  );
}
