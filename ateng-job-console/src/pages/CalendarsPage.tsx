/**
 * ExclusionCalendar 业务排除日历管理主页面（支持 4 类规则可视化编排、global 公共域只读隔离与年度节假日批量 JSON 导入导出）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router';
import { keepPreviousData, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  createColumnHelper,
  flexRender,
  getCoreRowModel,
  useReactTable,
} from '@tanstack/react-table';
import {
  CalendarOff,
  Download,
  Eye,
  Globe2,
  Lock,
  Pencil,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  Trash2,
  Upload,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../api/client';
import { JOB_PERMISSIONS, type ExclusionCalendarResponse } from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { useDebouncedValue } from '../hooks/useDebouncedValue';
import { formatEpochMs } from '../utils/format';
import {
  formatCalendarExportFilename,
  summarizeCalendarRules,
} from '../utils/calendarRules';
import { triggerTextFileDownload } from '../utils/logExport';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { PaginationBar } from '../components/ui/PaginationBar';
import {
  QueryErrorBanner,
  TableEmptyState,
  TableFetchingBar,
  TableSkeletonRows,
} from '../components/ui/TableStates';
import { cn } from '../components/ui/cn';
import { CalendarFormDrawer } from '../components/calendars/CalendarFormDrawer';
import { CalendarImportDialog } from '../components/calendars/CalendarImportDialog';
import { DeleteCalendarDialog } from '../components/calendars/DeleteCalendarDialog';

const columnHelper = createColumnHelper<ExclusionCalendarResponse>();

export function CalendarsPage() {
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const { hasPermission, notify, tenantChangeSeq } = useConsole();
  const queryClient = useQueryClient();

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canTenantAdmin = hasPermission(JOB_PERMISSIONS.TENANT_ADMIN);

  const [keyword, setKeyword] = useState(() => searchParams.get('keyword') ?? '');
  const [includeGlobal, setIncludeGlobal] = useState(() => searchParams.get('includeGlobal') !== 'false');
  const [page, setPage] = useState(() => {
    const n = Number(searchParams.get('page'));
    return Number.isInteger(n) && n > 0 ? n : 1;
  });
  const [size, setSize] = useState(() => {
    const n = Number(searchParams.get('size'));
    return Number.isInteger(n) && n > 0 ? n : 20;
  });

  const debouncedKeyword = useDebouncedValue(keyword, 280);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [drawerReadOnly, setDrawerReadOnly] = useState(false);
  const [editing, setEditing] = useState<ExclusionCalendarResponse | null>(null);
  const [importOpen, setImportOpen] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<ExclusionCalendarResponse | null>(null);
  const [exporting, setExporting] = useState(false);

  const prevTenantSeqRef = useRef(tenantChangeSeq);
  useEffect(() => {
    if (prevTenantSeqRef.current !== tenantChangeSeq) {
      prevTenantSeqRef.current = tenantChangeSeq;
      setDrawerOpen(false);
      setEditing(null);
      setImportOpen(false);
      setDeleteTarget(null);
      setPage(1);
    }
  }, [tenantChangeSeq]);

  useEffect(() => {
    const next = new URLSearchParams();
    if (debouncedKeyword.trim()) next.set('keyword', debouncedKeyword.trim());
    if (!includeGlobal) next.set('includeGlobal', 'false');
    if (page > 1) next.set('page', String(page));
    if (size !== 20) next.set('size', String(size));
    if (next.toString() !== searchParams.toString()) {
      setSearchParams(next, { replace: true });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [debouncedKeyword, includeGlobal, page, size]);

  const listQuery = useQuery({
    queryKey: ['calendars', debouncedKeyword.trim(), includeGlobal, page, size],
    queryFn: () =>
      adminApi.listCalendars({
        keyword: debouncedKeyword.trim() || undefined,
        includeGlobal,
        page,
        size,
      }),
    placeholderData: keepPreviousData,
  });

  const handleExport = useCallback(
    async (keys?: string[], includeGlobalOverride?: boolean) => {
      if (exporting) return;
      setExporting(true);
      try {
        const exported = await adminApi.exportCalendars({
          includeGlobal: includeGlobalOverride ?? includeGlobal,
          keys,
        });
        const filename = formatCalendarExportFilename(exported.tenantId, keys);
        triggerTextFileDownload(filename, JSON.stringify(exported, null, 2));
        notify('success', `已导出 ${exported.calendars?.length ?? 0} 条排除日历至 ${filename}`);
      } catch (err) {
        notify('error', err instanceof AdminApiError ? err.message : '导出排除日历失败');
      } finally {
        setExporting(false);
      }
    },
    [exporting, includeGlobal, notify],
  );

  const items = listQuery.data?.items ?? [];
  const total = listQuery.data?.total ?? 0;

  const columns = useMemo(
    () => [
      columnHelper.accessor('calendarKey', {
        header: '日历标识 / 域',
        cell: (info) => {
          const cal = info.row.original;
          const isGlobal = cal.tenantId === 'global';
          return (
            <div className="min-w-0 max-w-[17rem] space-y-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="truncate font-mono-tabular text-[13px] font-semibold text-[var(--text-primary)]">
                  {cal.calendarKey}
                </span>
                {isGlobal ? (
                  <Badge tone="info">
                    <Globe2 className="size-3" aria-hidden="true" />
                    global 公共
                  </Badge>
                ) : (
                  <Badge tone="neutral" className="font-mono-tabular">
                    {cal.tenantId ?? 'default'}
                  </Badge>
                )}
                {cal.readOnly && (
                  <Badge tone="warn">
                    <Lock className="size-3" aria-hidden="true" />
                    只读
                  </Badge>
                )}
              </div>
              <p className="truncate text-xs text-[var(--text-secondary)]">
                {cal.displayName ?? cal.calendarKey}
                {cal.description ? ` · ${cal.description}` : ''}
              </p>
            </div>
          );
        },
      }),
      columnHelper.accessor('zoneId', {
        header: '生效时区',
        cell: (info) => (
          <Badge tone="neutral" className="font-mono-tabular">
            {info.getValue() ?? 'UTC'}
          </Badge>
        ),
      }),
      columnHelper.display({
        id: 'rulesSummary',
        header: '排除规则概览',
        cell: (info) => {
          const rules = info.row.original.rules;
          const dates = rules?.excludedDates ?? [];
          return (
            <div className="space-y-1">
              <p className="text-xs font-medium text-[var(--text-primary)]">
                {summarizeCalendarRules(rules)}
              </p>
              {dates.length > 0 && (
                <p className="max-w-[14rem] truncate font-mono-tabular text-[11px] text-[var(--text-muted)]">
                  示例日期：{dates.slice(0, 3).join(', ')}
                  {dates.length > 3 ? ` 等 ${dates.length} 天` : ''}
                </p>
              )}
            </div>
          );
        },
      }),
      columnHelper.accessor('referencingDefinitionCount', {
        header: '关联定义',
        cell: (info) => {
          const count = info.getValue() ?? 0;
          if (count <= 0) {
            return (
              <Badge tone="neutral" className="font-mono-tabular">
                0 个定义
              </Badge>
            );
          }
          return (
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                navigate('/definitions');
              }}
              title="点击前往任务定义列表查看绑定该日历的调度任务"
              className="cursor-pointer"
            >
              <Badge tone="ok" className="font-mono-tabular hover:ring-1 hover:ring-emerald-500/40">
                {count} 个定义
              </Badge>
            </button>
          );
        },
      }),
      columnHelper.accessor('updatedAt', {
        header: '更新时间 / 版本',
        cell: (info) => {
          const cal = info.row.original;
          return (
            <div className="whitespace-nowrap font-mono-tabular">
              <p className="text-xs text-[var(--text-primary)]">{formatEpochMs(info.getValue())}</p>
              <p className="text-[11px] text-[var(--text-muted)]">
                v{cal.version ?? 0} · {cal.updatedBy ?? 'system'}
              </p>
            </div>
          );
        },
      }),
      columnHelper.display({
        id: 'actions',
        header: '操作',
        cell: (info) => {
          const cal = info.row.original;
          const editable = canWrite && !cal.readOnly;
          return (
            <div
              className="inline-flex items-center gap-1 whitespace-nowrap"
              onClick={(e) => e.stopPropagation()}
            >
              {!editable && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  aria-label={`查看日历 ${cal.calendarKey} 规则详情`}
                  onClick={() => {
                    setEditing(cal);
                    setDrawerReadOnly(true);
                    setDrawerOpen(true);
                  }}
                >
                  <Eye className="size-3.5" aria-hidden="true" />
                  查看
                </Button>
              )}
              <Button
                type="button"
                size="sm"
                variant="ghost"
                aria-label={`导出日历 ${cal.calendarKey}`}
                disabled={exporting}
                onClick={() =>
                  cal.calendarKey &&
                  void handleExport([cal.calendarKey], cal.tenantId === 'global' ? true : includeGlobal)
                }
              >
                <Download className="size-3.5" aria-hidden="true" />
                导出
              </Button>
              {editable && (
                <>
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    aria-label={`编辑日历 ${cal.calendarKey}`}
                    onClick={() => {
                      setEditing(cal);
                      setDrawerReadOnly(false);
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
                    aria-label={`删除日历 ${cal.calendarKey}`}
                    onClick={() => setDeleteTarget(cal)}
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
    ],
    [canWrite, exporting, handleExport, includeGlobal],
  );

  const table = useReactTable({
    data: items,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      <div className="console-card flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <search className="flex flex-wrap items-center gap-3">
          <div className="relative">
            <label htmlFor="cal-filter-keyword" className="visually-hidden">
              搜索排除日历
            </label>
            <Search
              className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
              aria-hidden="true"
            />
            <input
              id="cal-filter-keyword"
              type="search"
              value={keyword}
              onChange={(e) => {
                setKeyword(e.target.value);
                setPage(1);
              }}
              placeholder="搜索日历键 / 展示名..."
              className="console-field-input h-8 w-56 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-3 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
            />
          </div>

          <label className="inline-flex items-center gap-1.5 text-xs text-[var(--text-secondary)] cursor-pointer">
            <input
              type="checkbox"
              checked={includeGlobal}
              onChange={(e) => {
                setIncludeGlobal(e.target.checked);
                setPage(1);
              }}
              className="size-3.5 accent-[var(--brand)]"
            />
            包含平台公共日历 (global)
          </label>
        </search>

        <div className="flex flex-wrap items-center gap-2">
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
          <Button
            type="button"
            variant="secondary"
            size="sm"
            disabled={exporting || items.length === 0}
            onClick={() => void handleExport()}
          >
            <Download className="size-3.5" aria-hidden="true" />
            导出 JSON
          </Button>
          {canWrite && (
            <>
              <Button
                type="button"
                variant="secondary"
                size="sm"
                onClick={() => setImportOpen(true)}
              >
                <Upload className="size-3.5" aria-hidden="true" />
                批量导入
              </Button>
              <Button
                type="button"
                variant="primary"
                size="sm"
                onClick={() => {
                  setEditing(null);
                  setDrawerReadOnly(false);
                  setDrawerOpen(true);
                }}
              >
                <Plus className="size-3.5" aria-hidden="true" />
                新建日历
              </Button>
            </>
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
            权限），新建、编辑、删除与导入已锁定。
          </span>
        </div>
      )}

      {listQuery.isError && (
        <QueryErrorBanner
          title="加载排除日历失败"
          error={listQuery.error}
          retrying={listQuery.isFetching}
          onRetry={() => void listQuery.refetch()}
        />
      )}

      <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
        <TableFetchingBar active={listQuery.isFetching && !listQuery.isLoading} />
        <div
          tabIndex={0}
          role="region"
          aria-label="排除日历列表"
          className="console-table-scroll flex min-h-0 flex-1 flex-col overflow-auto"
        >
          <table className="w-full shrink-0 border-separate border-spacing-0 text-left text-sm">
            <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold tracking-wider text-[var(--text-muted)]">
              {table.getHeaderGroups().map((hg) => (
                <tr key={hg.id}>
                  {hg.headers.map((header) => (
                    <th
                      key={header.id}
                      scope="col"
                      className="border-b border-[var(--border-subtle)] px-3 py-3 whitespace-nowrap last:text-right"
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
                <TableSkeletonRows columns={columns.length} rows={5} label="正在加载排除日历..." />
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={columns.length} className="px-4 py-2">
                    <TableEmptyState
                      icon={<CalendarOff className="size-5 opacity-75" aria-hidden="true" />}
                      title={keyword.trim() ? '未找到匹配的排除日历' : '暂无排除日历'}
                      description={
                        keyword.trim()
                          ? '可调整搜索关键词或勾选「包含平台公共日历 (global)」查看公共节假日配置。'
                          : '点击「新建日历」或「批量导入」配置法定节假日、封网区间与每日维护时段。'
                      }
                      actions={
                        <>
                          {keyword.trim() && (
                            <Button
                              type="button"
                              size="sm"
                              variant="secondary"
                              onClick={() => {
                                setKeyword('');
                                setIncludeGlobal(true);
                                setPage(1);
                              }}
                            >
                              <RotateCcw className="size-3.5" aria-hidden="true" />
                              清空筛选
                            </Button>
                          )}
                          {canWrite && (
                            <>
                              <Button
                                type="button"
                                size="sm"
                                variant="secondary"
                                onClick={() => setImportOpen(true)}
                              >
                                <Upload className="size-3.5" aria-hidden="true" />
                                批量导入
                              </Button>
                              <Button
                                type="button"
                                size="sm"
                                variant="primary"
                                onClick={() => {
                                  setEditing(null);
                                  setDrawerReadOnly(false);
                                  setDrawerOpen(true);
                                }}
                              >
                                <Plus className="size-3.5" aria-hidden="true" />
                                创建首个日历
                              </Button>
                            </>
                          )}
                        </>
                      }
                    />
                  </td>
                </tr>
              ) : (
                table.getRowModel().rows.map((row) => {
                  const cal = row.original;
                  const editable = canWrite && !cal.readOnly;
                  return (
                    <tr
                      key={cal.id ?? `${cal.tenantId}:${cal.calendarKey}`}
                      onClick={() => {
                        setEditing(cal);
                        setDrawerReadOnly(!editable);
                        setDrawerOpen(true);
                      }}
                      className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/45"
                    >
                      {row.getVisibleCells().map((cell) => (
                        <td
                          key={cell.id}
                          className="border-b border-[var(--border-subtle)] px-3 py-3.5 align-middle last:text-right"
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

      <CalendarFormDrawer
        open={drawerOpen}
        onOpenChange={setDrawerOpen}
        editing={editing}
        canTenantAdmin={canTenantAdmin}
        readOnly={drawerReadOnly}
        onSaved={(saved, isNew) => {
          void queryClient.invalidateQueries({ queryKey: ['calendars'] });
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          notify('success', `${isNew ? '已创建' : '已更新'}排除日历 ${saved.calendarKey}`);
        }}
      />

      <CalendarImportDialog
        open={importOpen}
        onOpenChange={setImportOpen}
        canTenantAdmin={canTenantAdmin}
        onImported={(res) => {
          void queryClient.invalidateQueries({ queryKey: ['calendars'] });
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          notify(
            'success',
            `导入完成：新增 ${res.created ?? 0} 条，更新 ${res.updated ?? 0} 条，跳过 ${res.skipped ?? 0} 条`,
          );
        }}
      />

      <DeleteCalendarDialog
        target={deleteTarget}
        onOpenChange={(next) => {
          if (!next) setDeleteTarget(null);
        }}
        onDeleted={(key) => {
          void queryClient.invalidateQueries({ queryKey: ['calendars'] });
          void queryClient.invalidateQueries({ queryKey: ['definitions'] });
          notify('success', `已删除排除日历 ${key}`);
        }}
      />
    </div>
  );
}
