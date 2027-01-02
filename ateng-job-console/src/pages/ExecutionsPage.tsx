/**
 * JobExecution 多维检索与排障列表页：全量 URL 双向同步（支持大盘 / 定义 / 节点 / 日志检索深链）、
 * 执行节点 leaseOwner 过滤、5s 自动刷新与实时耗时跳动、按 bizKey 取消入口及一键直达实时日志。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import {
  Ban,
  Check,
  Copy,
  Eye,
  History,
  LayoutGrid,
  Radio,
  RefreshCw,
  RotateCcw,
  Search,
  Terminal,
} from 'lucide-react';
import { adminApi, AdminApiError, type ExecutionListParams } from '../api/client';
import {
  JOB_PERMISSIONS,
  type ExecutionKind,
  type JobExecutionResponse,
  type JobExecutionStatus,
  type TriggerSource,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { formatEpochMs, formatExecutionDuration, formatShortId } from '../utils/format';
import { getServerNowMs, useServerNowTick } from '../utils/serverClock';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { Dialog } from '../components/ui/Dialog';
import { PaginationBar } from '../components/ui/PaginationBar';
import {
  SortableHeaderButton,
  nextSortState,
  type SortState,
} from '../components/ui/SortableHeader';
import {
  QueryErrorBanner,
  TableEmptyState,
  TableFetchingBar,
  TableSkeletonRows,
} from '../components/ui/TableStates';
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

function parseEpochParam(raw: string | null): number | undefined {
  if (!raw) return undefined;
  const parsed = Number(raw);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : undefined;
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

const SOURCE_OPTIONS: TriggerSource[] = ['SCHEDULED', 'MANUAL', 'ONE_SHOT', 'RERUN'];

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

type ExecSortField = 'scheduledAt' | 'duration';

function readAppliedFromSearchParams(
  sp: URLSearchParams,
  fallbackGroup: string,
): ExecutionListParams {
  const kind = (sp.get('executionKind') as ExecutionKind | null) || '';
  const topLevelRaw = sp.get('topLevelOnly');
  const topLevelOnly =
    kind && CHILD_EXECUTION_KINDS.has(kind)
      ? false
      : topLevelRaw === 'false'
        ? false
        : true;
  return {
    definitionKey: sp.get('definitionKey')?.trim() || undefined,
    bizKey: sp.get('bizKey')?.trim() || undefined,
    workerGroup: sp.get('workerGroup')?.trim() || fallbackGroup || undefined,
    leaseOwner: sp.get('leaseOwner')?.trim() || undefined,
    traceParent: sp.get('traceParent')?.trim() || undefined,
    status: (sp.get('status') as JobExecutionStatus | null) || '',
    triggerSource: (sp.get('triggerSource') as TriggerSource | null) || '',
    executionKind: kind,
    topLevelOnly,
    from: parseEpochParam(sp.get('from')),
    to: parseEpochParam(sp.get('to')),
    page: parsePositiveIntParam(sp.get('page')) ?? 1,
    size: parsePositiveIntParam(sp.get('size')) ?? 20,
  };
}

export function ExecutionsPage() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { hasPermission, notify, globalWorkerGroup, tenantChangeSeq } = useConsole();
  const [searchParams, setSearchParams] = useSearchParams();

  const canCancel = hasPermission(JOB_PERMISSIONS.EXECUTION_CANCEL);
  const canReadLog = hasPermission(JOB_PERMISSIONS.LOG_READ);

  const initialApplied = useMemo(
    () => readAppliedFromSearchParams(searchParams, globalWorkerGroup),
    // 仅首屏初始化一次
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [],
  );

  const [draftDefKey, setDraftDefKey] = useState(initialApplied.definitionKey ?? '');
  const [draftBizKey, setDraftBizKey] = useState(initialApplied.bizKey ?? '');
  const [draftWorkerGroup, setDraftWorkerGroup] = useState(initialApplied.workerGroup ?? '');
  const [draftLeaseOwner, setDraftLeaseOwner] = useState(initialApplied.leaseOwner ?? '');
  const [draftTraceParent, setDraftTraceParent] = useState(initialApplied.traceParent ?? '');
  const [draftStatus, setDraftStatus] = useState<JobExecutionStatus | ''>(
    (initialApplied.status as JobExecutionStatus | '') ?? '',
  );
  const [draftSource, setDraftSource] = useState<TriggerSource | ''>(
    (initialApplied.triggerSource as TriggerSource | '') ?? '',
  );
  const [draftKind, setDraftKind] = useState<ExecutionKind | ''>(
    (initialApplied.executionKind as ExecutionKind | '') ?? '',
  );
  const [draftTopLevelOnly, setDraftTopLevelOnly] = useState(initialApplied.topLevelOnly ?? true);
  const [draftRange, setDraftRange] = useState<DateTimeRangeValue>({
    fromMs: initialApplied.from,
    toMs: initialApplied.to,
  });

  const [rangeError, setRangeError] = useState<string | null>(null);
  const [applied, setApplied] = useState<ExecutionListParams>(initialApplied);
  const [autoRefresh, setAutoRefresh] = useState(false);
  const [sortState, setSortState] = useState<SortState<ExecSortField> | null>(null);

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

  // 按 bizKey 取消弹窗状态
  const [cancelBizOpen, setCancelBizOpen] = useState(false);
  const [cancelBizDefKey, setCancelBizDefKey] = useState('');
  const [cancelBizKeyVal, setCancelBizKeyVal] = useState('');

  // 响应全局工作组切换
  const prevGlobalGroupRef = useRef(globalWorkerGroup);
  useEffect(() => {
    if (prevGlobalGroupRef.current !== globalWorkerGroup) {
      prevGlobalGroupRef.current = globalWorkerGroup;
      setDraftWorkerGroup(globalWorkerGroup);
      setApplied((prev) => ({
        ...prev,
        workerGroup: globalWorkerGroup || undefined,
        page: 1,
      }));
    }
  }, [globalWorkerGroup]);

  // 租户切换时重置抽屉与页码
  const prevTenantSeqRef = useRef(tenantChangeSeq);
  useEffect(() => {
    if (prevTenantSeqRef.current !== tenantChangeSeq) {
      prevTenantSeqRef.current = tenantChangeSeq;
      setSelectedExecId(null);
      setCancelBizOpen(false);
      setApplied((prev) => ({ ...prev, page: 1 }));
    }
  }, [tenantChangeSeq]);

  // 响应外部深链跳入与浏览器前进/后退（过滤本组件自写 URL，防止关闭抽屉时被旧 URL 回弹重开）
  const urlSearchStr = searchParams.toString();
  const lastWrittenSearchRef = useRef<string | null>(urlSearchStr);
  useEffect(() => {
    if (lastWrittenSearchRef.current === urlSearchStr) {
      return;
    }
    lastWrittenSearchRef.current = urlSearchStr;
    const nextFromUrl = readAppliedFromSearchParams(searchParams, globalWorkerGroup);
    setDraftDefKey(nextFromUrl.definitionKey ?? '');
    setDraftBizKey(nextFromUrl.bizKey ?? '');
    setDraftWorkerGroup(nextFromUrl.workerGroup ?? '');
    setDraftLeaseOwner(nextFromUrl.leaseOwner ?? '');
    setDraftTraceParent(nextFromUrl.traceParent ?? '');
    setDraftStatus((nextFromUrl.status as JobExecutionStatus | '') ?? '');
    setDraftSource((nextFromUrl.triggerSource as TriggerSource | '') ?? '');
    setDraftKind((nextFromUrl.executionKind as ExecutionKind | '') ?? '');
    setDraftTopLevelOnly(nextFromUrl.topLevelOnly ?? true);
    setDraftRange({ fromMs: nextFromUrl.from, toMs: nextFromUrl.to });
    setApplied(nextFromUrl);

    const queryExecId = searchParams.get('executionId');
    setSelectedExecId(queryExecId || null);
    setDrawerInitialTab(searchParams.get('tab') === 'logs' ? 'logs' : 'context');
    setDrawerInitialAttempt(parsePositiveIntParam(searchParams.get('attempt')) ?? 'ALL');
    setDrawerHighlightSeq(parsePositiveIntParam(searchParams.get('seq')));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [urlSearchStr]);

  // 双向将当前生效筛选同步回 URL，支持浏览器刷新与分享直达
  const syncUrlFromApplied = (
    nextApplied: ExecutionListParams,
    execOverlay?: {
      executionId?: string | null;
      tab?: 'context' | 'logs';
      attempt?: number | 'ALL';
      seq?: number | null;
    },
  ) => {
    const sp = new URLSearchParams();
    if (nextApplied.definitionKey) sp.set('definitionKey', nextApplied.definitionKey);
    if (nextApplied.bizKey) sp.set('bizKey', nextApplied.bizKey);
    if (nextApplied.workerGroup) sp.set('workerGroup', nextApplied.workerGroup);
    if (nextApplied.leaseOwner) sp.set('leaseOwner', nextApplied.leaseOwner);
    if (nextApplied.traceParent) sp.set('traceParent', nextApplied.traceParent);
    if (nextApplied.status) sp.set('status', nextApplied.status);
    if (nextApplied.triggerSource) sp.set('triggerSource', nextApplied.triggerSource);
    if (nextApplied.executionKind) sp.set('executionKind', nextApplied.executionKind);
    if (nextApplied.topLevelOnly === false) sp.set('topLevelOnly', 'false');
    if (nextApplied.from !== undefined) sp.set('from', String(nextApplied.from));
    if (nextApplied.to !== undefined) sp.set('to', String(nextApplied.to));
    if ((nextApplied.page ?? 1) > 1) sp.set('page', String(nextApplied.page));
    if ((nextApplied.size ?? 20) !== 20) sp.set('size', String(nextApplied.size));

    const eid = execOverlay !== undefined ? execOverlay.executionId : selectedExecId;
    const tab = execOverlay !== undefined ? execOverlay.tab : drawerInitialTab;
    const att = execOverlay !== undefined ? execOverlay.attempt : drawerInitialAttempt;
    const seq = execOverlay !== undefined ? execOverlay.seq : drawerHighlightSeq;
    if (eid) {
      sp.set('executionId', eid);
      if (tab === 'logs') sp.set('tab', 'logs');
      if (typeof att === 'number') sp.set('attempt', String(att));
      if (seq !== null && seq !== undefined) sp.set('seq', String(seq));
    }

    const nextStr = sp.toString();
    if (nextStr !== searchParams.toString()) {
      lastWrittenSearchRef.current = nextStr;
      setSearchParams(sp, { replace: true });
    }
  };

  const commitApplied = (next: ExecutionListParams) => {
    setApplied(next);
    syncUrlFromApplied(next);
  };

  const execQuery = useQuery({
    queryKey: ['executions', applied],
    queryFn: () => adminApi.listExecutions(applied),
    placeholderData: keepPreviousData,
    refetchInterval: autoRefresh ? 5000 : false,
  });

  const cancelByBizKeyMutation = useMutation({
    mutationFn: ({ definitionKey, bizKey }: { definitionKey: string; bizKey: string }) =>
      adminApi.cancelExecutionByBizKey({ definitionKey, bizKey }),
    onSuccess: (res) => {
      void queryClient.invalidateQueries({ queryKey: ['executions'] });
      setCancelBizOpen(false);
      setCancelBizDefKey('');
      setCancelBizKeyVal('');
      notify(
        'success',
        res.result === 'NOT_FOUND'
          ? '未找到该 bizKey 对应的活跃执行实例'
          : `已取消 bizKey 活跃实例（${res.result ?? 'OK'}）`,
      );
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '按 bizKey 取消失败');
    },
  });

  const rawItems = execQuery.data?.items ?? [];
  const hasRunningRows = rawItems.some((r) => r.status === 'RUNNING' || r.status === 'PENDING');
  const liveNowMs = useServerNowTick(hasRunningRows ? 1000 : 30_000);

  const items = useMemo(() => {
    if (!sortState) return rawItems;
    const mult = sortState.dir === 'asc' ? 1 : -1;
    return [...rawItems].sort((a, b) => {
      if (sortState.key === 'scheduledAt') {
        return ((a.scheduledAt ?? 0) - (b.scheduledAt ?? 0)) * mult;
      }
      const durA = a.startedAt ? (a.finishedAt ?? liveNowMs) - a.startedAt : -1;
      const durB = b.startedAt ? (b.finishedAt ?? liveNowMs) - b.startedAt : -1;
      return (durA - durB) * mult;
    });
  }, [rawItems, sortState, liveNowMs]);

  const toggleSort = (field: ExecSortField) => {
    setSortState((prev) => nextSortState(prev, field, 'desc'));
  };

  const openExecutionDrawer = (id: string, tab: 'context' | 'logs') => {
    setDrawerInitialTab(tab);
    setDrawerInitialAttempt('ALL');
    setDrawerHighlightSeq(null);
    setSelectedExecId(id);
    syncUrlFromApplied(applied, { executionId: id, tab, attempt: 'ALL', seq: null });
  };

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
            <div className="min-w-0 max-w-[13.5rem] space-y-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <button
                  type="button"
                  title={`查看定义 ${row.definitionKey}`}
                  onClick={(e) => {
                    e.stopPropagation();
                    if (row.definitionKey) {
                      navigate(`/definitions?inspect=${encodeURIComponent(row.definitionKey)}`);
                    }
                  }}
                  className="truncate text-left font-mono-tabular text-xs font-semibold text-[var(--text-primary)] hover:text-[var(--brand)] hover:underline cursor-pointer"
                >
                  {row.definitionKey}
                </button>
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
      columnHelper.accessor('leaseOwner', {
        header: '执行节点',
        cell: (info) => {
          const owner = info.getValue();
          if (!owner) {
            return <span className="text-xs text-[var(--text-muted)]">—</span>;
          }
          return (
            <button
              type="button"
              title={`查看节点 ${owner} 详情`}
              onClick={(e) => {
                e.stopPropagation();
                navigate(`/nodes?nodeId=${encodeURIComponent(owner)}`);
              }}
              className="max-w-36 truncate text-left font-mono-tabular text-[11px] text-[var(--brand)] hover:underline cursor-pointer"
            >
              {owner}
            </button>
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
              className="inline-block max-w-28 truncate rounded bg-[var(--surface-elevated)] px-1.5 py-0.5 font-mono-tabular text-[11px] text-[var(--text-primary)]"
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
        header: () => (
          <SortableHeaderButton
            label="计划触发"
            active={sortState?.key === 'scheduledAt'}
            dir={sortState?.key === 'scheduledAt' ? sortState.dir : undefined}
            onToggle={() => toggleSort('scheduledAt')}
          />
        ),
        cell: (info) => (
          <span className="whitespace-nowrap font-mono-tabular text-xs text-[var(--text-secondary)]">
            {formatEpochMs(info.getValue())}
          </span>
        ),
      }),
      columnHelper.display({
        id: 'duration',
        header: () => (
          <SortableHeaderButton
            label="耗时"
            active={sortState?.key === 'duration'}
            dir={sortState?.key === 'duration' ? sortState.dir : undefined}
            onToggle={() => toggleSort('duration')}
          />
        ),
        cell: (info) => {
          const row = info.row.original;
          return (
            <span className="whitespace-nowrap font-mono-tabular text-xs font-medium text-[var(--text-primary)]">
              {formatExecutionDuration(row.startedAt, row.finishedAt, liveNowMs)}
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
            <div
              className="inline-flex items-center gap-0.5 whitespace-nowrap"
              onClick={(e) => e.stopPropagation()}
            >
              {canReadLog && row.id && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  className="px-2"
                  aria-label={`查看执行 ${row.id} 实时日志`}
                  onClick={() => openExecutionDrawer(row.id!, 'logs')}
                >
                  <Terminal className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                  日志
                </Button>
              )}
              {row.id && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  className="px-2"
                  aria-label={`查看执行 ${row.id} 详情`}
                  onClick={() => openExecutionDrawer(row.id!, 'context')}
                >
                  <Eye className="size-3.5" aria-hidden="true" />
                  详情
                </Button>
              )}
            </div>
          );
        },
      }),
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [copiedId, canReadLog, liveNowMs, sortState, applied],
  );

  const total = execQuery.data?.total ?? 0;
  const page = applied.page ?? 1;
  const size = applied.size ?? 20;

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
    commitApplied({
      definitionKey: draftDefKey.trim() || undefined,
      bizKey: draftBizKey.trim() || undefined,
      workerGroup: draftWorkerGroup.trim() || undefined,
      leaseOwner: draftLeaseOwner.trim() || undefined,
      traceParent: draftTraceParent.trim() || undefined,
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
    setDraftWorkerGroup(globalWorkerGroup);
    setDraftLeaseOwner('');
    setDraftTraceParent('');
    setDraftStatus('');
    setDraftSource('');
    setDraftKind('');
    setDraftTopLevelOnly(true);
    setDraftRange({});
    setRangeError(null);
    setSortState(null);
    commitApplied({
      workerGroup: globalWorkerGroup || undefined,
      page: 1,
      size,
      topLevelOnly: true,
    });
  };

  const handleCloseDrawer = () => {
    setSelectedExecId(null);
    setDrawerInitialAttempt('ALL');
    setDrawerHighlightSeq(null);
    syncUrlFromApplied(applied, { executionId: null, tab: 'context', attempt: 'ALL', seq: null });
  };

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 多维筛选面板 */}
      <form onSubmit={handleSearch} className="console-card shrink-0 space-y-3 rounded-2xl p-4">
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4 xl:grid-cols-7">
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
            <label htmlFor="exec-filter-node" className="block text-[11px] font-medium text-[var(--text-muted)]">
              执行节点 (leaseOwner)
            </label>
            <input
              id="exec-filter-node"
              type="text"
              value={draftLeaseOwner}
              onChange={(e) => setDraftLeaseOwner(e.target.value)}
              placeholder="default@host:8080"
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="exec-filter-kind" className="block text-[11px] font-medium text-[var(--text-muted)]">
              执行形态
            </label>
            <select
              id="exec-filter-kind"
              value={draftKind}
              onChange={(e) => {
                const nextKind = e.target.value as ExecutionKind | '';
                setDraftKind(nextKind);
                const nextTop = nextKind && CHILD_EXECUTION_KINDS.has(nextKind) ? false : draftTopLevelOnly;
                setDraftTopLevelOnly(nextTop);
                commitApplied({ ...applied, executionKind: nextKind, topLevelOnly: nextTop, page: 1 });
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
              onChange={(e) => {
                const nextStatus = e.target.value as JobExecutionStatus | '';
                setDraftStatus(nextStatus);
                commitApplied({ ...applied, status: nextStatus, page: 1 });
              }}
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
              onChange={(e) => {
                const nextSource = e.target.value as TriggerSource | '';
                setDraftSource(nextSource);
                commitApplied({ ...applied, triggerSource: nextSource, page: 1 });
              }}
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
          <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2.5">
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
                  commitApplied({
                    ...applied,
                    executionKind: nextKind,
                    topLevelOnly: checked,
                    page: 1,
                  });
                }}
                className="size-3.5 rounded accent-[var(--brand)]"
              />
              仅看主/父执行
            </label>

            <input
              type="text"
              aria-label="TraceParent 链路追踪过滤"
              value={draftTraceParent}
              onChange={(e) => setDraftTraceParent(e.target.value)}
              placeholder="TraceParent (可选)"
              className="console-field-input h-8 w-40 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            />

            <DateTimeRangePicker
              value={draftRange}
              now={getServerNowMs}
              onChange={(next) => {
                setDraftRange(next);
                commitApplied({
                  ...applied,
                  from: next.fromMs,
                  to: next.toMs,
                  page: 1,
                });
              }}
              onValidationChange={setRangeError}
              className="min-w-0 flex-1"
            />
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <label className="inline-flex h-8 cursor-pointer items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-secondary)]">
              <input
                type="checkbox"
                checked={autoRefresh}
                onChange={(e) => setAutoRefresh(e.target.checked)}
                className="accent-[var(--brand)]"
              />
              5s 自动刷新
            </label>
            {canCancel && (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={() => {
                  setCancelBizDefKey(draftDefKey.trim());
                  setCancelBizKeyVal(draftBizKey.trim());
                  setCancelBizOpen(true);
                }}
              >
                <Ban className="size-3.5" aria-hidden="true" />
                按 bizKey 取消
              </Button>
            )}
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
        <QueryErrorBanner
          title="加载执行历史失败"
          error={execQuery.error}
          retrying={execQuery.isFetching}
          onRetry={() => void execQuery.refetch()}
        />
      )}

      {/* 精密执行历史表格 */}
      <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
        <TableFetchingBar active={execQuery.isFetching && !execQuery.isLoading} />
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
                      aria-sort={
                        sortState?.key === header.id
                          ? sortState.dir === 'asc'
                            ? 'ascending'
                            : 'descending'
                          : undefined
                      }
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
                <TableSkeletonRows columns={columns.length} rows={6} label="正在加载执行历史..." />
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={columns.length} className="px-4 py-2">
                    <TableEmptyState
                      title="未检索到匹配的 JobExecution 记录"
                      description={
                        applied.definitionKey ||
                        applied.bizKey ||
                        applied.leaseOwner ||
                        applied.status ||
                        applied.triggerSource ||
                        applied.executionKind ||
                        applied.from !== undefined ||
                        applied.to !== undefined
                          ? '当前多维筛选或时间窗口下无命中实例，可放宽条件或一键重置。'
                          : '暂无任务执行实例，可在「任务定义」中手动触发或等待 Cron 调度产生记录。'
                      }
                      actions={
                        <>
                          {(applied.definitionKey ||
                            applied.bizKey ||
                            applied.leaseOwner ||
                            applied.status ||
                            applied.triggerSource ||
                            applied.executionKind ||
                            applied.from !== undefined ||
                            applied.to !== undefined) && (
                            <Button type="button" size="sm" variant="secondary" onClick={handleReset}>
                              <RotateCcw className="size-3.5" aria-hidden="true" />
                              重置筛选条件
                            </Button>
                          )}
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            onClick={() => navigate('/definitions')}
                          >
                            前往任务定义
                          </Button>
                        </>
                      }
                    />
                  </td>
                </tr>
              ) : (
                table.getRowModel().rows.map((row) => (
                  <tr
                    key={row.original.id}
                    onClick={() => {
                      if (row.original.id) {
                        openExecutionDrawer(row.original.id, 'context');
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

      {/* 统一分页底栏 */}
      <PaginationBar
        page={page}
        size={size}
        total={total}
        onPageChange={(nextPage) => commitApplied({ ...applied, page: nextPage })}
        onSizeChange={(nextSize) => commitApplied({ ...applied, page: 1, size: nextSize })}
      />

      {/* 按 bizKey 取消弹窗 */}
      <Dialog
        open={cancelBizOpen}
        onOpenChange={setCancelBizOpen}
        title="按 bizKey 取消活跃执行"
        description="输入定义键与业务幂等键，立即中止对应 PENDING / RUNNING 执行实例"
        maxWidthClass="max-w-md"
      >
        <form
          className="space-y-3"
          onSubmit={(e) => {
            e.preventDefault();
            if (!cancelBizDefKey.trim() || !cancelBizKeyVal.trim()) return;
            cancelByBizKeyMutation.mutate({
              definitionKey: cancelBizDefKey.trim(),
              bizKey: cancelBizKeyVal.trim(),
            });
          }}
        >
          <div className="space-y-1">
            <label htmlFor="cancel-biz-def" className="block text-xs font-medium text-[var(--text-secondary)]">
              任务定义键 (definitionKey) *
            </label>
            <input
              id="cancel-biz-def"
              type="text"
              required
              value={cancelBizDefKey}
              onChange={(e) => setCancelBizDefKey(e.target.value)}
              placeholder="order-timeout"
              className="console-field-input h-9 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>
          <div className="space-y-1">
            <label htmlFor="cancel-biz-key" className="block text-xs font-medium text-[var(--text-secondary)]">
              业务幂等键 (bizKey) *
            </label>
            <input
              id="cancel-biz-key"
              type="text"
              required
              value={cancelBizKeyVal}
              onChange={(e) => setCancelBizKeyVal(e.target.value)}
              placeholder="ORD-20270102-001"
              className="console-field-input h-9 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 text-xs font-mono-tabular text-[var(--text-primary)]"
            />
          </div>
          <div className="flex justify-end gap-2 pt-2">
            <Button type="button" variant="secondary" size="sm" onClick={() => setCancelBizOpen(false)}>
              取消
            </Button>
            <Button
              type="submit"
              variant="danger"
              size="sm"
              disabled={cancelByBizKeyMutation.isPending || !cancelBizDefKey.trim() || !cancelBizKeyVal.trim()}
            >
              {cancelByBizKeyMutation.isPending ? '取消中...' : '确认取消活跃实例'}
            </Button>
          </div>
        </form>
      </Dialog>

      <ExecutionDetailDrawer
        executionId={selectedExecId}
        initialTab={drawerInitialTab}
        initialAttempt={drawerInitialAttempt}
        highlightSeq={drawerHighlightSeq}
        onOpenChange={(open) => {
          if (!open) handleCloseDrawer();
        }}
        onSelectExecution={(nextId, nextTab = 'context') => {
          openExecutionDrawer(nextId, nextTab);
        }}
      />
    </div>
  );
}
