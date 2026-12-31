/**
 * JobDefinition 管理与触发主页面（无溢出精密表格 + 相对倒计时 + 孤儿告警 + 触发直达日志闭环）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import {
  AlertTriangle,
  CalendarOff,
  CheckCircle2,
  ChevronLeft,
  ChevronRight,
  Globe,
  History,
  LayoutGrid,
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
  type JobDefinitionResponse,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { formatEpochMs, formatFutureCountdown, formatTriggerSummary } from '../utils/format';
import { Button } from '../components/ui/Button';
import { Badge } from '../components/ui/Badge';
import { Switch } from '../components/ui/Switch';
import { cn } from '../components/ui/cn';
import { DefinitionFormDrawer } from '../components/definitions/DefinitionFormDrawer';
import { DefinitionRevisionsDrawer } from '../components/definitions/DefinitionRevisionsDrawer';
import { TriggerDefinitionDialog } from '../components/definitions/TriggerDefinitionDialog';
import { DeleteDefinitionDialog } from '../components/definitions/DeleteDefinitionDialog';
import { HTTP_JOB_HANDLER_NAME } from '../utils/httpJobParams';

const columnHelper = createColumnHelper<JobDefinitionResponse>();

export function DefinitionsPage() {
  const { hasPermission, notify } = useConsole();
  const queryClient = useQueryClient();
  const navigate = useNavigate();

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canTrigger = hasPermission(JOB_PERMISSIONS.EXECUTION_TRIGGER);

  const [keyword, setKeyword] = useState('');
  const [workerGroup, setWorkerGroup] = useState('');
  const [triggerType, setTriggerType] = useState('');
  const [enabledFilter, setEnabledFilter] = useState<'' | 'true' | 'false'>('');
  const [page, setPage] = useState(1);
  const size = 20;

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editing, setEditing] = useState<JobDefinitionResponse | null>(null);
  const [revisionsTarget, setRevisionsTarget] = useState<JobDefinitionResponse | null>(null);
  const [triggerTarget, setTriggerTarget] = useState<JobDefinitionResponse | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<JobDefinitionResponse | null>(null);
  const [selectedKeys, setSelectedKeys] = useState<Set<string>>(() => new Set());
  const [batchFailures, setBatchFailures] = useState<BatchFailureItem[]>([]);
  const selectAllRef = useRef<HTMLInputElement>(null);

  const listQuery = useQuery({
    queryKey: ['definitions', keyword, workerGroup, triggerType, enabledFilter, page, size],
    queryFn: () =>
      adminApi.listDefinitions({
        keyword: keyword.trim() || undefined,
        workerGroup: workerGroup.trim() || undefined,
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

  const items = listQuery.data?.items ?? [];
  const total = listQuery.data?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(total / size));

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
        header: '任务定义',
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
          return (
            <div className="min-w-[13rem] max-w-[24rem] space-y-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <span
                  title={def.definitionKey}
                  className="truncate font-mono-tabular text-[13px] font-semibold text-[var(--text-primary)]"
                >
                  {def.definitionKey}
                </span>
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
        header: '下次触发',
        cell: (info) => {
          const ts = info.getValue();
          const countdown = formatFutureCountdown(ts);
          return (
            <div className="whitespace-nowrap">
              <p className="font-mono-tabular text-xs text-[var(--text-primary)]">{formatEpochMs(ts)}</p>
              {countdown && <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">{countdown}</p>}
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
            <div className="inline-flex items-center gap-2 whitespace-nowrap">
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
          return (
            <div className="inline-flex items-center gap-0.5 whitespace-nowrap">
              {canTrigger && (
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  className="px-2"
                  aria-label={`触发 ${def.definitionKey}`}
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
                aria-label={`查看 ${def.definitionKey} 变更历史`}
                onClick={() => setRevisionsTarget(def)}
              >
                <History className="size-3.5" aria-hidden="true" />
                历史
              </Button>
              {canWrite && (
                <>
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className="px-2"
                    aria-label={`编辑 ${def.definitionKey}`}
                    onClick={() => {
                      setEditing(def);
                      setDrawerOpen(true);
                    }}
                  >
                    <Pencil className="size-3.5" aria-hidden="true" />
                    编辑
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className="px-2 hover:bg-rose-500/10"
                    title="删除"
                    aria-label={`删除 ${def.definitionKey}`}
                    onClick={() => setDeleteTarget(def)}
                  >
                    <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                    <span className="visually-hidden">删除</span>
                  </Button>
                </>
              )}
            </div>
          );
        },
      }),
    ],
    [canWrite, canTrigger, toggleMutation, allPageSelected, pageKeys, selectedKeys],
  );

  const table = useReactTable({
    data: items,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  const resetFilters = () => {
    setKeyword('');
    setWorkerGroup('');
    setTriggerType('');
    setEnabledFilter('');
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
              className="console-field-input h-8 w-52 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-3 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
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
            className="console-field-input h-8 min-w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            <option value="">全部触发类型</option>
            <option value="CRON">CRON</option>
            <option value="FIXED_RATE">FIXED_RATE</option>
            <option value="FIXED_DELAY">FIXED_DELAY</option>
            <option value="MANUAL">MANUAL</option>
            <option value="ONE_SHOT">ONE_SHOT</option>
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
            className="console-field-input h-8 min-w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
          >
            <option value="">全部状态</option>
            <option value="true">仅启用</option>
            <option value="false">仅停用</option>
          </select>

          {(keyword || workerGroup || triggerType || enabledFilter) && (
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
            权限），新建、编辑、删除与批量启停已锁定。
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
            <ul className="list-disc pl-4 space-y-0.5 font-mono-tabular">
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
        <div role="alert" className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300">
          加载任务定义失败：{listQuery.error instanceof Error ? listQuery.error.message : '未知错误'}
        </div>
      )}

      {/* 精密高可读任务定义表（固定视口内部滚动 + 粘性表头） */}
      <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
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
              <tr>
                <td colSpan={columns.length} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                  正在加载任务定义...
                </td>
              </tr>
            ) : items.length === 0 ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                  暂无匹配的任务定义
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
                    className={cn(
                      'transition-colors hover:bg-[var(--surface-hover)]/45',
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

      {/* 分页脚（固定底栏，不随列表滚动丢失） */}
      <div className="flex shrink-0 items-center justify-between text-xs text-[var(--text-muted)]">
        <span className="font-mono-tabular">
          共 <strong className="font-semibold text-[var(--text-primary)]">{total}</strong> 条 · 第 {page} / {totalPages} 页
        </span>
        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant="secondary"
            size="sm"
            disabled={page <= 1}
            onClick={() => setPage((p) => Math.max(1, p - 1))}
          >
            <ChevronLeft className="size-3.5" aria-hidden="true" />
            上一页
          </Button>
          <Button
            type="button"
            variant="secondary"
            size="sm"
            disabled={page >= totalPages}
            onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
          >
            下一页
            <ChevronRight className="size-3.5" aria-hidden="true" />
          </Button>
        </div>
      </div>

      <DefinitionFormDrawer
        open={drawerOpen}
        onOpenChange={setDrawerOpen}
        editing={editing}
        onSaved={(saved, isNew) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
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
          notify('success', `已触发执行实例 ${exec.id}`);
        }}
        onInspectLogs={(execId) => {
          navigate(`/executions?executionId=${encodeURIComponent(execId)}&tab=logs`);
        }}
      />

      <DefinitionRevisionsDrawer
        target={revisionsTarget}
        onOpenChange={(next) => {
          if (!next) setRevisionsTarget(null);
        }}
        onRolledBack={(updated, fromRevisionNo) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          notify('success', `已将 ${updated.definitionKey} 追加式回滚至历史版本 #${fromRevisionNo}`);
        }}
      />

      <DeleteDefinitionDialog
        target={deleteTarget}
        onOpenChange={(next) => {
          if (!next) setDeleteTarget(null);
        }}
        onDeleted={(key) => {
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          notify('success', `已删除任务定义 ${key}`);
        }}
      />
    </div>
  );
}
