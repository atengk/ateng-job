/**
 * JobDefinition 管理与触发主页面：支持 URL 查询同步、全局工作组联动、实时倒计时与上次触发、
 * 原地任务详情抽屉（配置概览 / 最近执行 / 配置修订）及免跳页实时日志排障闭环。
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
  Activity,
  AlertTriangle,
  ArrowUpRight,
  CalendarOff,
  CheckCircle2,
  Copy,
  CopyPlus,
  Eye,
  Globe,
  History,
  LayoutGrid,
  ListChecks,
  Lock,
  PauseCircle,
  Pencil,
  Play,
  Plus,
  Radio,
  RefreshCw,
  RotateCcw,
  Search,
  Trash2,
  X,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../api/client';
import {
  JOB_PERMISSIONS,
  type BatchFailureItem,
  type ExecutionMode,
  type JobDefinitionResponse,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { useDebouncedValue } from '../hooks/useDebouncedValue';
import {
  formatEpochMs,
  formatFutureCountdown,
  formatRelativeAge,
  formatTriggerSummary,
} from '../utils/format';
import { useServerNowTick } from '../utils/serverClock';
import { Button } from '../components/ui/Button';
import { Badge } from '../components/ui/Badge';
import { Switch } from '../components/ui/Switch';
import { PaginationBar } from '../components/ui/PaginationBar';
import { RowActionMenu } from '../components/ui/RowActionMenu';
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
import { DefinitionFormDrawer } from '../components/definitions/DefinitionFormDrawer';
import { DefinitionRevisionsDrawer } from '../components/definitions/DefinitionRevisionsDrawer';
import {
  DefinitionDetailDrawer,
  type DefinitionDetailTab,
} from '../components/definitions/DefinitionDetailDrawer';
import { TriggerDefinitionDialog } from '../components/definitions/TriggerDefinitionDialog';
import { DeleteDefinitionDialog } from '../components/definitions/DeleteDefinitionDialog';
import { ExecutionDetailDrawer } from '../components/executions/ExecutionDetailDrawer';
import { HTTP_JOB_HANDLER_NAME } from '../utils/httpJobParams';

const columnHelper = createColumnHelper<JobDefinitionResponse>();

type HealthFilter = '' | 'failing' | 'orphan' | 'no-worker';
type SortField = 'definitionKey' | 'nextFireAt' | 'lastFireAt';

function parsePositiveInt(raw: string | null, fallback: number): number {
  if (!raw) return fallback;
  const n = Number(raw);
  return Number.isInteger(n) && n > 0 ? n : fallback;
}

export function DefinitionsPage() {
  const { hasPermission, notify, globalWorkerGroup, tenantChangeSeq } = useConsole();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const liveNowMs = useServerNowTick(10_000);

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canTrigger = hasPermission(JOB_PERMISSIONS.EXECUTION_TRIGGER);

  const [keyword, setKeyword] = useState(() => searchParams.get('keyword') ?? '');
  const [workerGroup, setWorkerGroup] = useState(
    () => searchParams.get('workerGroup') ?? globalWorkerGroup,
  );
  const [triggerType, setTriggerType] = useState(() => searchParams.get('triggerType') ?? '');
  const [executionMode, setExecutionMode] = useState<ExecutionMode | ''>(
    () => (searchParams.get('executionMode') as ExecutionMode) || '',
  );
  const [enabledFilter, setEnabledFilter] = useState<'' | 'true' | 'false'>(
    () => (searchParams.get('enabled') as '' | 'true' | 'false') || '',
  );
  const [healthFilter, setHealthFilter] = useState<HealthFilter>(
    () => (searchParams.get('health') as HealthFilter) || '',
  );
  const [page, setPage] = useState(() => parsePositiveInt(searchParams.get('page'), 1));
  const [size, setSize] = useState(() => parsePositiveInt(searchParams.get('size'), 20));
  const [sortState, setSortState] = useState<SortState<SortField> | null>(null);

  const [inspectKey, setInspectKey] = useState<string | null>(() => searchParams.get('inspect'));
  const [inspectInitialDef, setInspectInitialDef] = useState<JobDefinitionResponse | null>(null);
  const [inspectTab, setInspectTab] = useState<DefinitionDetailTab>(() => {
    const t = searchParams.get('inspectTab');
    return t === 'executions' || t === 'revisions' ? t : 'overview';
  });

  // 原地执行详情抽屉状态（从触发弹窗或任务详情抽屉直达，无需切走任务列表）
  const [inlineExecId, setInlineExecId] = useState<string | null>(null);
  const [inlineExecTab, setInlineExecTab] = useState<'context' | 'logs'>('context');
  const [returnToInspectKey, setReturnToInspectKey] = useState<string | null>(null);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editing, setEditing] = useState<JobDefinitionResponse | null>(null);
  const [cloneSource, setCloneSource] = useState<JobDefinitionResponse | null>(null);
  const [revisionsTarget, setRevisionsTarget] = useState<JobDefinitionResponse | null>(null);
  const [triggerTarget, setTriggerTarget] = useState<JobDefinitionResponse | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<JobDefinitionResponse | null>(null);
  const [selectedKeys, setSelectedKeys] = useState<Set<string>>(() => new Set());
  const [batchFailures, setBatchFailures] = useState<BatchFailureItem[]>([]);
  const selectAllRef = useRef<HTMLInputElement>(null);

  const debouncedKeyword = useDebouncedValue(keyword, 280);
  const debouncedWorkerGroup = useDebouncedValue(workerGroup, 280);

  // 响应全局工作组切换（当顶栏切换工作组时同步更新本地筛选）
  const prevGlobalGroupRef = useRef(globalWorkerGroup);
  useEffect(() => {
    if (prevGlobalGroupRef.current !== globalWorkerGroup) {
      prevGlobalGroupRef.current = globalWorkerGroup;
      setWorkerGroup(globalWorkerGroup);
      setPage(1);
    }
  }, [globalWorkerGroup]);

  // 租户切换时安全关闭全部在途抽屉与选择态，防跨租户串写
  const prevTenantSeqRef = useRef(tenantChangeSeq);
  useEffect(() => {
    if (prevTenantSeqRef.current !== tenantChangeSeq) {
      prevTenantSeqRef.current = tenantChangeSeq;
      setInspectKey(null);
      setInspectInitialDef(null);
      setInlineExecId(null);
      setReturnToInspectKey(null);
      setDrawerOpen(false);
      setEditing(null);
      setCloneSource(null);
      setRevisionsTarget(null);
      setTriggerTarget(null);
      setDeleteTarget(null);
      setSelectedKeys(new Set());
      setPage(1);
    }
  }, [tenantChangeSeq]);

  // 响应外部深链跳入与浏览器前进/后退（仅处理非本组件自写的 URL 变更，避免关闭抽屉或清空筛选时被旧 URL 回弹恢复）
  const urlSearchStr = searchParams.toString();
  const lastWrittenSearchRef = useRef<string | null>(urlSearchStr);
  useEffect(() => {
    if (lastWrittenSearchRef.current === urlSearchStr) {
      return;
    }
    lastWrittenSearchRef.current = urlSearchStr;
    const urlInspect = searchParams.get('inspect');
    setInspectKey(urlInspect || null);
    const t = searchParams.get('inspectTab');
    setInspectTab(t === 'executions' || t === 'revisions' ? t : 'overview');
    const urlHealth = (searchParams.get('health') as HealthFilter) || '';
    setHealthFilter(urlHealth);
    const urlGroup = searchParams.get('workerGroup');
    if (urlGroup !== null) {
      setWorkerGroup(urlGroup);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [urlSearchStr]);

  // 双向同步关键筛选与抽屉深链至 URL（支持刷新保留与分享链接）
  useEffect(() => {
    const next = new URLSearchParams();
    if (debouncedKeyword.trim()) next.set('keyword', debouncedKeyword.trim());
    if (debouncedWorkerGroup.trim()) next.set('workerGroup', debouncedWorkerGroup.trim());
    if (triggerType) next.set('triggerType', triggerType);
    if (executionMode) next.set('executionMode', executionMode);
    if (enabledFilter) next.set('enabled', enabledFilter);
    if (healthFilter) next.set('health', healthFilter);
    if (page > 1) next.set('page', String(page));
    if (size !== 20) next.set('size', String(size));
    if (inspectKey) {
      next.set('inspect', inspectKey);
      if (inspectTab !== 'overview') {
        next.set('inspectTab', inspectTab);
      }
    }
    const nextStr = next.toString();
    if (nextStr !== urlSearchStr) {
      lastWrittenSearchRef.current = nextStr;
      setSearchParams(next, { replace: true });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [
    debouncedKeyword,
    debouncedWorkerGroup,
    triggerType,
    executionMode,
    enabledFilter,
    healthFilter,
    page,
    size,
    inspectKey,
    inspectTab,
  ]);

  // 翻页或条件变化时清理跨页多选，避免误操作不可见条目
  useEffect(() => {
    setSelectedKeys(new Set());
  }, [debouncedKeyword, debouncedWorkerGroup, triggerType, executionMode, enabledFilter, healthFilter, page, size]);

  const listQuery = useQuery({
    queryKey: ['definitions', debouncedKeyword, debouncedWorkerGroup, triggerType, enabledFilter, page, size],
    queryFn: () =>
      adminApi.listDefinitions({
        keyword: debouncedKeyword.trim() || undefined,
        workerGroup: debouncedWorkerGroup.trim() || undefined,
        triggerType: triggerType || undefined,
        enabled: enabledFilter === '' ? '' : enabledFilter === 'true',
        page,
        size,
      }),
    placeholderData: keepPreviousData,
  });

  const toggleMutation = useMutation({
    mutationFn: ({ key, enable }: { key: string; enable: boolean }) =>
      enable ? adminApi.enableDefinition(key) : adminApi.disableDefinition(key),
    onSuccess: (updated) => {
      void queryClient.invalidateQueries({ queryKey: ['definitions'] });
      void queryClient.invalidateQueries({ queryKey: ['definition-detail', updated.definitionKey] });
      notify('success', `定义 ${updated.definitionKey} 已${updated.enabled ? '启用' : '停用'}`);
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '切换启停状态失败');
    },
  });

  const batchToggleMutation = useMutation({
    mutationFn: ({ keys, enable }: { keys: string[]; enable: boolean }) =>
      enable ? adminApi.batchEnableDefinitions(keys) : adminApi.batchDisableDefinitions(keys),
    onSuccess: (res, variables) => {
      void queryClient.invalidateQueries({ queryKey: ['definitions'] });
      const actionLabel = variables.enable ? '启用' : '停用';
      const succeeded = new Set(res.succeededKeys ?? []);
      setSelectedKeys((prev) => {
        const next = new Set(prev);
        for (const k of succeeded) {
          next.delete(k);
        }
        return next;
      });
      const failedItems = res.failed ?? [];
      setBatchFailures(failedItems);
      if (failedItems.length === 0) {
        notify('success', `已批量${actionLabel} ${res.succeededCount ?? succeeded.size} 条任务定义`);
      } else {
        notify(
          'error',
          `批量${actionLabel}完成：成功 ${res.succeededCount ?? succeeded.size} 条，失败 ${failedItems.length} 条`,
        );
      }
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '批量切换启停状态失败');
    },
  });

  const rawItems = listQuery.data?.items ?? [];
  const total = listQuery.data?.total ?? 0;

  // 客户端扩展过滤（executionMode / 健康态）与列排序
  const items = useMemo(() => {
    let filtered = rawItems;
    if (executionMode) {
      filtered = filtered.filter((def) => (def.executionMode ?? 'CLUSTER') === executionMode);
    }
    if (healthFilter === 'failing') {
      filtered = filtered.filter((def) => (def.consecutiveFailures ?? 0) > 0);
    } else if (healthFilter === 'orphan') {
      filtered = filtered.filter((def) => !def.handlerRegistered && def.groupOnlineWorkerCount !== 0);
    } else if (healthFilter === 'no-worker') {
      filtered = filtered.filter(
        (def) => def.groupOnlineWorkerCount === 0 || (def.onlineWorkerCount ?? 0) === 0,
      );
    }
    if (sortState) {
      const mult = sortState.dir === 'asc' ? 1 : -1;
      filtered = [...filtered].sort((a, b) => {
        if (sortState.key === 'definitionKey') {
          return (a.definitionKey ?? '').localeCompare(b.definitionKey ?? '') * mult;
        }
        if (sortState.key === 'nextFireAt') {
          return ((a.nextFireAt ?? Number.MAX_SAFE_INTEGER) - (b.nextFireAt ?? Number.MAX_SAFE_INTEGER)) * mult;
        }
        return ((a.lastFireAt ?? 0) - (b.lastFireAt ?? 0)) * mult;
      });
    }
    return filtered;
  }, [rawItems, executionMode, healthFilter, sortState]);

  const pageKeys = useMemo(
    () => items.map((item) => item.definitionKey).filter((key): key is string => Boolean(key)),
    [items],
  );
  const activeSelectedKeys = useMemo(
    () => pageKeys.filter((key) => selectedKeys.has(key)),
    [pageKeys, selectedKeys],
  );
  const allPageSelected = pageKeys.length > 0 && activeSelectedKeys.length === pageKeys.length;
  const somePageSelected = activeSelectedKeys.length > 0 && !allPageSelected;

  useEffect(() => {
    if (selectAllRef.current) {
      selectAllRef.current.indeterminate = somePageSelected;
    }
  }, [somePageSelected]);

  useEffect(() => {
    if (!canWrite && selectedKeys.size > 0) {
      setSelectedKeys(new Set());
    }
  }, [canWrite, selectedKeys.size]);

  const toggleSort = (field: SortField) => {
    setSortState((prev) => nextSortState(prev, field, 'asc'));
  };

  const openDefinitionDetail = (def: JobDefinitionResponse, tab: DefinitionDetailTab = 'overview') => {
    if (!def.definitionKey) return;
    setInspectInitialDef(def);
    setInspectTab(tab);
    setInspectKey(def.definitionKey);
  };

  const openInlineExecution = (execId: string, tab: 'context' | 'logs', fromDefKey?: string | null) => {
    if (fromDefKey) {
      setReturnToInspectKey(fromDefKey);
      setInspectKey(null);
    } else {
      setReturnToInspectKey(null);
    }
    setInlineExecTab(tab);
    setInlineExecId(execId);
  };

  const handleCopyKey = async (key: string) => {
    if (!navigator.clipboard?.writeText) return;
    try {
      await navigator.clipboard.writeText(key);
      notify('success', `已复制定义键 ${key}`);
    } catch {
      notify('error', '复制失败');
    }
  };

  const columns = useMemo(
    () => [
      ...(canWrite
        ? [
            columnHelper.display({
              id: 'select',
              header: () => (
                <input
                  ref={selectAllRef}
                  type="checkbox"
                  checked={allPageSelected}
                  disabled={pageKeys.length === 0}
                  aria-label="全选当前页任务定义"
                  onChange={(e) => {
                    if (e.target.checked) {
                      setSelectedKeys(new Set(pageKeys));
                    } else {
                      setSelectedKeys(new Set());
                    }
                  }}
                  className="size-4 accent-[var(--brand)] cursor-pointer align-middle"
                />
              ),
              cell: (info) => {
                const key = info.row.original.definitionKey;
                if (!key) return null;
                const checked = selectedKeys.has(key);
                return (
                  <input
                    type="checkbox"
                    checked={checked}
                    aria-label={`选择定义 ${key}`}
                    onClick={(e) => e.stopPropagation()}
                    onChange={(e) => {
                      setSelectedKeys((prev) => {
                        const next = new Set(prev);
                        if (e.target.checked) {
                          next.add(key);
                        } else {
                          next.delete(key);
                        }
                        return next;
                      });
                    }}
                    className="size-4 accent-[var(--brand)] cursor-pointer align-middle"
                  />
                );
              },
            }),
          ]
        : []),
      columnHelper.accessor('definitionKey', {
        header: () => (
          <SortableHeaderButton
            label="任务定义"
            active={sortState?.key === 'definitionKey'}
            dir={sortState?.key === 'definitionKey' ? sortState.dir : undefined}
            onToggle={() => toggleSort('definitionKey')}
          />
        ),
        cell: (info) => {
          const def = info.row.original;
          const groupOffline = !def.handlerRegistered && def.groupOnlineWorkerCount === 0;
          const isOrphan = !def.handlerRegistered && !groupOffline;
          const noOnlineWorker = Boolean(def.handlerRegistered) && (def.onlineWorkerCount ?? 0) === 0;
          const displayLabel = def.displayName?.trim() || def.description?.trim() || '';
          const showHandlerSuffix = Boolean(
            def.handlerName &&
              def.handlerName !== def.definitionKey &&
              def.handlerName !== displayLabel,
          );
          const subtitleTitle = [displayLabel, showHandlerSuffix ? def.handlerName : '']
            .filter(Boolean)
            .join(' · ');
          const runningCount = def.runningCount ?? 0;
          const consecutiveFailures = def.consecutiveFailures ?? 0;

          return (
            <div className="min-w-[13rem] max-w-[26rem] space-y-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <button
                  type="button"
                  title={`点击查看 ${def.definitionKey} 详情与最近执行`}
                  onClick={(e) => {
                    e.stopPropagation();
                    openDefinitionDetail(def, 'overview');
                  }}
                  className="truncate text-left font-mono-tabular text-[13px] font-semibold text-[var(--text-primary)] hover:text-[var(--brand)] hover:underline cursor-pointer"
                >
                  {def.definitionKey}
                </button>
                {def.executionMode === 'BROADCAST' && (
                  <Badge tone="info">
                    <Radio className="size-3" aria-hidden="true" />
                    BROADCAST
                  </Badge>
                )}
                {def.executionMode === 'SHARDING' && (
                  <Badge tone="info">
                    <LayoutGrid className="size-3" aria-hidden="true" />
                    <span
                      title={`动态切片 · 并发上限=${def.shardMaxConcurrency ? def.shardMaxConcurrency : '不限'} · FailFast=${def.shardFailFast ? '开' : '关'} · 部分失败Reduce=${def.shardReduceOnPartialFailure ? '开' : '关'}`}
                    >
                      SHARDING
                      {(def.shardMaxConcurrency ?? 0) > 0 ? ` · ≤${def.shardMaxConcurrency}` : ''}
                    </span>
                  </Badge>
                )}
                {def.handlerName === HTTP_JOB_HANDLER_NAME && (
                  <Badge tone="neutral">
                    <Globe className="size-3" aria-hidden="true" />
                    HttpJob
                  </Badge>
                )}
                {runningCount > 0 && (
                  <button
                    type="button"
                    onClick={(e) => {
                      e.stopPropagation();
                      navigate(
                        `/executions?definitionKey=${encodeURIComponent(def.definitionKey ?? '')}&status=RUNNING`,
                      );
                    }}
                    className="inline-flex items-center gap-1 rounded-md border border-sky-500/35 bg-sky-500/12 px-1.5 py-0.5 text-[10px] font-semibold text-sky-700 hover:bg-sky-500/20 dark:text-sky-300 cursor-pointer"
                    title="点击查看正在运行中的实例"
                  >
                    <Activity className="size-3 animate-pulse" aria-hidden="true" />
                    运行中 {runningCount}
                  </button>
                )}
                {consecutiveFailures > 0 && (
                  <Badge tone="danger">
                    连败 {consecutiveFailures}
                  </Badge>
                )}
                {isOrphan && (
                  <Badge tone="danger">
                    <AlertTriangle className="size-3" aria-hidden="true" />
                    处理器未注册
                  </Badge>
                )}
                {groupOffline && (
                  <Badge tone="warn">
                    <AlertTriangle className="size-3" aria-hidden="true" />
                    <span title="当前工作组暂无在线执行节点（可能处于冷启重连或节点未接入状态）">
                      无在线执行节点
                    </span>
                  </Badge>
                )}
                {!isOrphan && !groupOffline && noOnlineWorker && (
                  <Badge tone="warn">
                    <AlertTriangle className="size-3" aria-hidden="true" />
                    无在线节点
                  </Badge>
                )}
              </div>
              {(displayLabel || showHandlerSuffix) && (
                <p title={subtitleTitle} className="truncate text-xs text-[var(--text-secondary)]">
                  {displayLabel || def.handlerName}
                  {displayLabel && showHandlerSuffix && (
                    <>
                      <span className="mx-1.5 text-[var(--border-strong)]">·</span>
                      <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
                        {def.handlerName}
                      </span>
                    </>
                  )}
                </p>
              )}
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
      columnHelper.display({
        id: 'schedule',
        header: '触发计划',
        cell: (info) => {
          const def = info.row.original;
          return (
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-1">
                <Badge tone={def.triggerType === 'CRON' ? 'info' : 'neutral'}>{def.triggerType}</Badge>
                {def.calendarKey && (
                  <Badge tone="warn" className="max-w-[12rem] font-mono-tabular">
                    <CalendarOff className="size-3 shrink-0" aria-hidden="true" />
                    <span title={def.calendarKey} className="truncate">
                      {def.calendarKey}
                    </span>
                  </Badge>
                )}
              </div>
              <p
                title={formatTriggerSummary(def)}
                className="max-w-[14.5rem] truncate font-mono-tabular text-xs text-[var(--text-secondary)]"
              >
                {formatTriggerSummary(def)}
              </p>
            </div>
          );
        },
      }),
      columnHelper.accessor('nextFireAt', {
        header: () => (
          <SortableHeaderButton
            label="下次 / 上次触发"
            active={sortState?.key === 'nextFireAt'}
            dir={sortState?.key === 'nextFireAt' ? sortState.dir : undefined}
            onToggle={() => toggleSort('nextFireAt')}
          />
        ),
        cell: (info) => {
          const def = info.row.original;
          const nextTs = info.getValue();
          const countdown = formatFutureCountdown(nextTs, liveNowMs);
          return (
            <div className="whitespace-nowrap">
              <p className="font-mono-tabular text-xs text-[var(--text-primary)]">{formatEpochMs(nextTs)}</p>
              <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                {countdown ? countdown : def.lastFireAt ? `上次 ${formatRelativeAge(def.lastFireAt, liveNowMs)}` : '—'}
                {countdown && def.lastFireAt ? ` · 上次 ${formatRelativeAge(def.lastFireAt, liveNowMs)}` : ''}
              </p>
            </div>
          );
        },
      }),
      columnHelper.accessor('enabled', {
        header: '状态',
        cell: (info) => {
          const def = info.row.original;
          const isEnabled = Boolean(info.getValue());
          if (!canWrite) {
            return <Badge tone={isEnabled ? 'ok' : 'neutral'}>{isEnabled ? '启用' : '停用'}</Badge>;
          }
          return (
            <div
              className="inline-flex items-center gap-2 whitespace-nowrap"
              onClick={(e) => e.stopPropagation()}
            >
              <Switch
                checked={isEnabled}
                disabled={toggleMutation.isPending && toggleMutation.variables?.key === def.definitionKey}
                ariaLabel={`${isEnabled ? '停用' : '启用'}定义 ${def.definitionKey}`}
                onCheckedChange={(next) => {
                  if (def.definitionKey) {
                    toggleMutation.mutate({ key: def.definitionKey, enable: next });
                  }
                }}
              />
              <span
                className={cn(
                  'text-xs font-medium whitespace-nowrap',
                  isEnabled ? 'text-emerald-600 dark:text-emerald-400' : 'text-[var(--text-muted)]',
                )}
              >
                {isEnabled ? '启用' : '停用'}
              </span>
            </div>
          );
        },
      }),
      columnHelper.display({
        id: 'actions',
        header: '操作',
        cell: (info) => {
          const def = info.row.original;
          const key = def.definitionKey ?? '';
          return (
            <div
              className="inline-flex items-center gap-0.5 whitespace-nowrap"
              onClick={(e) => e.stopPropagation()}
            >
              {canTrigger && (
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  className="px-2"
                  aria-label={`触发 ${key}`}
                  onClick={() => setTriggerTarget(def)}
                >
                  <Play className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                  触发
                </Button>
              )}
              <Button
                type="button"
                size="sm"
                variant="ghost"
                className="px-2"
                aria-label={`查看 ${key} 执行记录`}
                onClick={() => openDefinitionDetail(def, 'executions')}
              >
                <ListChecks className="size-3.5" aria-hidden="true" />
                执行记录
              </Button>
              {canWrite ? (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  className="px-2"
                  aria-label={`编辑 ${key}`}
                  onClick={() => {
                    setCloneSource(null);
                    setEditing(def);
                    setDrawerOpen(true);
                  }}
                >
                  <Pencil className="size-3.5" aria-hidden="true" />
                  编辑
                </Button>
              ) : (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  className="px-2"
                  aria-label={`查看 ${key} 详情`}
                  onClick={() => openDefinitionDetail(def, 'overview')}
                >
                  <Eye className="size-3.5" aria-hidden="true" />
                  详情
                </Button>
              )}
              <RowActionMenu
                ariaLabel={`${key} 更多操作`}
                items={[
                  {
                    key: 'detail',
                    label: '配置概览',
                    icon: <Eye className="size-3.5" />,
                    onSelect: () => openDefinitionDetail(def, 'overview'),
                  },
                  {
                    key: 'revisions',
                    label: '配置修订历史',
                    icon: <History className="size-3.5" />,
                    onSelect: () => setRevisionsTarget(def),
                  },
                  {
                    key: 'full-executions',
                    label: '执行历史页查看全部',
                    icon: <ArrowUpRight className="size-3.5" />,
                    onSelect: () => navigate(`/executions?definitionKey=${encodeURIComponent(key)}`),
                  },
                  {
                    key: 'copy-key',
                    label: '复制定义键',
                    icon: <Copy className="size-3.5" />,
                    onSelect: () => void handleCopyKey(key),
                  },
                  {
                    key: 'clone',
                    label: '克隆为新定义',
                    icon: <CopyPlus className="size-3.5" />,
                    hidden: !canWrite,
                    dividerBefore: true,
                    onSelect: () => {
                      setEditing(null);
                      setCloneSource(def);
                      setDrawerOpen(true);
                    },
                  },
                  {
                    key: 'delete',
                    label: '删除定义',
                    icon: <Trash2 className="size-3.5" />,
                    danger: true,
                    hidden: !canWrite,
                    dividerBefore: true,
                    onSelect: () => setDeleteTarget(def),
                  },
                ]}
              />
            </div>
          );
        },
      }),
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [canWrite, canTrigger, toggleMutation, allPageSelected, pageKeys, selectedKeys, liveNowMs, sortState],
  );

  const table = useReactTable({
    data: items,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  const hasFilters = Boolean(
    keyword || workerGroup || triggerType || executionMode || enabledFilter || healthFilter,
  );

  const resetFilters = () => {
    setKeyword('');
    setWorkerGroup(globalWorkerGroup);
    setTriggerType('');
    setExecutionMode('');
    setEnabledFilter('');
    setHealthFilter('');
    setSortState(null);
    setPage(1);
  };

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 顶部检索与主操作工具条 */}
      <div className="console-card flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <search className="flex flex-wrap items-center gap-2">
          <div className="relative">
            <label htmlFor="filter-keyword" className="visually-hidden">
              关键词搜索
            </label>
            <Search
              className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
              aria-hidden="true"
            />
            <input
              id="filter-keyword"
              type="search"
              value={keyword}
              onChange={(e) => {
                setKeyword(e.target.value);
                setPage(1);
              }}
              placeholder="搜索定义键 / 展示名..."
              className="console-field-input h-8 w-48 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-3 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
            />
          </div>

          <label htmlFor="filter-group" className="visually-hidden">
            工作组筛选
          </label>
          <input
            id="filter-group"
            type="text"
            value={workerGroup}
            onChange={(e) => {
              setWorkerGroup(e.target.value);
              setPage(1);
            }}
            placeholder="工作组"
            className="console-field-input h-8 w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
          />

          <label htmlFor="filter-trigger" className="visually-hidden">
            触发类型筛选
          </label>
          <select
            id="filter-trigger"
            value={triggerType}
            onChange={(e) => {
              setTriggerType(e.target.value);
              setPage(1);
            }}
            className="console-field-input h-8 min-w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            <option value="">全部触发</option>
            <option value="CRON">CRON</option>
            <option value="FIXED_RATE">FIXED_RATE</option>
            <option value="FIXED_DELAY">FIXED_DELAY</option>
            <option value="MANUAL">MANUAL</option>
            <option value="ONE_SHOT">ONE_SHOT</option>
          </select>

          <label htmlFor="filter-mode" className="visually-hidden">
            执行模式筛选
          </label>
          <select
            id="filter-mode"
            value={executionMode}
            onChange={(e) => {
              setExecutionMode(e.target.value as ExecutionMode | '');
              setPage(1);
            }}
            className="console-field-input h-8 min-w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            <option value="">全部模式</option>
            <option value="CLUSTER">CLUSTER</option>
            <option value="BROADCAST">BROADCAST</option>
            <option value="SHARDING">SHARDING</option>
          </select>

          <label htmlFor="filter-enabled" className="visually-hidden">
            启停状态筛选
          </label>
          <select
            id="filter-enabled"
            value={enabledFilter}
            onChange={(e) => {
              setEnabledFilter(e.target.value as '' | 'true' | 'false');
              setPage(1);
            }}
            className="console-field-input h-8 min-w-24 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            <option value="">全部状态</option>
            <option value="true">仅启用</option>
            <option value="false">仅停用</option>
          </select>

          <label htmlFor="filter-health" className="visually-hidden">
            健康度筛选
          </label>
          <select
            id="filter-health"
            value={healthFilter}
            onChange={(e) => {
              setHealthFilter(e.target.value as HealthFilter);
              setPage(1);
            }}
            className="console-field-input h-8 min-w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            <option value="">全部健康度</option>
            <option value="failing">存在连续失败</option>
            <option value="orphan">处理器未注册</option>
            <option value="no-worker">无在线节点</option>
          </select>

          {hasFilters && (
            <Button type="button" variant="ghost" size="sm" onClick={resetFilters}>
              <RotateCcw className="size-3.5" aria-hidden="true" />
              重置
            </Button>
          )}
        </search>

        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant="secondary"
            size="sm"
            onClick={() => void listQuery.refetch()}
            disabled={listQuery.isFetching}
          >
            <RefreshCw
              className={cn('size-3.5', listQuery.isFetching && 'animate-spin')}
              aria-hidden="true"
            />
            刷新
          </Button>
          {canWrite && (
            <Button
              type="button"
              variant="primary"
              size="sm"
              onClick={() => {
                setEditing(null);
                setCloneSource(null);
                setDrawerOpen(true);
              }}
            >
              <Plus className="size-3.5" aria-hidden="true" />
              新建定义
            </Button>
          )}
        </div>
      </div>

      {!canWrite && (
        <div
          role="status"
          className="flex shrink-0 items-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3.5 py-2 text-xs text-[var(--text-secondary)]"
        >
          <Lock className="size-3.5 shrink-0 text-[var(--text-muted)]" aria-hidden="true" />
          <span>
            当前主体处于只读模式（缺少 <code className="font-mono-tabular">ateng-job:definition:write</code>{' '}
            权限），新建、编辑、删除与批量启停已锁定；仍可点击任意任务行查看配置概览与最近执行。
          </span>
        </div>
      )}

      {canWrite && activeSelectedKeys.length > 0 && (
        <div
          role="region"
          aria-label="批量操作栏"
          className="flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-xl border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-4 py-2.5 text-xs"
        >
          <span className="font-medium text-[var(--text-primary)]">
            已选择 <strong className="font-mono-tabular text-[var(--brand)]">{activeSelectedKeys.length}</strong> 条任务定义
          </span>
          <div className="flex flex-wrap items-center gap-2">
            <Button
              type="button"
              size="sm"
              variant="primary"
              disabled={batchToggleMutation.isPending}
              onClick={() => batchToggleMutation.mutate({ keys: activeSelectedKeys, enable: true })}
            >
              <CheckCircle2 className="size-3.5" aria-hidden="true" />
              批量启用
            </Button>
            <Button
              type="button"
              size="sm"
              variant="secondary"
              disabled={batchToggleMutation.isPending}
              onClick={() => batchToggleMutation.mutate({ keys: activeSelectedKeys, enable: false })}
            >
              <PauseCircle className="size-3.5" aria-hidden="true" />
              批量停用
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              disabled={batchToggleMutation.isPending}
              onClick={() => {
                setSelectedKeys(new Set());
                setBatchFailures([]);
              }}
            >
              取消选择
            </Button>
          </div>
        </div>
      )}

      {batchFailures.length > 0 && (
        <div
          role="alert"
          className="flex shrink-0 items-start justify-between gap-3 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200"
        >
          <div className="space-y-1">
            <p className="font-semibold">部分定义批量操作未生效（{batchFailures.length} 项）：</p>
            <ul className="list-disc space-y-0.5 pl-4 font-mono-tabular">
              {batchFailures.map((item) => (
                <li key={`${item.definitionKey}-${item.code}`}>
                  {item.definitionKey}: [{item.code}] {item.message}
                </li>
              ))}
            </ul>
          </div>
          <button
            type="button"
            aria-label="关闭批量失败提示"
            onClick={() => setBatchFailures([])}
            className="shrink-0 rounded p-1 hover:bg-amber-500/20 cursor-pointer"
          >
            <X className="size-3.5" aria-hidden="true" />
          </button>
        </div>
      )}

      {listQuery.isError && (
        <QueryErrorBanner
          title="加载任务定义失败"
          error={listQuery.error}
          retrying={listQuery.isFetching}
          onRetry={() => void listQuery.refetch()}
        />
      )}

      {/* 精密高可读任务定义表（点击行原地展开配置概览 / 最近执行 / 配置修订） */}
      <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
        <TableFetchingBar active={listQuery.isFetching && !listQuery.isLoading} />
        <div
          tabIndex={0}
          role="region"
          aria-label="任务定义列表"
          className="console-table-scroll min-h-0 flex-1 overflow-auto"
        >
          <table className="w-full border-separate border-spacing-0 text-left text-sm">
            <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold tracking-wider text-[var(--text-muted)]">
              {table.getHeaderGroups().map((headerGroup) => (
                <tr key={headerGroup.id}>
                  {headerGroup.headers.map((header) => (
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
              {listQuery.isLoading ? (
                <TableSkeletonRows columns={columns.length} rows={6} label="正在加载任务定义..." />
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={columns.length} className="px-4 py-2">
                    <TableEmptyState
                      title={hasFilters ? '未找到匹配当前筛选条件的任务定义' : '暂无任务定义'}
                      description={
                        hasFilters
                          ? '可尝试放宽关键词、工作组或健康度筛选条件，或一键清空重置。'
                          : '点击「新建定义」配置 Cron / 固定频率 / HttpJob 调度任务。'
                      }
                      actions={
                        <>
                          {hasFilters && (
                            <Button type="button" size="sm" variant="secondary" onClick={resetFilters}>
                              <RotateCcw className="size-3.5" aria-hidden="true" />
                              清空筛选条件
                            </Button>
                          )}
                          {canWrite && (
                            <Button
                              type="button"
                              size="sm"
                              variant="primary"
                              onClick={() => {
                                setEditing(null);
                                setCloneSource(null);
                                setDrawerOpen(true);
                              }}
                            >
                              <Plus className="size-3.5" aria-hidden="true" />
                              创建首个定义
                            </Button>
                          )}
                        </>
                      }
                    />
                  </td>
                </tr>
              ) : (
                table.getRowModel().rows.map((row) => {
                  const groupOffline =
                    !row.original.handlerRegistered && row.original.groupOnlineWorkerCount === 0;
                  const isOrphan = !row.original.handlerRegistered && !groupOffline;
                  return (
                    <tr
                      key={row.id}
                      onClick={() => openDefinitionDetail(row.original, 'overview')}
                      className={cn(
                        'cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/45',
                        isOrphan && 'bg-rose-500/[0.03]',
                        groupOffline && 'bg-amber-500/[0.03]',
                      )}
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
                  );
                })
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* 统一分页底栏（支持每页条数切换） */}
      <PaginationBar
        page={page}
        size={size}
        total={total}
        onPageChange={setPage}
        onSizeChange={(nextSize) => {
          setSize(nextSize);
          setPage(1);
        }}
        extraHint={
          executionMode || healthFilter ? `当前页筛选命中 ${items.length} 条` : undefined
        }
      />

      <DefinitionDetailDrawer
        definitionKey={inspectKey}
        initialDefinition={inspectInitialDef}
        initialTab={inspectTab}
        onOpenChange={(open) => {
          if (!open) {
            setInspectKey(null);
            setInspectInitialDef(null);
          }
        }}
        onTrigger={(def) => setTriggerTarget(def)}
        onEdit={(def) => {
          setCloneSource(null);
          setEditing(def);
          setDrawerOpen(true);
        }}
        onClone={(def) => {
          setEditing(null);
          setCloneSource(def);
          setDrawerOpen(true);
        }}
        onInspectExecution={(execId, tab) => openInlineExecution(execId, tab, inspectKey)}
        onRolledBack={(updated, fromRevisionNo) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          void queryClient.invalidateQueries({ queryKey: ['definition-detail', updated.definitionKey] });
          notify('success', `已回滚 ${updated.definitionKey} 至修订 #${fromRevisionNo}`);
        }}
      />

      <DefinitionFormDrawer
        open={drawerOpen}
        onOpenChange={(open) => {
          setDrawerOpen(open);
          if (!open) {
            setCloneSource(null);
          }
        }}
        editing={editing}
        cloneFrom={cloneSource}
        onSaved={(saved, isNew) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          void queryClient.invalidateQueries({ queryKey: ['definition-detail', saved.definitionKey] });
          notify('success', `${isNew ? '已创建' : '已更新'}任务定义 ${saved.definitionKey}`);
        }}
      />

      <TriggerDefinitionDialog
        target={triggerTarget}
        onOpenChange={(next) => {
          if (!next) setTriggerTarget(null);
        }}
        onTriggered={(exec) => {
          void queryClient.invalidateQueries({ queryKey: ['executions'] });
          void queryClient.invalidateQueries({
            queryKey: ['definition-recent-executions', exec.definitionKey],
          });
          notify('success', `已触发执行实例 ${exec.id}`, {
            action: exec.id
              ? {
                  label: '查看日志',
                  onClick: () => openInlineExecution(exec.id!, 'logs', inspectKey),
                }
              : undefined,
          });
        }}
        onInspectDetail={(execId, tab) => openInlineExecution(execId, tab, inspectKey)}
        onInspectLogs={(execId) => openInlineExecution(execId, 'logs', inspectKey)}
      />

      <DefinitionRevisionsDrawer
        target={revisionsTarget}
        onOpenChange={(next) => {
          if (!next) setRevisionsTarget(null);
        }}
        onRolledBack={(updated, fromRevisionNo) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          void queryClient.invalidateQueries({ queryKey: ['definition-detail', updated.definitionKey] });
          notify('success', `已回滚 ${updated.definitionKey} 至修订 #${fromRevisionNo}`);
        }}
      />

      <DeleteDefinitionDialog
        target={deleteTarget}
        onOpenChange={(next) => {
          if (!next) setDeleteTarget(null);
        }}
        onDeleted={(key) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          if (inspectKey === key) {
            setInspectKey(null);
            setInspectInitialDef(null);
          }
          notify('success', `已删除任务定义 ${key}`);
        }}
      />

      {/* 原地执行详情与实时日志抽屉（关闭时如从任务详情进入可无缝返回任务最近执行列表） */}
      <ExecutionDetailDrawer
        executionId={inlineExecId}
        initialTab={inlineExecTab}
        onOpenChange={(open) => {
          if (!open) {
            setInlineExecId(null);
            if (returnToInspectKey) {
              setInspectTab('executions');
              setInspectKey(returnToInspectKey);
              setReturnToInspectKey(null);
            }
          }
        }}
        onSelectExecution={(nextId, nextTab = 'context') => {
          setInlineExecTab(nextTab);
          setInlineExecId(nextId);
        }}
      />
    </div>
  );
}
