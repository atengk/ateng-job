/**
 * WorkflowRun 实时可视化追踪、节点执行日志钻取与一键「断点续跑」右侧抽屉。
 *
 * <p>主流程概览：1) 轮询 GET /workflow-runs/{runId}（活跃态 1.5s 刷新，异常自动退避）；
 * 2) 在懒加载 @xyflow/react 只读画布上按 WorkflowNodeRun 7 态实时着色并标注「复用快照」徽章；
 * 3) 点击 TASK 节点或底部节点明细表一键唤起 ExecutionDetailDrawer 查看实时 SSE 日志与 output_json；
 * 4) 对终态 FAILED/CANCELLED 运行提供权限受控一键中止与不可变「断点续跑」（支持默认失败点或指定起始节点
 *    与覆写全局入参 JSON），成功后自动切入新派生 WorkflowRun。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { lazy, Suspense, useEffect, useMemo, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  Braces,
  Check,
  Copy,
  History,
  RefreshCw,
  RotateCcw,
  StopCircle,
  Terminal,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type WorkflowNodeRunResponse,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import {
  formatEpochMs,
  formatExecutionDuration,
  formatShortId,
  prettyPrintJson,
} from '../../utils/format';
import { checkWorkflowTopology } from '../../utils/workflowLayout';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { Dialog } from '../ui/Dialog';
import { ExecutionDetailDrawer } from '../executions/ExecutionDetailDrawer';
import {
  WORKFLOW_NODE_STATUS_META,
  WORKFLOW_RUN_STATUS_META,
} from './workflowStatusMeta';

// 与编排工作台共享同一懒加载画布 chunk，保持首屏零 @xyflow/react
const LazyWorkflowDagCanvas = lazy(() => import('./WorkflowDagCanvas'));

export interface WorkflowRunDrawerProps {
  runId: string | null;
  onOpenChange: (open: boolean) => void;
  onSelectRun: (nextRunId: string) => void;
}

export function WorkflowRunDrawer({
  runId,
  onOpenChange,
  onSelectRun,
}: WorkflowRunDrawerProps) {
  const { hasPermission, notify } = useConsole();
  const queryClient = useQueryClient();

  const canCancel = hasPermission(JOB_PERMISSIONS.EXECUTION_CANCEL);
  const canTrigger = hasPermission(JOB_PERMISSIONS.EXECUTION_TRIGGER);
  const canReadLog = hasPermission(JOB_PERMISSIONS.LOG_READ);

  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(null);
  const [inspectExecutionId, setInspectExecutionId] = useState<string | null>(null);
  const [inspectExecutionTab, setInspectExecutionTab] = useState<'context' | 'logs'>('logs');
  const [resumeFormOpen, setResumeFormOpen] = useState(false);
  const [resumeMode, setResumeMode] = useState<'default' | 'custom'>('default');
  const [selectedFromNodes, setSelectedFromNodes] = useState<string[]>([]);
  const [overrideInput, setOverrideInput] = useState(false);
  const [resumeInputText, setResumeInputText] = useState('');
  const [resumeBizKey, setResumeBizKey] = useState('');
  const [confirmCancel, setConfirmCancel] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [copiedId, setCopiedId] = useState(false);
  const [copiedInput, setCopiedInput] = useState(false);
  const runIdRef = useRef<string | null>(runId);
  const copyTimerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
    };
  }, []);

  // ===== 运行态详情轮询、中止与断点续跑变更 =====

  useEffect(() => {
    runIdRef.current = runId;
    setSelectedNodeId(null);
    setInspectExecutionId(null);
    setResumeFormOpen(false);
    setResumeMode('default');
    setSelectedFromNodes([]);
    setOverrideInput(false);
    setResumeInputText('');
    setResumeBizKey('');
    setConfirmCancel(false);
    setActionError(null);
  }, [runId]);

  const detailQuery = useQuery({
    queryKey: ['workflow-run-detail', runId],
    queryFn: () => adminApi.getWorkflowRunDetail(runId!),
    enabled: Boolean(runId),
    refetchInterval: (q) => {
      if (q.state.status === 'error') return false;
      const st = q.state.data?.run?.status;
      return st === 'PENDING' || st === 'RUNNING' ? 1500 : false;
    },
  });

  const cancelMutation = useMutation({
    mutationFn: (id: string) => adminApi.cancelWorkflowRun(id),
    onSuccess: (_res, id) => {
      void queryClient.invalidateQueries({ queryKey: ['workflow-run-detail', id] });
      void queryClient.invalidateQueries({ queryKey: ['workflow-runs'] });
      if (runIdRef.current !== id) return;
      setConfirmCancel(false);
      setActionError(null);
      notify('success', '已下发工作流运行中止指令');
    },
    onError: (err, id) => {
      if (runIdRef.current !== id) return;
      setActionError(err instanceof AdminApiError ? err.message : '中止工作流运行失败');
    },
  });

  const resumeMutation = useMutation({
    mutationFn: ({
      id,
      fromNodeIds,
      input,
      override,
      bizKey,
    }: {
      id: string;
      fromNodeIds?: string[];
      input?: unknown;
      override?: boolean;
      bizKey?: string;
    }) =>
      adminApi.resumeWorkflowRun(id, {
        fromNodeIds,
        input,
        overrideInput: override,
        bizKey,
      }),
    onSuccess: (res, vars) => {
      void queryClient.invalidateQueries({ queryKey: ['workflow-runs'] });
      const newRunId = res.run?.id ?? '';
      notify('success', `已派生断点续跑实例 ${formatShortId(newRunId)}（保留已成功节点输出快照）`);
      if (runIdRef.current !== vars.id) return;
      setResumeFormOpen(false);
      setActionError(null);
      if (newRunId) {
        onSelectRun(newRunId);
      }
    },
    onError: (err, vars) => {
      if (runIdRef.current !== vars.id) return;
      setActionError(err instanceof AdminApiError ? err.message : '断点续跑工作流失败');
    },
  });

  const detail = detailQuery.data;
  const run = detail?.run;
  const dagNodes = detail?.dag?.nodes ?? [];
  const dagEdges = detail?.dag?.edges ?? [];
  const rawNodeRuns = detail?.nodes ?? [];

  // 按 DAG 拓扑序排列底部节点状态明细表，使阅读顺序与画布自左向右的执行流完全一致
  const nodeRuns = useMemo(() => {
    if (rawNodeRuns.length <= 1 || dagNodes.length === 0) {
      return rawNodeRuns;
    }
    const topo = checkWorkflowTopology(dagNodes, dagEdges).topologicalOrder;
    const rankMap = new Map<string, number>();
    topo.forEach((id, idx) => rankMap.set(id, idx));
    // 兜底：若存在未进入拓扑序的孤立节点，按 DAG 定义出现顺序排在尾部
    dagNodes.forEach((n, idx) => {
      if (n.id && !rankMap.has(n.id)) {
        rankMap.set(n.id, topo.length + idx);
      }
    });
    return [...rawNodeRuns].sort((a, b) => {
      const ra = a.nodeId ? (rankMap.get(a.nodeId) ?? Number.MAX_SAFE_INTEGER) : Number.MAX_SAFE_INTEGER;
      const rb = b.nodeId ? (rankMap.get(b.nodeId) ?? Number.MAX_SAFE_INTEGER) : Number.MAX_SAFE_INTEGER;
      return ra - rb;
    });
  }, [rawNodeRuns, dagNodes, dagEdges]);

  const isActive = run?.status === 'PENDING' || run?.status === 'RUNNING';
  const canResume = canTrigger && (run?.status === 'FAILED' || run?.status === 'CANCELLED');
  const runMeta = run?.status ? WORKFLOW_RUN_STATUS_META[run.status] : undefined;

  const selectedNodeRun: WorkflowNodeRunResponse | undefined = useMemo(() => {
    if (selectedNodeId) {
      return nodeRuns.find((n) => n.nodeId === selectedNodeId);
    }
    return nodeRuns.find((n) => n.status === 'FAILED') ?? nodeRuns[0];
  }, [nodeRuns, selectedNodeId]);

  const handleOpenResumeForm = () => {
    setActionError(null);
    setResumeInputText(prettyPrintJson(run?.inputJson) || '{}');
    setOverrideInput(false);
    setResumeMode('default');
    setSelectedFromNodes(
      nodeRuns.filter((n) => n.status === 'FAILED' || n.status === 'CANCELLED').map((n) => n.nodeId!).filter(Boolean),
    );
    setResumeBizKey('');
    setResumeFormOpen((prev) => !prev);
  };

  const handleSubmitResume = (event: React.FormEvent) => {
    event.preventDefault();
    if (!runId) return;
    setActionError(null);

    if (resumeMode === 'custom' && selectedFromNodes.length === 0) {
      setActionError('指定起始节点续跑模式至少需要勾选 1 个起始节点');
      return;
    }

    let parsedInput: unknown = undefined;
    if (overrideInput) {
      const trimmed = resumeInputText.trim();
      if (trimmed.length > 0) {
        try {
          parsedInput = JSON.parse(trimmed);
        } catch (err) {
          setActionError(`覆写全局入参 JSON 非法：${err instanceof Error ? err.message : String(err)}`);
          return;
        }
      }
    }

    resumeMutation.mutate({
      id: runId,
      fromNodeIds: resumeMode === 'custom' ? selectedFromNodes : undefined,
      input: overrideInput ? parsedInput : undefined,
      override: overrideInput ? true : undefined,
      bizKey: resumeBizKey.trim() || undefined,
    });
  };

  // ===== 交互处理（断点续跑表单与 ID 复制） =====

  const handleCopyRunId = async () => {
    if (!run?.id || !navigator.clipboard?.writeText) return;
    try {
      await navigator.clipboard.writeText(run.id);
      setCopiedId(true);
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
      copyTimerRef.current = window.setTimeout(() => {
        setCopiedId(false);
        copyTimerRef.current = null;
      }, 1400);
    } catch {
      // 忽略无剪贴板环境
    }
  };

  const targetExecutionId =
    selectedNodeRun?.executionId || selectedNodeRun?.reusedFromExecutionId || null;

  return (
    <>
      <Dialog
        open={runId !== null && inspectExecutionId === null}
        onOpenChange={onOpenChange}
        variant="drawer"
        maxWidthClass="max-w-[min(96vw,1280px)]"
        title={run ? `工作流运行追踪：${run.workflowKey}` : '工作流运行追踪'}
        description={runId ? `WorkflowRun ID：${runId}` : undefined}
      >
        {detailQuery.isLoading ? (
          <p className="py-12 text-center text-sm text-[var(--text-secondary)]">正在加载工作流运行快照...</p>
        ) : !detail || !run ? (
          <div
            role="alert"
            className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-4 text-xs text-rose-700 dark:text-rose-300"
          >
            加载工作流运行详情失败：{detailQuery.error instanceof Error ? detailQuery.error.message : '未找到运行记录'}
          </div>
        ) : (
          <div className="space-y-4">
            {/* 顶部状态栏与权限受控操作（中止 / 断点续跑） */}
            <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3">
              <div className="flex flex-wrap items-center gap-2">
                {runMeta && (
                  <Badge tone={runMeta.tone} className="font-semibold">
                    <span className={cn('size-1.5 rounded-full', runMeta.dotClass)} aria-hidden="true" />
                    {runMeta.label}
                  </Badge>
                )}
                <Badge tone="neutral">{run.failurePolicy ?? 'FAIL_FAST'}</Badge>
                {run.bizKey && (
                  <Badge tone="neutral" className="font-mono-tabular">
                    bizKey: {run.bizKey}
                  </Badge>
                )}
                {run.id && (
                  <button
                    type="button"
                    onClick={() => void handleCopyRunId()}
                    className="inline-flex cursor-pointer items-center gap-1 rounded-md px-1.5 py-0.5 font-mono-tabular text-[11px] text-[var(--text-muted)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]"
                  >
                    {formatShortId(run.id)}
                    {copiedId ? (
                      <Check className="size-3 text-emerald-500" aria-hidden="true" />
                    ) : (
                      <Copy className="size-3" aria-hidden="true" />
                    )}
                  </button>
                )}
                {run.resumedFromRunId && (
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    onClick={() => onSelectRun(run.resumedFromRunId!)}
                    className="border border-[var(--brand)]/35 bg-[var(--brand-soft)] text-[var(--brand)] hover:bg-[var(--brand)]/15 hover:text-[var(--brand)] hover:underline"
                  >
                    <History className="size-3.5" aria-hidden="true" />
                    溯源原运行 ({formatShortId(run.resumedFromRunId)})
                  </Button>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  onClick={() => void detailQuery.refetch()}
                  disabled={detailQuery.isFetching}
                >
                  <RefreshCw className={cn('size-3.5', detailQuery.isFetching && 'animate-spin')} aria-hidden="true" />
                  刷新
                </Button>

                {canCancel && isActive && !confirmCancel && (
                  <Button
                    type="button"
                    size="sm"
                    variant="danger"
                    onClick={() => setConfirmCancel(true)}
                  >
                    <StopCircle className="size-3.5" aria-hidden="true" />
                    中止运行
                  </Button>
                )}
                {canCancel && isActive && confirmCancel && (
                  <div className="flex items-center gap-1.5">
                    <Button type="button" size="sm" variant="secondary" onClick={() => setConfirmCancel(false)}>
                      放弃
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="danger"
                      disabled={cancelMutation.isPending}
                      onClick={() => cancelMutation.mutate(run.id!)}
                    >
                      {cancelMutation.isPending ? '中止中...' : '确认中止'}
                    </Button>
                  </div>
                )}

                {canResume && (
                  <Button
                    type="button"
                    size="sm"
                    variant="primary"
                    data-testid="workflow-resume-btn"
                    onClick={handleOpenResumeForm}
                  >
                    <RotateCcw className="size-3.5" aria-hidden="true" />
                    断点续跑
                  </Button>
                )}
              </div>
            </div>

            {actionError && (
              <div
                role="alert"
                className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
              >
                <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                <span>{actionError}</span>
              </div>
            )}

            {run.inputJson && (
              <details className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2 text-xs">
                <summary className="flex cursor-pointer items-center justify-between font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]">
                  <span>全局入参快照 (workflow.input)</span>
                  <button
                    type="button"
                    onClick={(e) => {
                      e.preventDefault();
                      e.stopPropagation();
                      if (navigator.clipboard?.writeText) {
                        void navigator.clipboard.writeText(prettyPrintJson(run.inputJson));
                        setCopiedInput(true);
                        window.setTimeout(() => setCopiedInput(false), 1400);
                      }
                    }}
                    className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[11px] text-[var(--brand)] hover:bg-[var(--brand-soft)] cursor-pointer"
                  >
                    {copiedInput ? <Check className="size-3 text-emerald-500" aria-hidden="true" /> : <Copy className="size-3" aria-hidden="true" />}
                    {copiedInput ? '已复制' : '复制'}
                  </button>
                </summary>
                <pre className="mt-2 max-h-40 overflow-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 font-mono-tabular text-[11px] text-[var(--text-primary)]">
                  {prettyPrintJson(run.inputJson)}
                </pre>
              </details>
            )}

            {/* 不可变「断点续跑」配置面板 */}
            {resumeFormOpen && canResume && (
              <form
                data-testid="workflow-resume-panel"
                onSubmit={handleSubmitResume}
                noValidate
                className="console-reveal-in space-y-3 rounded-xl border border-[var(--brand)]/40 bg-[var(--brand-soft)]/35 p-3.5 text-xs"
              >
                <p className="font-semibold text-[var(--text-primary)]">
                  派生全新不可变 WorkflowRun 断点续跑（自动复用已成功节点的 output_json 快照）
                </p>

                <div className="flex flex-wrap items-center gap-4">
                  <label className="inline-flex cursor-pointer items-center gap-1.5">
                    <input
                      type="radio"
                      name="resumeMode"
                      checked={resumeMode === 'default'}
                      onChange={() => setResumeMode('default')}
                      className="accent-[var(--brand)]"
                    />
                    <span>默认从失败 / 取消 / 未达节点续跑</span>
                  </label>
                  <label className="inline-flex cursor-pointer items-center gap-1.5">
                    <input
                      type="radio"
                      name="resumeMode"
                      checked={resumeMode === 'custom'}
                      onChange={() => setResumeMode('custom')}
                      className="accent-[var(--brand)]"
                    />
                    <span>指定起始重跑节点子图</span>
                  </label>
                </div>

                {resumeMode === 'custom' && (
                  <div className="flex flex-wrap gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5">
                    {dagNodes.map((dn) => {
                      if (!dn.id) return null;
                      const checked = selectedFromNodes.includes(dn.id);
                      return (
                        <label
                          key={dn.id}
                          className="inline-flex cursor-pointer items-center gap-1.5 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 py-1 font-mono-tabular text-[11px]"
                        >
                          <input
                            type="checkbox"
                            checked={checked}
                            onChange={(e) => {
                              setSelectedFromNodes((prev) =>
                                e.target.checked
                                  ? [...prev, dn.id!]
                                  : prev.filter((id) => id !== dn.id),
                              );
                            }}
                            className="accent-[var(--brand)]"
                          />
                          <span>{dn.id}</span>
                        </label>
                      );
                    })}
                  </div>
                )}

                <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                  <div className="space-y-1">
                    <label htmlFor="wf-resume-bizkey" className="block text-[11px] text-[var(--text-secondary)]">
                      新业务幂等键 (bizKey，可选)
                    </label>
                    <input
                      id="wf-resume-bizkey"
                      type="text"
                      value={resumeBizKey}
                      onChange={(e) => setResumeBizKey(e.target.value)}
                      placeholder="resume-run-001"
                      className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 font-mono-tabular text-xs text-[var(--text-primary)]"
                    />
                  </div>
                  <div className="flex items-end pb-1.5">
                    <label className="inline-flex cursor-pointer items-center gap-1.5">
                      <input
                        id="wf-resume-override-input"
                        type="checkbox"
                        checked={overrideInput}
                        onChange={(e) => setOverrideInput(e.target.checked)}
                        className="size-4 accent-[var(--brand)]"
                      />
                      <span>本次续跑覆写全局入参 JSON</span>
                    </label>
                  </div>
                </div>

                {overrideInput && (
                  <div className="space-y-1">
                    <label htmlFor="wf-resume-input-json" className="block text-[11px] text-[var(--text-secondary)]">
                      覆写全局入参 JSON (workflow.input)
                    </label>
                    <textarea
                      id="wf-resume-input-json"
                      rows={3}
                      spellCheck={false}
                      value={resumeInputText}
                      onChange={(e) => setResumeInputText(e.target.value)}
                      className="console-field-input w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] p-2 font-mono-tabular text-xs text-[var(--text-primary)]"
                    />
                  </div>
                )}

                <div className="flex items-center justify-end gap-2">
                  <Button type="button" size="sm" variant="secondary" onClick={() => setResumeFormOpen(false)}>
                    收起
                  </Button>
                  <Button
                    type="submit"
                    size="sm"
                    variant="primary"
                    data-testid="workflow-resume-submit-btn"
                    disabled={resumeMutation.isPending}
                  >
                    {resumeMutation.isPending ? '派发续跑中...' : '确认派生断点续跑'}
                  </Button>
                </div>
              </form>
            )}

            {/* 实时按节点 7 态着色的懒加载 DAG 画布 */}
            <div className="h-[360px]">
              <Suspense
                fallback={
                  <div className="flex h-full items-center justify-center rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-xs text-[var(--text-muted)]">
                    正在按需加载运行态 DAG 画布...
                  </div>
                }
              >
                <LazyWorkflowDagCanvas
                  key={runId ?? 'empty'}
                  mode="run"
                  nodes={dagNodes}
                  edges={dagEdges}
                  nodeRuns={nodeRuns}
                  selectedNodeId={selectedNodeRun?.nodeId ?? null}
                  onSelectNode={setSelectedNodeId}
                />
              </Suspense>
            </div>

            {/* 选中节点实时详情与 TASK 日志/output_json 钻取卡 */}
            {selectedNodeRun && (
              <section
                data-testid="workflow-run-node-detail"
                className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5 text-xs"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-mono-tabular text-sm font-semibold text-[var(--text-primary)]">
                      节点：{selectedNodeRun.nodeId}
                    </span>
                    <Badge tone="neutral">{selectedNodeRun.nodeType}</Badge>
                    {selectedNodeRun.status && (
                      <Badge tone={WORKFLOW_NODE_STATUS_META[selectedNodeRun.status].tone}>
                        {WORKFLOW_NODE_STATUS_META[selectedNodeRun.status].label}
                      </Badge>
                    )}
                    {selectedNodeRun.reusedFromExecutionId && (
                      <Badge tone="info">
                        <History className="size-3" aria-hidden="true" />
                        复用快照（原执行 {formatShortId(selectedNodeRun.reusedFromExecutionId)}）
                      </Badge>
                    )}
                  </div>

                  {selectedNodeRun.nodeType === 'TASK' && targetExecutionId && (
                    <div className="flex items-center gap-1.5">
                      {canReadLog && (
                        <Button
                          type="button"
                          size="sm"
                          variant="primary"
                          data-testid="workflow-node-open-logs-btn"
                          onClick={() => {
                            setInspectExecutionTab('logs');
                            setInspectExecutionId(targetExecutionId);
                          }}
                        >
                          <Terminal className="size-3.5" aria-hidden="true" />
                          查看实时 SSE 日志
                        </Button>
                      )}
                      <Button
                        type="button"
                        size="sm"
                        variant="secondary"
                        data-testid="workflow-node-open-detail-btn"
                        onClick={() => {
                          setInspectExecutionTab('context');
                          setInspectExecutionId(targetExecutionId);
                        }}
                      >
                        <Braces className="size-3.5" aria-hidden="true" />
                        执行详情与 output_json
                      </Button>
                    </div>
                  )}
                </div>

                <dl className="grid grid-cols-2 gap-x-4 gap-y-2 sm:grid-cols-4">
                  <div>
                    <dt className="text-[11px] text-[var(--text-muted)]">关联定义 / 工作组</dt>
                    <dd className="font-mono-tabular text-[var(--text-primary)]">
                      {selectedNodeRun.definitionKey ?? '—'}
                      {selectedNodeRun.workerGroup ? ` (${selectedNodeRun.workerGroup})` : ''}
                    </dd>
                  </div>
                  <div>
                    <dt className="text-[11px] text-[var(--text-muted)]">开始时间</dt>
                    <dd className="font-mono-tabular text-[var(--text-primary)]">
                      {formatEpochMs(selectedNodeRun.startedAt)}
                    </dd>
                  </div>
                  <div>
                    <dt className="text-[11px] text-[var(--text-muted)]">耗时</dt>
                    <dd className="font-mono-tabular text-[var(--text-primary)]">
                      {formatExecutionDuration(selectedNodeRun.startedAt, selectedNodeRun.finishedAt)}
                    </dd>
                  </div>
                  <div>
                    <dt className="text-[11px] text-[var(--text-muted)]">
                      {selectedNodeRun.status === 'WAITING_DELAY' ? '预计唤醒时间' : '执行实例 ID'}
                    </dt>
                    <dd className="font-mono-tabular text-[var(--text-primary)]">
                      {selectedNodeRun.status === 'WAITING_DELAY'
                        ? formatEpochMs(selectedNodeRun.resumeAt)
                        : formatShortId(targetExecutionId ?? undefined)}
                    </dd>
                  </div>
                </dl>

                {selectedNodeRun.outputJson && (
                  <div className="space-y-1">
                    <p className="text-[11px] font-semibold text-[var(--text-secondary)]">节点结构化输出 (outputJson)</p>
                    <pre className="max-h-36 overflow-auto rounded-lg border border-emerald-500/30 bg-[var(--surface-panel)] p-2.5 font-mono-tabular text-[11px] text-[var(--text-primary)]">
                      {prettyPrintJson(selectedNodeRun.outputJson)}
                    </pre>
                  </div>
                )}

                {(selectedNodeRun.errorCode || selectedNodeRun.errorMessage) && (
                  <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 font-mono-tabular text-rose-700 dark:text-rose-300">
                    {selectedNodeRun.errorCode ? `[${selectedNodeRun.errorCode}] ` : ''}
                    {selectedNodeRun.errorMessage}
                  </div>
                )}
              </section>
            )}

            {/* 全量节点状态明细表（键盘无障碍 + 快速钻取） */}
            <div
              tabIndex={0}
              role="region"
              aria-label="工作流节点运行状态明细"
              data-testid="workflow-node-runs-list"
              className="console-table-scroll max-h-60 overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]"
            >
              <table className="w-full border-separate border-spacing-0 text-left text-xs">
                <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold text-[var(--text-muted)]">
                  <tr>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">节点 ID</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2">类型</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2">状态</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-2">耗时</th>
                    <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2 text-right">钻取</th>
                  </tr>
                </thead>
                <tbody>
                  {nodeRuns.map((nr) => {
                    const meta = nr.status ? WORKFLOW_NODE_STATUS_META[nr.status] : undefined;
                    const execId = nr.executionId || nr.reusedFromExecutionId;
                    return (
                      <tr
                        key={nr.id ?? nr.nodeId}
                        data-testid={`workflow-node-run-row-${nr.nodeId}`}
                        onClick={() => setSelectedNodeId(nr.nodeId ?? null)}
                        className={cn(
                          'cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50',
                          selectedNodeRun?.nodeId === nr.nodeId && 'bg-[var(--brand-soft)]/35',
                        )}
                      >
                        <td className="border-b border-[var(--border-subtle)] px-3 py-2 font-mono-tabular font-semibold text-[var(--text-primary)]">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span>{nr.nodeId}</span>
                            {nr.reusedFromExecutionId && (
                              <Badge
                                tone="info"
                                className="border-violet-500/35 bg-violet-500/12 text-violet-700 dark:border-violet-400/35 dark:bg-violet-400/15 dark:text-violet-300"
                              >
                                <History className="size-2.5" aria-hidden="true" />
                                复用快照
                              </Badge>
                            )}
                          </div>
                        </td>
                        <td className="border-b border-[var(--border-subtle)] px-2.5 py-2 font-mono-tabular text-[var(--text-secondary)]">
                          {nr.nodeType}
                        </td>
                        <td className="border-b border-[var(--border-subtle)] px-2.5 py-2 whitespace-nowrap">
                          {meta ? <Badge tone={meta.tone}>{meta.label}</Badge> : '—'}
                        </td>
                        <td className="border-b border-[var(--border-subtle)] px-2.5 py-2 font-mono-tabular text-[var(--text-secondary)] whitespace-nowrap">
                          {formatExecutionDuration(nr.startedAt, nr.finishedAt)}
                        </td>
                        <td
                          className="border-b border-[var(--border-subtle)] px-3 py-2 text-right whitespace-nowrap"
                          onClick={(e) => e.stopPropagation()}
                        >
                          {nr.nodeType === 'TASK' && execId ? (
                            <Button
                              type="button"
                              size="sm"
                              variant="ghost"
                              aria-label={
                                canReadLog
                                  ? `查看节点 ${nr.nodeId} 实时日志`
                                  : `查看节点 ${nr.nodeId} 执行详情`
                              }
                              onClick={() => {
                                setInspectExecutionTab(canReadLog ? 'logs' : 'context');
                                setInspectExecutionId(execId);
                              }}
                            >
                              {canReadLog ? (
                                <>
                                  <Terminal className="size-3.5" aria-hidden="true" />
                                  日志
                                </>
                              ) : (
                                <>
                                  <Braces className="size-3.5" aria-hidden="true" />
                                  详情
                                </>
                              )}
                            </Button>
                          ) : (
                            <span className="text-[var(--text-muted)]">—</span>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </Dialog>

      {/* 嵌套钻取 TASK 节点对应的 JobExecution 详情与实时 SSE 日志抽屉 */}
      <ExecutionDetailDrawer
        executionId={inspectExecutionId}
        initialTab={inspectExecutionTab}
        onOpenChange={(open) => {
          if (!open) setInspectExecutionId(null);
        }}
        onSelectExecution={(nextId, nextTab = 'context') => {
          setInspectExecutionTab(nextTab);
          setInspectExecutionId(nextId);
        }}
      />
    </>
  );
}
