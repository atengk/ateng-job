/**
 * 「工作流编排（WorkflowsPage）」主视图：聚合工作流定义管理（CRUD / 启停 / 修订回滚 / 懒加载画布编排）
 * 与运行记录追踪（列表筛选 / 可视化节点状态着色 / 实时日志钻取 / 断点续跑）。
 *
 * <p>主流程概览：1) 顶部双标签切换「工作流定义」与「运行记录」，支持 URL 查询参数 ?tab=runs&runId=... 深链；
 * 2) 工作流定义视图严格按 ateng-job:definition:write 与 execution:trigger 权限裁剪操作按钮；
 * 3) 运行记录视图支持按 workflowKey / status / bizKey 筛选、一键查看可视化 DAG 运行追踪抽屉与断点续跑。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useState } from 'react';
import { useSearchParams } from 'react-router';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  ChevronLeft,
  ChevronRight,
  Eye,
  GitBranch,
  History,
  Lock,
  Pencil,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  Trash2,
  Workflow,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../api/client';
import {
  JOB_PERMISSIONS,
  type WorkflowDefinitionResponse,
  type WorkflowRunStatus,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import {
  formatEpochMs,
  formatExecutionDuration,
  formatFutureCountdown,
  formatShortId,
  formatTriggerSummary,
} from '../utils/format';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { cn } from '../components/ui/cn';
import { Dialog } from '../components/ui/Dialog';
import { Switch } from '../components/ui/Switch';
import { WorkflowEditorModal } from '../components/workflows/WorkflowEditorModal';
import { WorkflowRevisionsDrawer } from '../components/workflows/WorkflowRevisionsDrawer';
import { WorkflowRunDrawer } from '../components/workflows/WorkflowRunDrawer';
import { WorkflowTriggerDialog } from '../components/workflows/WorkflowTriggerDialog';
import { WORKFLOW_RUN_STATUS_META } from '../components/workflows/workflowStatusMeta';

// ===== 筛选常量与主组件 =====

const RUN_STATUS_OPTIONS: WorkflowRunStatus[] = [
  'PENDING',
  'RUNNING',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'DISCARDED',
];

export function WorkflowsPage() {
  const { hasPermission, notify } = useConsole();
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canTrigger = hasPermission(JOB_PERMISSIONS.EXECUTION_TRIGGER);

  const [activeTab, setActiveTab] = useState<'definitions' | 'runs'>(() =>
    searchParams.get('tab') === 'runs' || searchParams.get('runId') ? 'runs' : 'definitions',
  );

  // 定义列表筛选与分页状态
  const [defKeyword, setDefKeyword] = useState('');
  const [defTriggerType, setDefTriggerType] = useState('');
  const [defEnabled, setDefEnabled] = useState<'' | 'true' | 'false'>('');
  const [defPage, setDefPage] = useState(1);

  // 运行记录筛选与分页状态
  const [runWfKey, setRunWfKey] = useState(() => searchParams.get('workflowKey') ?? '');
  const [runStatus, setRunStatus] = useState<WorkflowRunStatus | ''>('');
  const [runBizKey, setRunBizKey] = useState('');
  const [runPage, setRunPage] = useState(1);

  // 弹窗与抽屉状态
  const [editorOpen, setEditorOpen] = useState(false);
  const [editingWorkflow, setEditingWorkflow] = useState<WorkflowDefinitionResponse | null>(null);
  const [revisionsTarget, setRevisionsTarget] = useState<WorkflowDefinitionResponse | null>(null);
  const [triggerTarget, setTriggerTarget] = useState<WorkflowDefinitionResponse | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<WorkflowDefinitionResponse | null>(null);
  const [deleteError, setDeleteError] = useState<string | null>(null);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(() => searchParams.get('runId'));
  const [pendingToggleKeys, setPendingToggleKeys] = useState<Set<string>>(() => new Set());

  useEffect(() => {
    const qRunId = searchParams.get('runId');
    const qTab = searchParams.get('tab');
    const qWfKey = searchParams.get('workflowKey');
    if (qWfKey !== null) {
      setRunWfKey(qWfKey);
    }
    if (qRunId) {
      setActiveTab('runs');
      setSelectedRunId(qRunId);
    } else if (qTab === 'runs' || qTab === 'definitions') {
      setActiveTab(qTab);
    }
  }, [searchParams]);

  const switchTab = (nextTab: 'definitions' | 'runs', nextWorkflowKey?: string) => {
    setActiveTab(nextTab);
    const next = new URLSearchParams(searchParams);
    if (nextTab === 'runs') {
      next.set('tab', 'runs');
      if (nextWorkflowKey !== undefined) {
        if (nextWorkflowKey) {
          next.set('workflowKey', nextWorkflowKey);
        } else {
          next.delete('workflowKey');
        }
      }
    } else {
      next.delete('tab');
      next.delete('runId');
      next.delete('workflowKey');
    }
    setSearchParams(next, { replace: true });
  };

  // ===== 数据查询与写操作变更 =====

  const workflowsQuery = useQuery({
    queryKey: ['workflows', defKeyword, defTriggerType, defEnabled, defPage],
    queryFn: () =>
      adminApi.listWorkflows({
        keyword: defKeyword.trim() || undefined,
        triggerType: defTriggerType || undefined,
        enabled: defEnabled === '' ? '' : defEnabled === 'true',
        page: defPage,
        size: 20,
      }),
    enabled: activeTab === 'definitions',
    placeholderData: keepPreviousData,
  });

  const runsQuery = useQuery({
    queryKey: ['workflow-runs', runWfKey, runStatus, runBizKey, runPage],
    queryFn: () =>
      adminApi.listWorkflowRuns({
        workflowKey: runWfKey.trim() || undefined,
        status: runStatus,
        bizKey: runBizKey.trim() || undefined,
        page: runPage,
        size: 20,
      }),
    enabled: activeTab === 'runs',
    placeholderData: keepPreviousData,
  });

  const toggleMutation = useMutation({
    mutationFn: ({ key, enable }: { key: string; enable: boolean }) =>
      enable ? adminApi.enableWorkflow(key) : adminApi.disableWorkflow(key),
    onMutate: ({ key }) => {
      setPendingToggleKeys((prev) => {
        const next = new Set(prev);
        next.add(key);
        return next;
      });
    },
    onSuccess: (updated) => {
      void queryClient.invalidateQueries({ queryKey: ['workflows'] });
      notify('success', `工作流 ${updated.workflowKey} 已${updated.enabled ? '启用' : '停用'}`);
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '切换工作流启停状态失败');
    },
    onSettled: (_data, _err, vars) => {
      setPendingToggleKeys((prev) => {
        if (!prev.has(vars.key)) return prev;
        const next = new Set(prev);
        next.delete(vars.key);
        return next;
      });
    },
  });

  const deleteMutation = useMutation({
    mutationFn: (key: string) => adminApi.deleteWorkflow(key),
    onSuccess: (_void, key) => {
      void queryClient.invalidateQueries({ queryKey: ['workflows'] });
      setDeleteTarget(null);
      setDeleteError(null);
      notify('success', `已删除工作流定义 ${key}`);
    },
    onError: (err) => {
      setDeleteError(err instanceof AdminApiError ? err.message : '删除工作流定义失败');
    },
  });

  const defItems = workflowsQuery.data?.items ?? [];
  const defTotal = workflowsQuery.data?.total ?? 0;
  const defTotalPages = Math.max(1, Math.ceil(defTotal / 20));

  const runItems = runsQuery.data?.items ?? [];
  const runTotal = runsQuery.data?.total ?? 0;
  const runTotalPages = Math.max(1, Math.ceil(runTotal / 20));

  const handleCloseRunDrawer = () => {
    setSelectedRunId(null);
    if (searchParams.has('runId')) {
      const next = new URLSearchParams(searchParams);
      next.delete('runId');
      setSearchParams(next, { replace: true });
    }
  };

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 顶部视图切换与主操作条 */}
      <div className="console-card flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <div
          role="tablist"
          aria-label="工作流视图切换"
          className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-0.5"
        >
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'definitions'}
            onClick={() => switchTab('definitions')}
            className={cn(
              'inline-flex h-8 cursor-pointer items-center gap-1.5 rounded-md px-3 text-xs font-medium transition-colors',
              activeTab === 'definitions'
                ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs ring-1 ring-[var(--border-subtle)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <Workflow className="size-3.5" aria-hidden="true" />
            工作流定义
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'runs'}
            onClick={() => switchTab('runs')}
            className={cn(
              'inline-flex h-8 cursor-pointer items-center gap-1.5 rounded-md px-3 text-xs font-medium transition-colors',
              activeTab === 'runs'
                ? 'bg-[var(--surface-panel)] text-[var(--brand)] shadow-xs ring-1 ring-[var(--border-subtle)]'
                : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
            )}
          >
            <GitBranch className="size-3.5" aria-hidden="true" />
            运行记录
          </button>
        </div>

        <div className="flex items-center gap-2">
          <Button
            type="button"
            size="sm"
            variant="secondary"
            onClick={() =>
              void (activeTab === 'definitions' ? workflowsQuery.refetch() : runsQuery.refetch())
            }
            disabled={activeTab === 'definitions' ? workflowsQuery.isFetching : runsQuery.isFetching}
          >
            <RefreshCw
              className={cn(
                'size-3.5',
                (activeTab === 'definitions' ? workflowsQuery.isFetching : runsQuery.isFetching) &&
                  'animate-spin',
              )}
              aria-hidden="true"
            />
            刷新
          </Button>
          {activeTab === 'definitions' && canWrite && (
            <Button
              type="button"
              size="sm"
              variant="primary"
              onClick={() => {
                setEditingWorkflow(null);
                setEditorOpen(true);
              }}
            >
              <Plus className="size-3.5" aria-hidden="true" />
              新建工作流
            </Button>
          )}
        </div>
      </div>

      {activeTab === 'definitions' ? (
        <>
          {/* 工作流定义筛选条 */}
          <div className="console-card flex shrink-0 flex-wrap items-center gap-2 rounded-2xl px-4 py-2.5">
            <search className="flex flex-wrap items-center gap-2">
              <div className="relative">
                <label htmlFor="wf-filter-keyword" className="visually-hidden">
                  搜索工作流关键词
                </label>
                <Search
                  className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
                  aria-hidden="true"
                />
                <input
                  id="wf-filter-keyword"
                  type="search"
                  value={defKeyword}
                  onChange={(e) => {
                    setDefKeyword(e.target.value);
                    setDefPage(1);
                  }}
                  placeholder="搜索工作流键 / 名称..."
                  className="console-field-input h-8 w-52 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-3 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
                />
              </div>

              <select
                aria-label="按触发类型筛选工作流"
                value={defTriggerType}
                onChange={(e) => {
                  setDefTriggerType(e.target.value);
                  setDefPage(1);
                }}
                className="console-field-input h-8 min-w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
              >
                <option value="">全部触发类型</option>
                <option value="MANUAL">MANUAL</option>
                <option value="CRON">CRON</option>
              </select>

              <select
                aria-label="按启停状态筛选工作流"
                value={defEnabled}
                onChange={(e) => {
                  setDefEnabled(e.target.value as '' | 'true' | 'false');
                  setDefPage(1);
                }}
                className="console-field-input h-8 min-w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
              >
                <option value="">全部状态</option>
                <option value="true">仅启用</option>
                <option value="false">仅停用</option>
              </select>

              {(defKeyword || defTriggerType || defEnabled) && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  onClick={() => {
                    setDefKeyword('');
                    setDefTriggerType('');
                    setDefEnabled('');
                    setDefPage(1);
                  }}
                >
                  <RotateCcw className="size-3.5" aria-hidden="true" />
                  重置
                </Button>
              )}
            </search>
          </div>

          {!canWrite && (
            <div
              role="status"
              className="flex shrink-0 items-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3.5 py-2 text-xs text-[var(--text-secondary)]"
            >
              <Lock className="size-3.5 shrink-0 text-[var(--text-muted)]" aria-hidden="true" />
              <span>
                当前主体缺少 <code className="font-mono-tabular">ateng-job:definition:write</code> 权限，工作流新建、编排编辑、删除与启停已锁定。
              </span>
            </div>
          )}

          {workflowsQuery.isError && (
            <div role="alert" className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300">
              加载工作流定义失败：{workflowsQuery.error instanceof Error ? workflowsQuery.error.message : '未知错误'}
            </div>
          )}

          {/* 工作流定义列表 */}
          <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
            <div
              tabIndex={0}
              role="region"
              aria-label="工作流定义列表"
              className="console-table-scroll min-h-0 flex-1 overflow-auto"
            >
              <table className="w-full border-separate border-spacing-0 text-left text-sm">
                <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                  <tr>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-3 whitespace-nowrap">工作流定义</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">DAG 规模 / 工作组</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">触发计划</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">下次触发</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">状态</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-3 text-right whitespace-nowrap">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {workflowsQuery.isLoading ? (
                    <tr>
                      <td colSpan={6} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                        正在加载工作流定义...
                      </td>
                    </tr>
                  ) : defItems.length === 0 ? (
                    <tr>
                      <td colSpan={6} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                        暂无工作流定义，点击右上角「新建工作流」打开 DAG 可视化编排画布
                      </td>
                    </tr>
                  ) : (
                    defItems.map((wf) => {
                      const isEnabled = Boolean(wf.enabled);
                      const nodeCount = wf.dag?.nodes?.length ?? 0;
                      const edgeCount = wf.dag?.edges?.length ?? 0;
                      const countdown = formatFutureCountdown(wf.nextFireAt);
                      return (
                        <tr
                          key={wf.id ?? wf.workflowKey}
                          className="transition-colors hover:bg-[var(--surface-hover)]/45"
                        >
                          <td className="border-b border-[var(--border-subtle)] px-3 py-3.5 align-middle">
                            <div className="min-w-0 max-w-xs space-y-1">
                              <div className="flex flex-wrap items-center gap-1.5">
                                <span className="truncate font-mono-tabular text-[13px] font-semibold text-[var(--text-primary)]">
                                  {wf.workflowKey}
                                </span>
                                <Badge tone="neutral">{wf.failurePolicy ?? 'FAIL_FAST'}</Badge>
                              </div>
                              <p className="truncate text-xs text-[var(--text-secondary)]">
                                {wf.displayName ?? wf.workflowKey}
                              </p>
                            </div>
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle">
                            <div className="space-y-1">
                              <p className="font-mono-tabular text-xs text-[var(--text-primary)]">
                                {nodeCount} 节点 · {edgeCount} 边
                              </p>
                              <div className="flex flex-wrap gap-1">
                                {(wf.referencedWorkerGroups ?? []).map((wg) => (
                                  <Badge key={wg} tone="neutral" className="font-mono-tabular">
                                    {wg}
                                  </Badge>
                                ))}
                              </div>
                            </div>
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle">
                            <div className="space-y-1">
                              <Badge tone={wf.triggerType === 'CRON' ? 'info' : 'neutral'}>
                                {wf.triggerType}
                              </Badge>
                              <p className="max-w-44 truncate font-mono-tabular text-xs text-[var(--text-secondary)]">
                                {formatTriggerSummary(wf)}
                              </p>
                            </div>
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle whitespace-nowrap">
                            <p className="font-mono-tabular text-xs text-[var(--text-primary)]">
                              {formatEpochMs(wf.nextFireAt)}
                            </p>
                            {countdown && <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">{countdown}</p>}
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle whitespace-nowrap">
                            {canWrite ? (
                              <div className="inline-flex items-center gap-2">
                                <Switch
                                  checked={isEnabled}
                                  disabled={Boolean(wf.workflowKey && pendingToggleKeys.has(wf.workflowKey))}
                                  ariaLabel={`${isEnabled ? '停用' : '启用'}工作流 ${wf.workflowKey}`}
                                  onCheckedChange={(next) => {
                                    if (wf.workflowKey) {
                                      toggleMutation.mutate({ key: wf.workflowKey, enable: next });
                                    }
                                  }}
                                />
                                <span
                                  className={cn(
                                    'text-xs font-medium',
                                    isEnabled ? 'text-emerald-600 dark:text-emerald-400' : 'text-[var(--text-muted)]',
                                  )}
                                >
                                  {isEnabled ? '启用' : '停用'}
                                </span>
                              </div>
                            ) : (
                              <Badge tone={isEnabled ? 'ok' : 'neutral'}>{isEnabled ? '启用' : '停用'}</Badge>
                            )}
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-3 py-3.5 text-right align-middle whitespace-nowrap">
                            <div className="inline-flex items-center gap-0.5">
                              {canTrigger && (
                                <Button
                                  type="button"
                                  size="sm"
                                  variant="secondary"
                                  className="px-2"
                                  aria-label={`触发工作流 ${wf.workflowKey}`}
                                  onClick={() => setTriggerTarget(wf)}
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
                                aria-label={`查看工作流 ${wf.workflowKey} 运行记录`}
                                onClick={() => {
                                  const key = wf.workflowKey ?? '';
                                  setRunWfKey(key);
                                  setRunPage(1);
                                  switchTab('runs', key);
                                }}
                              >
                                <GitBranch className="size-3.5" aria-hidden="true" />
                                运行
                              </Button>
                              <Button
                                type="button"
                                size="sm"
                                variant="ghost"
                                className="px-2"
                                aria-label={`查看工作流 ${wf.workflowKey} 变更历史`}
                                onClick={() => setRevisionsTarget(wf)}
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
                                    aria-label={`编排编辑 ${wf.workflowKey}`}
                                    onClick={() => {
                                      setEditingWorkflow(wf);
                                      setEditorOpen(true);
                                    }}
                                  >
                                    <Pencil className="size-3.5" aria-hidden="true" />
                                    编排
                                  </Button>
                                  <Button
                                    type="button"
                                    size="sm"
                                    variant="ghost"
                                    className="px-2 hover:bg-rose-500/10"
                                    aria-label={`删除工作流 ${wf.workflowKey}`}
                                    onClick={() => {
                                      setDeleteError(null);
                                      setDeleteTarget(wf);
                                    }}
                                  >
                                    <Trash2 className="size-3.5 text-[var(--status-danger)]" aria-hidden="true" />
                                  </Button>
                                </>
                              )}
                            </div>
                          </td>
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
            </div>
          </div>

          {/* 定义分页底栏 */}
          <div className="flex shrink-0 items-center justify-between text-xs text-[var(--text-muted)]">
            <span className="font-mono-tabular">
              共 <strong className="font-semibold text-[var(--text-primary)]">{defTotal}</strong> 条 · 第 {defPage} / {defTotalPages} 页
            </span>
            <div className="flex items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={defPage <= 1}
                onClick={() => setDefPage((p) => Math.max(1, p - 1))}
              >
                <ChevronLeft className="size-3.5" aria-hidden="true" />
                上一页
              </Button>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={defPage >= defTotalPages}
                onClick={() => setDefPage((p) => Math.min(defTotalPages, p + 1))}
              >
                下一页
                <ChevronRight className="size-3.5" aria-hidden="true" />
              </Button>
            </div>
          </div>
        </>
      ) : (
        <>
          {/* 运行记录筛选条 */}
          <div className="console-card flex shrink-0 flex-wrap items-center gap-2 rounded-2xl px-4 py-2.5">
            <search className="flex flex-wrap items-center gap-2">
              <input
                id="wf-run-filter-key"
                aria-label="按工作流键筛选运行记录"
                type="text"
                value={runWfKey}
                onChange={(e) => {
                  setRunWfKey(e.target.value);
                  setRunPage(1);
                }}
                placeholder="工作流键 (workflowKey)"
                className="console-field-input h-8 w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 font-mono-tabular text-xs text-[var(--text-primary)]"
              />
              <input
                id="wf-run-filter-bizkey"
                aria-label="按 bizKey 筛选运行记录"
                type="text"
                value={runBizKey}
                onChange={(e) => {
                  setRunBizKey(e.target.value);
                  setRunPage(1);
                }}
                placeholder="业务幂等键 (bizKey)"
                className="console-field-input h-8 w-40 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 font-mono-tabular text-xs text-[var(--text-primary)]"
              />
              <select
                id="wf-run-filter-status"
                aria-label="按运行状态筛选"
                value={runStatus}
                onChange={(e) => {
                  setRunStatus(e.target.value as WorkflowRunStatus | '');
                  setRunPage(1);
                }}
                className="console-field-input h-8 min-w-32 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
              >
                <option value="">全部状态</option>
                {RUN_STATUS_OPTIONS.map((st) => (
                  <option key={st} value={st}>
                    {st}
                  </option>
                ))}
              </select>
              {(runWfKey || runBizKey || runStatus) && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  onClick={() => {
                    setRunWfKey('');
                    setRunBizKey('');
                    setRunStatus('');
                    setRunPage(1);
                  }}
                >
                  <RotateCcw className="size-3.5" aria-hidden="true" />
                  重置
                </Button>
              )}
            </search>
          </div>

          {runsQuery.isError && (
            <div role="alert" className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300">
              加载工作流运行记录失败：{runsQuery.error instanceof Error ? runsQuery.error.message : '未知错误'}
            </div>
          )}

          {/* 运行记录表 */}
          <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
            <div
              tabIndex={0}
              role="region"
              aria-label="工作流运行记录列表"
              className="console-table-scroll min-h-0 flex-1 overflow-auto"
            >
              <table className="w-full border-separate border-spacing-0 text-left text-xs">
                <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                  <tr>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-3 whitespace-nowrap">运行 ID</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">工作流键</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">状态</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">bizKey</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">来源</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">计划时间</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">耗时</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-3 text-right whitespace-nowrap">追踪</th>
                  </tr>
                </thead>
                <tbody>
                  {runsQuery.isLoading ? (
                    <tr>
                      <td colSpan={8} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                        正在加载工作流运行记录...
                      </td>
                    </tr>
                  ) : runItems.length === 0 ? (
                    <tr>
                      <td colSpan={8} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                        暂无匹配的工作流运行记录
                      </td>
                    </tr>
                  ) : (
                    runItems.map((r) => {
                      const stMeta = r.status ? WORKFLOW_RUN_STATUS_META[r.status] : undefined;
                      return (
                        <tr
                          key={r.id}
                          data-testid="workflow-run-row"
                          onClick={() => r.id && setSelectedRunId(r.id)}
                          className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50"
                        >
                          <td className="border-b border-[var(--border-subtle)] px-3 py-3 align-middle whitespace-nowrap font-mono-tabular font-medium text-[var(--text-primary)]">
                            <span title={r.id}>{formatShortId(r.id)}</span>
                            {r.id && <span className="visually-hidden">{r.id}</span>}
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-middle whitespace-nowrap">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span className="font-mono-tabular font-semibold text-[var(--text-primary)]">
                                {r.workflowKey}
                              </span>
                              {r.resumedFromRunId && <Badge tone="warn">续跑</Badge>}
                            </div>
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-middle whitespace-nowrap">
                            {stMeta ? (
                              <Badge tone={stMeta.tone}>
                                <span className={cn('size-1.5 rounded-full', stMeta.dotClass)} aria-hidden="true" />
                                {r.status}
                              </Badge>
                            ) : (
                              '—'
                            )}
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-middle font-mono-tabular text-[var(--text-secondary)]">
                            {r.bizKey ?? '—'}
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-middle">
                            <Badge tone={r.triggerSource === 'RERUN' || r.triggerSource === 'MANUAL' ? 'info' : 'neutral'}>
                              {r.triggerSource ?? '—'}
                            </Badge>
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-middle whitespace-nowrap font-mono-tabular text-[var(--text-secondary)]">
                            {formatEpochMs(r.scheduledAt)}
                          </td>
                          <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-middle whitespace-nowrap font-mono-tabular text-[var(--text-primary)]">
                            {formatExecutionDuration(r.startedAt, r.finishedAt)}
                          </td>
                          <td
                            className="border-b border-[var(--border-subtle)] px-3 py-3 text-right align-middle whitespace-nowrap"
                            onClick={(e) => e.stopPropagation()}
                          >
                            <Button
                              type="button"
                              size="sm"
                              variant="ghost"
                              aria-label={`追踪运行 ${r.id}`}
                              onClick={() => r.id && setSelectedRunId(r.id)}
                            >
                              <Eye className="size-3.5" aria-hidden="true" />
                              可视化追踪
                            </Button>
                          </td>
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
            </div>
          </div>

          {/* 运行分页底栏 */}
          <div className="flex shrink-0 items-center justify-between text-xs text-[var(--text-muted)]">
            <span className="font-mono-tabular">
              共 <strong className="font-semibold text-[var(--text-primary)]">{runTotal}</strong> 条 · 第 {runPage} / {runTotalPages} 页
            </span>
            <div className="flex items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={runPage <= 1}
                onClick={() => setRunPage((p) => Math.max(1, p - 1))}
              >
                <ChevronLeft className="size-3.5" aria-hidden="true" />
                上一页
              </Button>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={runPage >= runTotalPages}
                onClick={() => setRunPage((p) => Math.min(runTotalPages, p + 1))}
              >
                下一页
                <ChevronRight className="size-3.5" aria-hidden="true" />
              </Button>
            </div>
          </div>
        </>
      )}

      {/* 懒加载 DAG 编排画布抽屉 */}
      <WorkflowEditorModal
        open={editorOpen}
        onOpenChange={setEditorOpen}
        editing={editingWorkflow}
        onSaved={(saved, isNew) => {
          void queryClient.invalidateQueries({ queryKey: ['workflows'] });
          notify('success', `${isNew ? '已创建' : '已更新'}工作流定义 ${saved.workflowKey}`);
        }}
      />

      {/* 修订历史与一键回滚抽屉 */}
      <WorkflowRevisionsDrawer
        target={revisionsTarget}
        onOpenChange={(next) => {
          if (!next) setRevisionsTarget(null);
        }}
        onRolledBack={(updated, fromRev) => {
          void queryClient.invalidateQueries({ queryKey: ['workflows'] });
          notify('success', `已将工作流 ${updated.workflowKey} 追加式回滚至版本 #${fromRev}`);
        }}
      />

      {/* 手动触发弹窗 */}
      <WorkflowTriggerDialog
        target={triggerTarget}
        onOpenChange={(next) => {
          if (!next) setTriggerTarget(null);
        }}
        onTriggered={(run) => {
          void queryClient.invalidateQueries({ queryKey: ['workflow-runs'] });
          notify('success', `已触发工作流运行 ${formatShortId(run.id)}`);
          setActiveTab('runs');
          if (run.id) {
            setSelectedRunId(run.id);
          }
        }}
      />

      {/* 运行态可视化追踪与断点续跑抽屉 */}
      <WorkflowRunDrawer
        runId={selectedRunId}
        onOpenChange={(open) => {
          if (!open) handleCloseRunDrawer();
        }}
        onSelectRun={(nextId) => setSelectedRunId(nextId)}
      />

      {/* 删除工作流确认弹窗 */}
      <Dialog
        open={deleteTarget !== null}
        onOpenChange={(next) => {
          if (!next) {
            setDeleteTarget(null);
            setDeleteError(null);
          }
        }}
        title={`删除工作流定义：${deleteTarget?.workflowKey ?? ''}`}
        description="删除后不可恢复，已归档的历史 WorkflowRun 仍保留审计记录。"
        footer={
          <>
            <Button
              type="button"
              variant="secondary"
              onClick={() => {
                setDeleteTarget(null);
                setDeleteError(null);
              }}
              disabled={deleteMutation.isPending}
            >
              取消
            </Button>
            <Button
              type="button"
              variant="danger"
              disabled={deleteMutation.isPending}
              onClick={() => deleteTarget?.workflowKey && deleteMutation.mutate(deleteTarget.workflowKey)}
            >
              {deleteMutation.isPending ? '删除中...' : '确认删除'}
            </Button>
          </>
        }
      >
        <div className="space-y-3 text-xs">
          {deleteError && (
            <div
              role="alert"
              className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-rose-700 dark:text-rose-300"
            >
              <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{deleteError}</span>
            </div>
          )}
          <p className="text-[var(--text-secondary)]">
            确认永久删除工作流 <strong className="font-mono-tabular text-[var(--text-primary)]">{deleteTarget?.workflowKey}</strong>？
          </p>
        </div>
      </Dialog>
    </div>
  );
}
