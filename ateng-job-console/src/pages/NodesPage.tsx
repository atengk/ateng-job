/**
 * 集群 WorkerNode 健康状态、并发槽位负载、详情排障与离线节点清理主页面。
 *
 * <p>默认聚焦在线节点视图并提供一键切换全部 / 离线胶囊；摘要卡片数据由全局指标接口驱动，
 * 不随状态筛选失真；支持点击任意行或 +N 处理器徽章展开节点详情抽屉，以及单条/批量清理离线节点。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useSearchParams } from 'react-router';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import {
  Check,
  Copy,
  Cpu,
  Database,
  Eye,
  Gauge,
  Globe,
  RefreshCw,
  Server,
  ServerOff,
  Trash2,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../api/client';
import {
  JOB_PERMISSIONS,
  type WorkerNodeResponse,
  type WorkerNodeStatus,
  type WorkerTransportMode,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { useDebouncedValue } from '../hooks/useDebouncedValue';
import { formatEpochMs, formatRelativeAge } from '../utils/format';
import { useServerNowTick } from '../utils/serverClock';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { Dialog } from '../components/ui/Dialog';
import { PaginationBar } from '../components/ui/PaginationBar';
import {
  QueryErrorBanner,
  TableEmptyState,
  TableFetchingBar,
  TableSkeletonRows,
} from '../components/ui/TableStates';
import { cn } from '../components/ui/cn';
import {
  NodeDetailDrawer,
  formatOfflineReasonLabel,
  type NodeDetailTab,
} from '../components/nodes/NodeDetailDrawer';
import { ExecutionDetailDrawer } from '../components/executions/ExecutionDetailDrawer';

const columnHelper = createColumnHelper<WorkerNodeResponse>();

function parsePositiveInt(raw: string | null, fallback: number): number {
  if (!raw) return fallback;
  const n = Number(raw);
  return Number.isInteger(n) && n > 0 ? n : fallback;
}

export function NodesPage() {
  const queryClient = useQueryClient();
  const { hasPermission, notify, globalWorkerGroup, tenantChangeSeq } = useConsole();
  const [searchParams, setSearchParams] = useSearchParams();
  const liveNowMs = useServerNowTick(5000);

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);

  const [workerGroup, setWorkerGroup] = useState(
    () => searchParams.get('workerGroup') ?? globalWorkerGroup,
  );
  // 若 URL 未显式传 status，默认聚焦 ONLINE 节点以保持列表清爽；切换「全部 / 离线」仅需一次点击
  const [statusFilter, setStatusFilter] = useState<WorkerNodeStatus | ''>(() => {
    if (searchParams.has('status')) {
      const raw = searchParams.get('status');
      return raw === 'ONLINE' || raw === 'OFFLINE' ? raw : '';
    }
    return 'ONLINE';
  });
  const [transportFilter, setTransportFilter] = useState<WorkerTransportMode | ''>(
    () => (searchParams.get('transport') as WorkerTransportMode) || '',
  );
  const [page, setPage] = useState(() => parsePositiveInt(searchParams.get('page'), 1));
  const [size, setSize] = useState(() => parsePositiveInt(searchParams.get('size'), 20));
  const [autoRefresh, setAutoRefresh] = useState(true);

  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(() => searchParams.get('nodeId'));
  const [selectedNodeInitial, setSelectedNodeInitial] = useState<WorkerNodeResponse | null>(null);
  const [detailInitialTab, setDetailInitialTab] = useState<NodeDetailTab>('handlers');

  const [inlineExecId, setInlineExecId] = useState<string | null>(null);
  const [inlineExecTab, setInlineExecTab] = useState<'context' | 'logs'>('context');
  const [returnToNodeId, setReturnToNodeId] = useState<string | null>(null);

  const [cleanupDialogOpen, setCleanupDialogOpen] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<WorkerNodeResponse | null>(null);
  const [copiedNodeId, setCopiedNodeId] = useState<string | null>(null);

  const debouncedWorkerGroup = useDebouncedValue(workerGroup, 280);

  // 响应顶栏全局工作组切换
  const prevGlobalGroupRef = useRef(globalWorkerGroup);
  useEffect(() => {
    if (prevGlobalGroupRef.current !== globalWorkerGroup) {
      prevGlobalGroupRef.current = globalWorkerGroup;
      setWorkerGroup(globalWorkerGroup);
      setPage(1);
    }
  }, [globalWorkerGroup]);

  // 租户切换时复位抽屉与分页
  const prevTenantSeqRef = useRef(tenantChangeSeq);
  useEffect(() => {
    if (prevTenantSeqRef.current !== tenantChangeSeq) {
      prevTenantSeqRef.current = tenantChangeSeq;
      setSelectedNodeId(null);
      setSelectedNodeInitial(null);
      setInlineExecId(null);
      setReturnToNodeId(null);
      setCleanupDialogOpen(false);
      setDeleteTarget(null);
      setPage(1);
    }
  }, [tenantChangeSeq]);

  // 响应外部深链跳入与浏览器前进/后退（仅处理非本组件自写的 URL 变更，避免关闭抽屉时被旧 URL 回弹重开）
  const urlSearchStr = searchParams.toString();
  const lastWrittenSearchRef = useRef<string | null>(urlSearchStr);
  useEffect(() => {
    if (lastWrittenSearchRef.current === urlSearchStr) {
      return;
    }
    lastWrittenSearchRef.current = urlSearchStr;
    const urlNodeId = searchParams.get('nodeId');
    setSelectedNodeId(urlNodeId || null);
    if (searchParams.has('status')) {
      const raw = searchParams.get('status');
      setStatusFilter(raw === 'ONLINE' || raw === 'OFFLINE' ? raw : '');
    } else {
      setStatusFilter('ONLINE');
    }
    const urlGroup = searchParams.get('workerGroup');
    if (urlGroup !== null) {
      setWorkerGroup(urlGroup);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [urlSearchStr]);

  // 双向同步关键筛选与 ?nodeId 至 URL（默认聚焦 ONLINE 不污染干净的 /nodes 路径，显式切换全部/离线再写入 status）
  useEffect(() => {
    const next = new URLSearchParams();
    if (debouncedWorkerGroup.trim()) next.set('workerGroup', debouncedWorkerGroup.trim());
    if (statusFilter !== 'ONLINE') next.set('status', statusFilter);
    if (transportFilter) next.set('transport', transportFilter);
    if (page > 1) next.set('page', String(page));
    if (size !== 20) next.set('size', String(size));
    if (selectedNodeId) next.set('nodeId', selectedNodeId);
    const nextStr = next.toString();
    if (nextStr !== urlSearchStr) {
      lastWrittenSearchRef.current = nextStr;
      setSearchParams(next, { replace: true });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [debouncedWorkerGroup, statusFilter, transportFilter, page, size, selectedNodeId]);

  // 真实集群/工作组汇总指标（不随 ONLINE/OFFLINE 状态筛选失真）
  const clusterSummaryQuery = useQuery({
    queryKey: ['nodes-cluster-summary', debouncedWorkerGroup.trim()],
    queryFn: () =>
      adminApi.getOverviewMetrics({
        workerGroup: debouncedWorkerGroup.trim() || undefined,
        buckets: 1,
      }),
    refetchInterval: autoRefresh ? 10_000 : false,
  });

  const nodesQuery = useQuery({
    queryKey: ['nodes', debouncedWorkerGroup.trim(), statusFilter, page, size],
    queryFn: () =>
      adminApi.listNodes({
        workerGroup: debouncedWorkerGroup.trim() || undefined,
        status: statusFilter,
        page,
        size,
      }),
    placeholderData: keepPreviousData,
    refetchInterval: autoRefresh ? 10_000 : false,
  });

  const deleteNodeMutation = useMutation({
    mutationFn: (nodeId: string) => adminApi.deleteOfflineNode(nodeId),
    onSuccess: (_res, nodeId) => {
      void queryClient.invalidateQueries({ queryKey: ['nodes'] });
      void queryClient.invalidateQueries({ queryKey: ['nodes-cluster-summary'] });
      void queryClient.invalidateQueries({ queryKey: ['overview-metrics'] });
      setDeleteTarget(null);
      notify('success', `已删除离线节点 ${nodeId}`);
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '删除离线节点失败');
    },
  });

  const cleanupOfflineMutation = useMutation({
    mutationFn: (group?: string) => adminApi.cleanupOfflineNodes(group),
    onSuccess: (res) => {
      void queryClient.invalidateQueries({ queryKey: ['nodes'] });
      void queryClient.invalidateQueries({ queryKey: ['nodes-cluster-summary'] });
      void queryClient.invalidateQueries({ queryKey: ['overview-metrics'] });
      setCleanupDialogOpen(false);
      notify('success', `已清理 ${res.deletedCount ?? 0} 条离线节点记录`);
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '批量清理离线节点失败');
    },
  });

  const rawItems = nodesQuery.data?.items ?? [];
  const total = nodesQuery.data?.total ?? 0;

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
    const m = clusterSummaryQuery.data;
    if (m) {
      const online = m.onlineNodes ?? 0;
      const offline = m.offlineNodes ?? 0;
      const capacity = m.totalNodeCapacity ?? 0;
      const active = m.totalNodeActiveCount ?? 0;
      const loadPct = capacity > 0 ? Math.min(100, Math.round((active / capacity) * 100)) : 0;
      return {
        online,
        offline,
        all: online + offline,
        capacity,
        active,
        loadPct,
      };
    }
    // 首帧摘要尚未返回时，用当前列表估算兜底
    let online = 0;
    let offline = 0;
    let capacity = 0;
    let active = 0;
    for (const node of rawItems) {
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
    return { online, offline, all: online + offline, capacity, active, loadPct };
  }, [clusterSummaryQuery.data, rawItems]);

  const openNodeDetail = (node: WorkerNodeResponse, tab: NodeDetailTab = 'handlers') => {
    if (!node.nodeId) return;
    setSelectedNodeInitial(node);
    setDetailInitialTab(tab);
    setSelectedNodeId(node.nodeId);
  };

  const handleCopyNodeId = async (event: React.MouseEvent, id: string) => {
    event.stopPropagation();
    if (!navigator.clipboard?.writeText) return;
    try {
      await navigator.clipboard.writeText(id);
      setCopiedNodeId(id);
      window.setTimeout(() => setCopiedNodeId((prev) => (prev === id ? null : prev)), 1400);
    } catch {
      // 忽略剪贴板受限环境
    }
  };

  const columns = useMemo(
    () => [
      columnHelper.accessor('nodeId', {
        header: '节点 ID / 主机',
        cell: (info) => {
          const row = info.row.original;
          const isOnline = row.status === 'ONLINE';
          const id = row.nodeId ?? '';
          const copied = copiedNodeId === id && id.length > 0;
          return (
            <div className="flex min-w-0 items-start gap-2.5">
              <span
                aria-hidden="true"
                className={cn(
                  'mt-1.5 size-2 shrink-0 rounded-full',
                  isOnline
                    ? 'bg-emerald-500 shadow-[0_0_8px_rgba(16,185,129,0.65)]'
                    : 'bg-rose-500/80',
                )}
              />
              <div className="min-w-0 max-w-[16rem]">
                <div className="flex items-center gap-1">
                  <button
                    type="button"
                    title={`点击查看 ${id} 详细信息`}
                    onClick={(e) => {
                      e.stopPropagation();
                      openNodeDetail(row, 'handlers');
                    }}
                    className="truncate text-left font-mono-tabular text-xs font-semibold text-[var(--text-primary)] hover:text-[var(--brand)] hover:underline cursor-pointer"
                  >
                    {id}
                  </button>
                  {id && (
                    <button
                      type="button"
                      aria-label={`复制节点 ID ${id}`}
                      title="复制完整 nodeId"
                      onClick={(e) => void handleCopyNodeId(e, id)}
                      className="shrink-0 rounded p-0.5 text-[var(--text-muted)] opacity-60 transition-opacity hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] hover:opacity-100 cursor-pointer"
                    >
                      {copied ? (
                        <Check className="size-3 text-emerald-500" aria-hidden="true" />
                      ) : (
                        <Copy className="size-3" aria-hidden="true" />
                      )}
                    </button>
                  )}
                </div>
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
          const row = info.row.original;
          const st = info.getValue();
          const reasonLabel = st === 'OFFLINE' ? formatOfflineReasonLabel(row.offlineReason) : null;
          return (
            <div className="space-y-1 whitespace-nowrap">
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
              {reasonLabel && (
                <p className="text-[10px] text-[var(--text-muted)]">{reasonLabel}</p>
              )}
            </div>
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
                className="whitespace-nowrap font-mono-tabular text-xs text-[var(--text-muted)]"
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
          const row = info.row.original;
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
                <button
                  type="button"
                  onClick={(e) => {
                    e.stopPropagation();
                    openNodeDetail(row, 'handlers');
                  }}
                  title={`点击查看全部 ${handlers.length} 个已注册 JobHandler`}
                  className="rounded-md border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-1.5 py-0.5 font-mono-tabular text-[10px] font-semibold text-[var(--brand)] hover:bg-[var(--brand)]/20 cursor-pointer"
                >
                  +{handlers.length - 3}
                </button>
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
              <p className="text-xs font-medium text-[var(--text-primary)]">
                {formatRelativeAge(ts, liveNowMs)}
              </p>
              <p className="text-[11px] text-[var(--text-muted)]" title={`最近心跳：${formatEpochMs(ts)}`}>
                启于 {formatEpochMs(startedAt)}
              </p>
            </div>
          );
        },
      }),
      columnHelper.display({
        id: 'actions',
        header: '操作',
        cell: (info) => {
          const row = info.row.original;
          const isOffline = row.status === 'OFFLINE';
          return (
            <div
              className="inline-flex items-center gap-1 whitespace-nowrap"
              onClick={(e) => e.stopPropagation()}
            >
              <Button
                type="button"
                size="sm"
                variant="ghost"
                className="px-2"
                aria-label={`查看节点 ${row.nodeId} 详情`}
                onClick={() => openNodeDetail(row, 'handlers')}
              >
                <Eye className="size-3.5" aria-hidden="true" />
                详情
              </Button>
              {canWrite && isOffline && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  className="px-2 hover:bg-rose-500/10"
                  aria-label={`删除离线节点 ${row.nodeId}`}
                  onClick={() => setDeleteTarget(row)}
                >
                  <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                  删除
                </Button>
              )}
            </div>
          );
        },
      }),
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [copiedNodeId, liveNowMs, canWrite],
  );

  const table = useReactTable({
    data: items,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 顶部集群健康摘要卡片（点击直接切换状态筛选，数据不随筛选失真） */}
      <div className="grid shrink-0 grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <SummaryCard
          label="在线节点"
          value={summary.online}
          tone="ok"
          active={statusFilter === 'ONLINE'}
          onClick={() => {
            setStatusFilter('ONLINE');
            setPage(1);
          }}
          icon={<Server className="size-4" aria-hidden="true" />}
        />
        <SummaryCard
          label="离线节点"
          value={summary.offline}
          tone={summary.offline > 0 ? 'danger' : 'neutral'}
          active={statusFilter === 'OFFLINE'}
          onClick={() => {
            setStatusFilter('OFFLINE');
            setPage(1);
          }}
          icon={<ServerOff className="size-4" aria-hidden="true" />}
        />
        <SummaryCard
          label="在线活跃 / 总槽位"
          value={`${summary.active} / ${summary.capacity}`}
          active={statusFilter === ''}
          onClick={() => {
            setStatusFilter('');
            setPage(1);
          }}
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

      {/* 筛选、状态快捷切换与清理工具条 */}
      <div className="console-card flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <div className="flex flex-wrap items-center gap-2.5">
          {/* 在线 / 全部 / 离线快捷胶囊 */}
          <div
            role="tablist"
            aria-label="按节点在线状态切换"
            className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-0.5"
          >
            {(
              [
                { value: 'ONLINE', label: `在线 (${summary.online})` },
                { value: '', label: `全部 (${summary.all})` },
                { value: 'OFFLINE', label: `离线 (${summary.offline})` },
              ] as Array<{ value: WorkerNodeStatus | ''; label: string }>
            ).map((opt) => {
              const active = statusFilter === opt.value;
              return (
                <button
                  key={opt.value || 'ALL'}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  onClick={() => {
                    setStatusFilter(opt.value);
                    setPage(1);
                  }}
                  className={cn(
                    'h-7 rounded-md px-2.5 text-xs font-medium transition-colors cursor-pointer',
                    active
                      ? 'bg-[var(--brand-soft)] font-semibold text-[var(--brand)] shadow-2xs ring-1 ring-[var(--brand)]/35'
                      : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                  )}
                >
                  {opt.label}
                </button>
              );
            })}
          </div>

          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-group" className="text-xs text-[var(--text-muted)]">
              工作组
            </label>
            <input
              id="node-filter-group"
              type="text"
              value={workerGroup}
              onChange={(e) => {
                setWorkerGroup(e.target.value);
                setPage(1);
              }}
              placeholder="全部工作组"
              className="console-field-input h-8 w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="flex items-center gap-1.5">
            <label htmlFor="node-filter-transport" className="text-xs text-[var(--text-muted)]">
              接入模式
            </label>
            <select
              id="node-filter-transport"
              value={transportFilter}
              onChange={(e) => setTransportFilter(e.target.value as WorkerTransportMode | '')}
              className="console-field-input h-8 min-w-40 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">
                全部模式（直连 {transportCounts.directJdbc} / 远程 {transportCounts.httpPull}）
              </option>
              <option value="DIRECT_JDBC">DIRECT_JDBC（嵌入式直连）</option>
              <option value="HTTP_PULL">HTTP_PULL（跨库长轮询）</option>
            </select>
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {canWrite && summary.offline > 0 && (
            <Button
              type="button"
              size="sm"
              variant="secondary"
              onClick={() => setCleanupDialogOpen(true)}
            >
              <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
              清理离线节点 ({summary.offline})
            </Button>
          )}
          <label className="inline-flex cursor-pointer items-center gap-1.5 text-xs text-[var(--text-secondary)]">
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
            onClick={() => {
              void nodesQuery.refetch();
              void clusterSummaryQuery.refetch();
            }}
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
        <QueryErrorBanner
          title="加载节点列表失败"
          error={nodesQuery.error}
          retrying={nodesQuery.isFetching}
          onRetry={() => {
            void nodesQuery.refetch();
            void clusterSummaryQuery.refetch();
          }}
        />
      )}

      <div className="console-card flex min-h-[240px] flex-1 flex-col overflow-hidden rounded-2xl">
        <TableFetchingBar active={nodesQuery.isFetching && !nodesQuery.isLoading} />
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
                      className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap last:text-right"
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
                <TableSkeletonRows columns={columns.length} rows={5} label="正在加载集群节点..." />
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={columns.length} className="px-4 py-2">
                    <TableEmptyState
                      icon={
                        statusFilter === 'OFFLINE' ? (
                          <ServerOff className="size-5 opacity-75" aria-hidden="true" />
                        ) : (
                          <Server className="size-5 opacity-75" aria-hidden="true" />
                        )
                      }
                      title={
                        statusFilter === 'ONLINE' && summary.offline > 0
                          ? `当前无在线节点（存在 ${summary.offline} 个离线节点）`
                          : '暂无匹配的 WorkerNode 记录'
                      }
                      description={
                        statusFilter === 'ONLINE' && summary.offline > 0
                          ? '可一键切换至「离线」视图检查下线原因或批量清理僵尸节点记录。'
                          : '节点启动并上报心跳后将自动出现在此拓扑列表中。'
                      }
                      actions={
                        <>
                          {statusFilter === 'ONLINE' && summary.offline > 0 && (
                            <Button
                              type="button"
                              size="sm"
                              variant="secondary"
                              onClick={() => {
                                setStatusFilter('OFFLINE');
                                setPage(1);
                              }}
                            >
                              查看离线节点 ({summary.offline})
                            </Button>
                          )}
                          {(workerGroup || transportFilter || statusFilter !== '') && (
                            <Button
                              type="button"
                              size="sm"
                              variant="ghost"
                              onClick={() => {
                                setWorkerGroup('');
                                setTransportFilter('');
                                setStatusFilter('');
                                setPage(1);
                              }}
                            >
                              显示全部节点
                            </Button>
                          )}
                        </>
                      }
                    />
                  </td>
                </tr>
              ) : (
                table.getRowModel().rows.map((row) => (
                  <tr
                    key={row.original.nodeId}
                    onClick={() => openNodeDetail(row.original, 'handlers')}
                    className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/45"
                  >
                    {row.getVisibleCells().map((cell) => (
                      <td
                        key={cell.id}
                        className="border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle last:text-right"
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

      {/* 统一分页底栏 */}
      <PaginationBar
        page={page}
        size={size}
        total={total}
        onPageChange={setPage}
        onSizeChange={(nextSize) => {
          setSize(nextSize);
          setPage(1);
        }}
      />

      {/* 节点详细信息抽屉 */}
      <NodeDetailDrawer
        nodeId={selectedNodeId}
        initialNode={selectedNodeInitial}
        initialTab={detailInitialTab}
        onOpenChange={(open) => {
          if (!open) {
            setSelectedNodeId(null);
            setSelectedNodeInitial(null);
          }
        }}
        onInspectExecution={(execId, tab) => {
          setReturnToNodeId(selectedNodeId);
          setSelectedNodeId(null);
          setInlineExecTab(tab);
          setInlineExecId(execId);
        }}
      />

      {/* 原地执行详情抽屉（关闭时可无缝回到节点详情） */}
      <ExecutionDetailDrawer
        executionId={inlineExecId}
        initialTab={inlineExecTab}
        onOpenChange={(open) => {
          if (!open) {
            setInlineExecId(null);
            if (returnToNodeId) {
              setSelectedNodeId(returnToNodeId);
              setReturnToNodeId(null);
            }
          }
        }}
        onSelectExecution={(nextId, nextTab = 'context') => {
          setInlineExecTab(nextTab);
          setInlineExecId(nextId);
        }}
      />

      {/* 单条离线节点删除确认弹窗 */}
      <Dialog
        open={deleteTarget !== null}
        onOpenChange={(open) => {
          if (!open) setDeleteTarget(null);
        }}
        title="删除离线节点记录"
        description={deleteTarget ? `节点 ${deleteTarget.nodeId} · 工作组 ${deleteTarget.workerGroup ?? 'default'}` : undefined}
        maxWidthClass="max-w-md"
        footer={
          <>
            <Button
              type="button"
              variant="secondary"
              size="sm"
              onClick={() => setDeleteTarget(null)}
              disabled={deleteNodeMutation.isPending}
            >
              取消
            </Button>
            <Button
              type="button"
              variant="danger"
              size="sm"
              disabled={deleteNodeMutation.isPending}
              onClick={() => deleteTarget?.nodeId && deleteNodeMutation.mutate(deleteTarget.nodeId)}
            >
              {deleteNodeMutation.isPending ? '删除中...' : '确认删除'}
            </Button>
          </>
        }
      >
        <p className="text-xs leading-relaxed text-[var(--text-secondary)]">
          确定从集群拓扑表中永久移除该离线节点记录吗？仅允许删除处于 <code className="font-mono-tabular font-semibold">OFFLINE</code> 状态的节点；不影响其历史执行记录与日志归档。
        </p>
      </Dialog>

      {/* 批量清理离线节点确认弹窗 */}
      <Dialog
        open={cleanupDialogOpen}
        onOpenChange={setCleanupDialogOpen}
        title="一键清理离线节点"
        description={
          debouncedWorkerGroup.trim()
            ? `清理范围：工作组 ${debouncedWorkerGroup.trim()} 下所有 OFFLINE 节点`
            : '清理范围：当前有权限的离线节点（所有 OFFLINE 状态）'
        }
        maxWidthClass="max-w-md"
        footer={
          <>
            <Button
              type="button"
              variant="secondary"
              size="sm"
              onClick={() => setCleanupDialogOpen(false)}
              disabled={cleanupOfflineMutation.isPending}
            >
              取消
            </Button>
            <Button
              type="button"
              variant="danger"
              size="sm"
              disabled={cleanupOfflineMutation.isPending}
              onClick={() => cleanupOfflineMutation.mutate(debouncedWorkerGroup.trim() || undefined)}
            >
              {cleanupOfflineMutation.isPending ? '清理中...' : '确认批量清理'}
            </Button>
          </>
        }
      >
        <p className="text-xs leading-relaxed text-[var(--text-secondary)]">
          本次将清理约 <strong className="font-mono-tabular text-[var(--text-primary)]">{summary.offline}</strong> 条离线节点记录。在线节点不会被触碰；历史执行记录及日志保留不受影响。
        </p>
      </Dialog>
    </div>
  );
}

function SummaryCard({
  label,
  value,
  tone,
  icon,
  active,
  onClick,
}: {
  label: string;
  value: string | number;
  tone?: 'ok' | 'danger' | 'neutral';
  icon: ReactNode;
  active?: boolean;
  onClick?: () => void;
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
    <button
      type="button"
      onClick={onClick}
      className={cn(
        'console-card flex flex-col justify-between rounded-2xl p-4 text-left transition-all cursor-pointer hover:border-[var(--brand)]/50 focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
        active && 'border-[var(--brand)]/60 ring-1 ring-[var(--brand)]/30',
      )}
    >
      <div className="flex items-start justify-between gap-2">
        <p className="text-xs font-medium text-[var(--text-secondary)]">{label}</p>
        <div className={cn('flex size-8 items-center justify-center rounded-xl', iconClass)}>{icon}</div>
      </div>
      <p className={cn('mt-2.5 font-mono-tabular text-[26px] font-bold leading-8', valueClass)}>{value}</p>
    </button>
  );
}
