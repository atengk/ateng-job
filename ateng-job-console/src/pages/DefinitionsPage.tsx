/**
 * JobDefinition 管理与触发主页面（TanStack Table + 权限感知显隐 + 孤儿处理器告警）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useMemo, useState } from 'react';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import {
  AlertTriangle,
  Pencil,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Trash2,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../api/client';
import { JOB_PERMISSIONS, type JobDefinitionResponse } from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { formatEpochMs, formatTriggerSummary } from '../utils/format';
import { Button } from '../components/ui/Button';
import { Badge } from '../components/ui/Badge';
import { Switch } from '../components/ui/Switch';
import { DefinitionFormDrawer } from '../components/definitions/DefinitionFormDrawer';
import { TriggerDefinitionDialog } from '../components/definitions/TriggerDefinitionDialog';
import { DeleteDefinitionDialog } from '../components/definitions/DeleteDefinitionDialog';

const columnHelper = createColumnHelper<JobDefinitionResponse>();

export function DefinitionsPage() {
  const { hasPermission, notify } = useConsole();
  const queryClient = useQueryClient();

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
  const [triggerTarget, setTriggerTarget] = useState<JobDefinitionResponse | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<JobDefinitionResponse | null>(null);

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
      notify(
        'success',
        `定义 ${updated.definitionKey} 已${updated.enabled ? '启用' : '停用'}`,
      );
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '切换启停状态失败');
    },
  });

  const columns = useMemo(
    () => [
      columnHelper.accessor('definitionKey', {
        header: '任务定义',
        cell: (info) => {
          const def = info.row.original;
          const isOrphan = !def.handlerRegistered;
          const noOnlineWorker = Boolean(def.handlerRegistered) && (def.onlineWorkerCount ?? 0) === 0;
          return (
            <div className="min-w-48 space-y-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="font-mono-tabular font-medium text-[var(--text-primary)]">
                  {def.definitionKey}
                </span>
                {isOrphan && (
                  <Badge tone="danger">
                    <AlertTriangle className="size-3" aria-hidden="true" />
                    处理器未注册
                  </Badge>
                )}
                {!isOrphan && noOnlineWorker && (
                  <Badge tone="warn">
                    <AlertTriangle className="size-3" aria-hidden="true" />
                    无在线节点
                  </Badge>
                )}
              </div>
              <p className="truncate text-xs text-[var(--text-secondary)]">
                {def.displayName ?? def.definitionKey}
                <span className="mx-1.5 text-[var(--text-muted)]">·</span>
                <span className="font-mono-tabular text-[var(--text-muted)]">{def.handlerName}</span>
              </p>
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
            <div className="space-y-0.5">
              <Badge tone="info">{def.triggerType}</Badge>
              <p className="font-mono-tabular text-xs text-[var(--text-secondary)] whitespace-nowrap">
                {formatTriggerSummary(def)}
              </p>
            </div>
          );
        },
      }),
      columnHelper.accessor('nextFireAt', {
        header: '下次触发',
        cell: (info) => (
          <span className="font-mono-tabular text-xs text-[var(--text-secondary)] whitespace-nowrap">
            {formatEpochMs(info.getValue())}
          </span>
        ),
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
            <div className="flex items-center gap-2">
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
              <span className="text-xs text-[var(--text-secondary)]">
                {isEnabled ? '启用' : '停用'}
              </span>
            </div>
          );
        },
      }),
      ...(canTrigger || canWrite
        ? [
            columnHelper.display({
              id: 'actions',
              header: '操作',
              cell: (info) => {
                const def = info.row.original;
                return (
                  <div className="flex items-center gap-1 whitespace-nowrap">
                    {canTrigger && (
                      <Button
                        type="button"
                        size="sm"
                        variant="secondary"
                        aria-label={`触发 ${def.definitionKey}`}
                        onClick={() => setTriggerTarget(def)}
                      >
                        <Play className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                        触发
                      </Button>
                    )}
                    {canWrite && (
                      <>
                        <Button
                          type="button"
                          size="sm"
                          variant="ghost"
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
                          aria-label={`删除 ${def.definitionKey}`}
                          onClick={() => setDeleteTarget(def)}
                        >
                          <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                          删除
                        </Button>
                      </>
                    )}
                  </div>
                );
              },
            }),
          ]
        : []),
    ],
    [canWrite, canTrigger, toggleMutation],
  );

  const items = listQuery.data?.items ?? [];
  const total = listQuery.data?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(total / size));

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
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <search className="flex flex-wrap items-center gap-2">
          <label htmlFor="filter-keyword" className="visually-hidden">
            关键词搜索
          </label>
          <input
            id="filter-keyword"
            type="search"
            value={keyword}
            onChange={(e) => {
              setKeyword(e.target.value);
              setPage(1);
            }}
            placeholder="搜索定义键 / 展示名..."
            className="h-9 w-56 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)] px-3 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
          />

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
            className="h-9 w-32 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)] px-3 text-sm font-mono-tabular text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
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
            className="h-9 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-sm text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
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
            className="h-9 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-sm text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
          >
            <option value="">全部状态</option>
            <option value="true">仅启用</option>
            <option value="false">仅停用</option>
          </select>

          <Button type="button" variant="ghost" size="sm" onClick={resetFilters}>
            <RotateCcw className="size-3.5" aria-hidden="true" />
            重置
          </Button>
        </search>

        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant="secondary"
            size="sm"
            onClick={() => void listQuery.refetch()}
            disabled={listQuery.isFetching}
          >
            <RefreshCw className={`size-3.5 ${listQuery.isFetching ? 'animate-spin' : ''}`} aria-hidden="true" />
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

      {listQuery.isError && (
        <div role="alert" className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300">
          加载任务定义失败：{listQuery.error instanceof Error ? listQuery.error.message : '未知错误'}
        </div>
      )}

      <div
        tabIndex={0}
        role="region"
        aria-label="任务定义列表"
        className="overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]"
      >
        <table className="w-full border-separate border-spacing-0 text-left text-sm">
          <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-xs font-medium text-[var(--text-secondary)]">
            {table.getHeaderGroups().map((headerGroup) => (
              <tr key={headerGroup.id}>
                {headerGroup.headers.map((header) => (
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
            {listQuery.isLoading ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-12 text-center text-sm text-[var(--text-muted)]">
                  正在加载任务定义...
                </td>
              </tr>
            ) : items.length === 0 ? (
              <tr>
                <td colSpan={columns.length} className="px-4 py-12 text-center text-sm text-[var(--text-muted)]">
                  暂无匹配的任务定义
                </td>
              </tr>
            ) : (
              table.getRowModel().rows.map((row) => (
                <tr
                  key={row.id}
                  className="transition-colors hover:bg-[var(--surface-hover)]/45"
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

      <div className="flex items-center justify-between text-xs text-[var(--text-secondary)]">
        <span className="font-mono-tabular">
          共 {total} 条 · 第 {page} / {totalPages} 页
        </span>
        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant="secondary"
            size="sm"
            disabled={page <= 1}
            onClick={() => setPage((p) => Math.max(1, p - 1))}
          >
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
