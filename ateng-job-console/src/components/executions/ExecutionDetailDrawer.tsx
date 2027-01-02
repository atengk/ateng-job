/**
 * JobExecution 右侧上下文详情抽屉：展示入参快照、Attempt 分段轨迹、错误堆栈（一键复制）、
 * 关联实体一键跳转（定义 / 工作组 / 执行节点 / 工作流）、抽屉内父子钻取返回栈、
 * 权限受控的协作取消/二次确认人工重跑/预填快照自定义重跑以及原生 SSE 实时日志终端。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useId, useRef, useState } from 'react';
import { useInRouterContext, useNavigate } from 'react-router';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  ArrowLeft,
  Braces,
  Check,
  Copy,
  Download,
  History,
  LayoutGrid,
  Lock,
  Play,
  Radio,
  RotateCcw,
  StopCircle,
  Terminal,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type JobExecutionResponse,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import {
  formatDurationMs,
  formatEpochMs,
  formatExecutionDuration,
  formatShortId,
  prettyPrintJson,
} from '../../utils/format';
import { useServerNowTick } from '../../utils/serverClock';
import { HTTP_JOB_HANDLER_NAME } from '../../utils/httpJobParams';
import {
  buildExecutionLogDocument,
  buildLogExportFilename,
  fetchAllExecutionLogs,
  triggerTextFileDownload,
} from '../../utils/logExport';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { Dialog } from '../ui/Dialog';
import { DrawerSkeleton, QueryErrorBanner } from '../ui/TableStates';
import { EXECUTION_STATUS_META } from './executionStatusMeta';
import { ExecutionLogTerminal } from './ExecutionLogTerminal';
import { BroadcastChildrenPanel } from './BroadcastChildrenPanel';
import { ShardingShardsPanel } from './ShardingShardsPanel';

export { EXECUTION_STATUS_META };

export interface ExecutionDetailDrawerProps {
  executionId: string | null;
  initialTab?: 'context' | 'logs';
  initialAttempt?: number | 'ALL';
  highlightSeq?: number | null;
  onOpenChange: (open: boolean) => void;
  onSelectExecution: (nextExecutionId: string, nextTab?: 'context' | 'logs') => void;
}

/**
 * 兼容无 Router 包裹的单测渲染场景：处于 React Router 内时走 SPA navigate，否则降级至 hash 跳转。
 */
function SafeRouterTrigger({
  to,
  label,
  mono,
  onBeforeNavigate,
}: {
  to: string;
  label: string;
  mono?: boolean;
  onBeforeNavigate?: () => void;
}) {
  const inRouter = useInRouterContext();
  if (inRouter) {
    return (
      <RouterLinkButton to={to} label={label} mono={mono} onBeforeNavigate={onBeforeNavigate} />
    );
  }
  return (
    <a
      href={`#${to}`}
      onClick={() => onBeforeNavigate?.()}
      className={cn(
        'truncate text-left text-[var(--brand)] hover:underline cursor-pointer',
        mono && 'font-mono-tabular',
      )}
    >
      {label}
    </a>
  );
}

function RouterLinkButton({
  to,
  label,
  mono,
  onBeforeNavigate,
}: {
  to: string;
  label: string;
  mono?: boolean;
  onBeforeNavigate?: () => void;
}) {
  const navigate = useNavigate();
  return (
    <button
      type="button"
      onClick={() => {
        onBeforeNavigate?.();
        navigate(to);
      }}
      className={cn(
        'truncate text-left text-[var(--brand)] hover:underline cursor-pointer',
        mono && 'font-mono-tabular',
      )}
    >
      {label}
    </button>
  );
}

export function ExecutionDetailDrawer({
  executionId,
  initialTab = 'context',
  initialAttempt = 'ALL',
  highlightSeq = null,
  onOpenChange,
  onSelectExecution,
}: ExecutionDetailDrawerProps) {
  const { hasPermission, notify } = useConsole();
  const queryClient = useQueryClient();
  const tabIdPrefix = useId();

  const canCancel = hasPermission(JOB_PERMISSIONS.EXECUTION_CANCEL);
  const canTrigger = hasPermission(JOB_PERMISSIONS.EXECUTION_TRIGGER);
  const canWriteDefinition = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canReadLog = hasPermission(JOB_PERMISSIONS.LOG_READ);

  const [activeTab, setActiveTab] = useState<'context' | 'logs'>(initialTab);
  const [logAttemptFilter, setLogAttemptFilter] = useState<number | 'ALL'>(initialAttempt);
  const [activeHighlightSeq, setActiveHighlightSeq] = useState<number | null>(highlightSeq);
  const [activeHighlightAttempt, setActiveHighlightAttempt] = useState<number | null>(
    typeof initialAttempt === 'number' ? initialAttempt : null,
  );
  const [historyStack, setHistoryStack] = useState<Array<{ id: string; tab: 'context' | 'logs' }>>([]);
  const [confirmingCancel, setConfirmingCancel] = useState(false);
  const [confirmingRerun, setConfirmingRerun] = useState(false);
  const [rerunFormOpen, setRerunFormOpen] = useState(false);
  const [rerunBizKey, setRerunBizKey] = useState('');
  const [rerunDelayMs, setRerunDelayMs] = useState('');
  const [rerunParamsText, setRerunParamsText] = useState('');
  const [rerunFieldErrors, setRerunFieldErrors] = useState<{ delayMs?: string; params?: string }>({});
  const [actionError, setActionError] = useState<string | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [exportingLogs, setExportingLogs] = useState(false);
  const executionIdRef = useRef<string | null>(executionId);
  const copyTimerRef = useRef<number | null>(null);

  useEffect(() => {
    if (!executionId) {
      setHistoryStack([]);
    }
    executionIdRef.current = executionId;
    setActiveTab(initialTab);
    setLogAttemptFilter(initialAttempt);
    setActiveHighlightSeq(highlightSeq);
    setActiveHighlightAttempt(typeof initialAttempt === 'number' ? initialAttempt : null);
    setConfirmingCancel(false);
    setConfirmingRerun(false);
    setRerunFormOpen(false);
    setRerunBizKey('');
    setRerunDelayMs('');
    setRerunParamsText('');
    setRerunFieldErrors({});
    setActionError(null);
    setExportingLogs(false);
  }, [executionId, initialTab, initialAttempt, highlightSeq]);

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
    };
  }, []);

  const detailQuery = useQuery({
    queryKey: ['execution-detail', executionId],
    queryFn: () => adminApi.getExecution(executionId!),
    enabled: Boolean(executionId),
    refetchInterval: (query) => {
      const status = query.state.data?.status;
      return status === 'PENDING' || status === 'RUNNING' ? 2000 : false;
    },
  });

  const exec: JobExecutionResponse | undefined = detailQuery.data;
  const isActive = exec?.status === 'PENDING' || exec?.status === 'RUNNING';
  const liveNowMs = useServerNowTick(isActive ? 1000 : 60_000);

  const drillToExecution = (nextId: string, nextTab: 'context' | 'logs' = 'context') => {
    if (executionId && nextId !== executionId) {
      setHistoryStack((prev) => [...prev.slice(-9), { id: executionId, tab: activeTab }]);
    }
    onSelectExecution(nextId, nextTab);
  };

  const navigateBackStack = () => {
    if (historyStack.length === 0) return;
    const prevItem = historyStack[historyStack.length - 1];
    setHistoryStack((prev) => prev.slice(0, -1));
    onSelectExecution(prevItem.id, prevItem.tab);
  };

  const cancelMutation = useMutation({
    mutationFn: (id: string) => adminApi.cancelExecution(id),
    onSuccess: (res, id) => {
      void queryClient.invalidateQueries({ queryKey: ['execution-detail', id] });
      void queryClient.invalidateQueries({ queryKey: ['execution-children', id] });
      void queryClient.invalidateQueries({ queryKey: ['execution-shards', id] });
      void queryClient.invalidateQueries({ queryKey: ['execution-shards-summary', id] });
      void queryClient.invalidateQueries({ queryKey: ['executions'] });
      if (executionIdRef.current !== id) return;
      setConfirmingCancel(false);
      setActionError(null);
      const label =
        res.result === 'CANCELLED_IMMEDIATELY'
          ? '已立即取消待执行实例'
          : res.result === 'CANCEL_REQUESTED'
            ? '已下发协作取消信号，等待心跳/处理器响应'
            : '执行实例已不在活跃态';
      notify('success', label);
    },
    onError: (err, id) => {
      if (executionIdRef.current !== id) return;
      setActionError(err instanceof AdminApiError ? err.message : '取消执行失败');
    },
  });

  const rerunMutation = useMutation({
    mutationFn: ({
      id,
      params,
      delayMs,
      bizKey,
    }: {
      id: string;
      params?: unknown;
      delayMs?: number;
      bizKey?: string;
    }) => adminApi.rerunExecution(id, { params, delayMs, bizKey }),
    onSuccess: (res, variables) => {
      void queryClient.invalidateQueries({ queryKey: ['executions'] });
      const newId = res.execution?.id ?? '';
      notify('success', `已派生新执行实例 ${newId}`);
      if (executionIdRef.current !== variables.id) return;
      setConfirmingRerun(false);
      setRerunFormOpen(false);
      setRerunFieldErrors({});
      setActionError(null);
      if (newId) {
        drillToExecution(newId, 'context');
      }
    },
    onError: (err, variables) => {
      if (executionIdRef.current !== variables.id) return;
      if (err instanceof AdminApiError && err.code === 'TARGET_NODE_OFFLINE') {
        setActionError(`目标节点已离线（409 TARGET_NODE_OFFLINE）：${err.message}`);
      } else {
        setActionError(err instanceof AdminApiError ? err.message : '人工重跑失败');
      }
    },
  });

  const handleCopy = async (label: string, text: string) => {
    if (!navigator.clipboard?.writeText) {
      notify('error', '当前环境不支持自动写入剪贴板');
      return;
    }
    try {
      await navigator.clipboard.writeText(text);
      setCopiedKey(label);
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
      copyTimerRef.current = window.setTimeout(() => setCopiedKey(null), 1500);
    } catch {
      notify('error', '剪贴板写入失败');
    }
  };

  const handleSubmitRerun = (event: React.FormEvent) => {
    event.preventDefault();
    if (!executionId) return;
    setActionError(null);
    const nextFieldErrors: { delayMs?: string; params?: string } = {};

    let parsedParams: unknown = undefined;
    const lockHttpRerunParams =
      detailQuery.data?.handlerName === HTTP_JOB_HANDLER_NAME && !canWriteDefinition;
    const trimmedParams = rerunParamsText.trim();
    if (!lockHttpRerunParams && trimmedParams.length > 0) {
      try {
        parsedParams = JSON.parse(trimmedParams);
      } catch (err) {
        nextFieldErrors.params = `覆盖入参 JSON 格式非法：${err instanceof Error ? err.message : String(err)}`;
      }
    }

    let delayNum: number | undefined = undefined;
    if (rerunDelayMs.trim().length > 0) {
      delayNum = Number(rerunDelayMs);
      if (!Number.isInteger(delayNum) || delayNum < 0) {
        nextFieldErrors.delayMs = '延迟毫秒数必须为非负整数';
      }
    }

    setRerunFieldErrors(nextFieldErrors);
    if (nextFieldErrors.delayMs || nextFieldErrors.params) {
      return;
    }

    rerunMutation.mutate({
      id: executionId,
      params: parsedParams,
      delayMs: delayNum,
      bizKey: rerunBizKey.trim() || undefined,
    });
  };

  // 动态切片内部阶段（Map / 单分片 / Reduce）不允许直接单实例重跑，仅支持对 SHARD_PARENT 续跑或整批重跑
  const isShardStageChild =
    exec?.executionKind === 'SHARD_MAP' ||
    exec?.executionKind === 'SHARD_TASK' ||
    exec?.executionKind === 'SHARD_REDUCE';
  const canRerunThisExec = canTrigger && !isShardStageChild;
  const isHttpJobRerunParamsLocked =
    exec?.handlerName === HTTP_JOB_HANDLER_NAME && !canWriteDefinition;
  const statusMeta = exec?.status ? EXECUTION_STATUS_META[exec.status] : undefined;
  const totalAttempts = Math.max(1, exec?.attempt ?? 1);

  const toggleCustomRerunForm = () => {
    setConfirmingRerun(false);
    setRerunFormOpen((prev) => {
      const next = !prev;
      if (next && !isHttpJobRerunParamsLocked && rerunParamsText.trim().length === 0) {
        // 预填原执行入参快照，方便用户在原值上微调而无需手动从零敲 JSON
        setRerunParamsText(prettyPrintJson(exec?.paramsSnapshot) || '');
      }
      return next;
    });
  };

  const handleExportLogs = async () => {
    const targetId = exec?.id;
    if (!targetId || !canReadLog || exportingLogs) {
      return;
    }
    setExportingLogs(true);
    setActionError(null);
    try {
      const { entries, resolvedAttempts } = await fetchAllExecutionLogs(
        targetId,
        totalAttempts,
        (id, params) => adminApi.listExecutionLogs(id, params),
      );
      if (executionIdRef.current !== targetId) {
        return;
      }
      const content = buildExecutionLogDocument(
        {
          executionId: targetId,
          definitionKey: exec.definitionKey,
          status: exec.status,
          totalAttempts: resolvedAttempts,
        },
        entries,
      );
      const filename = buildLogExportFilename(exec.definitionKey, targetId);
      triggerTextFileDownload(filename, content);
      notify('success', `已导出 ${entries.length.toLocaleString('zh-CN')} 行日志至 ${filename}`);
    } catch (err) {
      if (executionIdRef.current !== targetId) {
        return;
      }
      setActionError(err instanceof AdminApiError ? err.message : '导出执行日志失败');
    } finally {
      if (executionIdRef.current === targetId) {
        setExportingLogs(false);
      }
    }
  };

  return (
    <Dialog
      open={executionId !== null}
      onOpenChange={onOpenChange}
      variant="drawer"
      maxWidthClass="max-w-4xl"
      title={exec ? `执行详情：${exec.definitionKey}` : '执行详情'}
      description={executionId ? `执行实例 ID：${executionId}` : undefined}
      headerActions={
        historyStack.length > 0 ? (
          <Button type="button" size="sm" variant="secondary" onClick={navigateBackStack}>
            <ArrowLeft className="size-3.5" aria-hidden="true" />
            返回上一层 ({formatShortId(historyStack[historyStack.length - 1].id)})
          </Button>
        ) : undefined
      }
    >
      {detailQuery.isLoading ? (
        <DrawerSkeleton label="正在加载执行上下文..." />
      ) : !exec ? (
        <QueryErrorBanner
          title="加载执行详情失败"
          error={detailQuery.error ?? new Error('未找到记录')}
          retrying={detailQuery.isFetching}
          onRetry={() => void detailQuery.refetch()}
        />
      ) : (
        <div className="space-y-4">
          {detailQuery.isError && (
            <div
              role="alert"
              className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-700 dark:text-amber-300"
            >
              状态轮询暂时失败（已保留当前视图与日志流）：
              {detailQuery.error instanceof Error ? detailQuery.error.message : '网络异常'}
            </div>
          )}

          {/* 顶部状态栏与权限受控操作 */}
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3">
            <div className="flex flex-wrap items-center gap-2">
              {statusMeta && <Badge tone={statusMeta.tone}>{statusMeta.label}</Badge>}
              {exec.executionKind === 'BROADCAST_PARENT' && (
                <Badge tone="info">
                  <Radio className="size-3" aria-hidden="true" />
                  BROADCAST_PARENT 广播父实例
                </Badge>
              )}
              {exec.executionKind === 'BROADCAST_CHILD' && (
                <Badge tone="info" className="font-mono-tabular">
                  <Radio className="size-3" aria-hidden="true" />
                  BROADCAST_CHILD · {exec.targetNodeId ?? '未指定节点'}
                </Badge>
              )}
              {exec.executionKind === 'SHARD_PARENT' && (
                <Badge tone="info">
                  <LayoutGrid className="size-3" aria-hidden="true" />
                  SHARD_PARENT 切片父实例
                </Badge>
              )}
              {exec.executionKind === 'SHARD_MAP' && (
                <Badge tone="info">
                  <LayoutGrid className="size-3" aria-hidden="true" />
                  SHARD_MAP 拆片阶段
                </Badge>
              )}
              {exec.executionKind === 'SHARD_TASK' && (
                <Badge tone="info" className="font-mono-tabular">
                  <LayoutGrid className="size-3" aria-hidden="true" />
                  SHARD_TASK · 索引 {exec.shardIndex ?? 0}
                  {exec.shardTotal ? ` / 共 ${exec.shardTotal} 片` : ''}
                </Badge>
              )}
              {exec.executionKind === 'SHARD_REDUCE' && (
                <Badge tone="info">
                  <LayoutGrid className="size-3" aria-hidden="true" />
                  SHARD_REDUCE 汇总阶段
                </Badge>
              )}
              {exec.reusedSnapshot && (
                <Badge
                  tone="info"
                  className="border-violet-500/35 bg-violet-500/12 text-violet-700 dark:border-violet-400/35 dark:bg-violet-400/15 dark:text-violet-300"
                >
                  <History className="size-3" aria-hidden="true" />
                  复用快照
                </Badge>
              )}
              <Badge tone="neutral">{exec.active ? '活跃热表' : '历史冷表'}</Badge>
              {exec.cancelRequested && <Badge tone="warn">已请求取消</Badge>}
              {exec.parentExecutionId && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  onClick={() => drillToExecution(exec.parentExecutionId!, 'context')}
                  className="border border-[var(--brand)]/35 bg-[var(--brand-soft)] text-[var(--brand)] hover:bg-[var(--brand)]/15 hover:text-[var(--brand)] hover:underline"
                >
                  <ArrowLeft className="size-3.5" aria-hidden="true" />
                  {exec.executionKind === 'BROADCAST_CHILD'
                    ? '返回父广播实例'
                    : exec.executionKind?.startsWith('SHARD_')
                      ? '返回父切片实例'
                      : '返回父执行实例'}
                </Button>
              )}
              {exec.resumedFromExecutionId && (
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  onClick={() => drillToExecution(exec.resumedFromExecutionId!, 'context')}
                  className="border border-[var(--brand)]/35 bg-[var(--brand-soft)] text-[var(--brand)] hover:bg-[var(--brand)]/15 hover:text-[var(--brand)] hover:underline"
                >
                  <History className="size-3.5" aria-hidden="true" />
                  {exec.reusedSnapshot ? '溯源原分片快照' : '溯源原父实例'}
                </Button>
              )}
            </div>

            <div className="flex flex-wrap items-center gap-2">
              {canReadLog && (
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  disabled={exportingLogs}
                  onClick={() => void handleExportLogs()}
                >
                  <Download className="size-3.5" aria-hidden="true" />
                  {exportingLogs ? '导出中...' : '导出日志（.log）'}
                </Button>
              )}

              {canCancel && isActive && !confirmingCancel && (
                <Button
                  type="button"
                  size="sm"
                  variant="danger"
                  onClick={() => {
                    setConfirmingRerun(false);
                    setConfirmingCancel(true);
                  }}
                  disabled={cancelMutation.isPending}
                >
                  <StopCircle className="size-3.5" aria-hidden="true" />
                  取消执行
                </Button>
              )}
              {canCancel && isActive && confirmingCancel && (
                <div className="flex items-center gap-1.5">
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    onClick={() => setConfirmingCancel(false)}
                    disabled={cancelMutation.isPending}
                  >
                    放弃
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="danger"
                    onClick={() => cancelMutation.mutate(exec.id!)}
                    disabled={cancelMutation.isPending}
                  >
                    {cancelMutation.isPending ? '取消中...' : '确认取消'}
                  </Button>
                </div>
              )}

              {canRerunThisExec && !confirmingRerun && (
                <>
                  <Button
                    type="button"
                    size="sm"
                    variant="primary"
                    disabled={rerunMutation.isPending}
                    onClick={() => {
                      setActionError(null);
                      setRerunFormOpen(false);
                      setConfirmingRerun(true);
                    }}
                  >
                    <RotateCcw className="size-3.5" aria-hidden="true" />
                    人工重跑
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    onClick={toggleCustomRerunForm}
                  >
                    <Play className="size-3.5" aria-hidden="true" />
                    自定义重跑
                  </Button>
                </>
              )}
              {canRerunThisExec && confirmingRerun && (
                <div className="flex items-center gap-1.5">
                  <span className="text-[11px] text-[var(--text-secondary)]">按原入参派生重跑？</span>
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    onClick={() => setConfirmingRerun(false)}
                    disabled={rerunMutation.isPending}
                  >
                    放弃
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="primary"
                    disabled={rerunMutation.isPending}
                    onClick={() => {
                      setActionError(null);
                      rerunMutation.mutate({ id: exec.id! });
                    }}
                  >
                    {rerunMutation.isPending ? '重跑中...' : '确认重跑'}
                  </Button>
                </div>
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

          {rerunFormOpen && canRerunThisExec && (
            <form
              onSubmit={handleSubmitRerun}
              noValidate
              className="console-reveal-in space-y-3 rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] p-3.5"
            >
              <p className="text-xs font-semibold text-[var(--text-primary)]">
                派生新不可变 JobExecution（已预填原执行入参快照，留空将原样沿用）
              </p>
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <div className="space-y-1">
                  <label htmlFor="rerun-biz-key" className="block text-xs text-[var(--text-secondary)]">
                    新业务幂等键 (bizKey，可选)
                  </label>
                  <input
                    id="rerun-biz-key"
                    type="text"
                    value={rerunBizKey}
                    onChange={(e) => setRerunBizKey(e.target.value)}
                    placeholder="rerun-order-001"
                    className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
                  />
                </div>
                <div className="space-y-1">
                  <label htmlFor="rerun-delay-ms" className="block text-xs text-[var(--text-secondary)]">
                    延迟毫秒数（可选）
                  </label>
                  <input
                    id="rerun-delay-ms"
                    type="number"
                    min={0}
                    step={1}
                    value={rerunDelayMs}
                    aria-invalid={rerunFieldErrors.delayMs ? 'true' : 'false'}
                    aria-describedby={rerunFieldErrors.delayMs ? 'rerun-delay-ms-err' : undefined}
                    onChange={(e) => {
                      setRerunDelayMs(e.target.value);
                      if (rerunFieldErrors.delayMs) {
                        setRerunFieldErrors((prev) => ({ ...prev, delayMs: undefined }));
                      }
                    }}
                    placeholder="0"
                    className="console-field-input h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)]"
                  />
                  {rerunFieldErrors.delayMs && (
                    <p id="rerun-delay-ms-err" role="alert" className="text-xs text-[var(--status-danger)]">
                      {rerunFieldErrors.delayMs}
                    </p>
                  )}
                </div>
              </div>
              <div className="space-y-1.5">
                <label htmlFor="rerun-params" className="block text-xs text-[var(--text-secondary)]">
                  {isHttpJobRerunParamsLocked ? '原执行入参快照（只读）' : '覆盖入参 JSON（可选）'}
                </label>
                {isHttpJobRerunParamsLocked && (
                  <p
                    id="rerun-params-lock-note"
                    role="note"
                    className="flex items-start gap-1.5 rounded-md border border-amber-500/35 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-800 dark:text-amber-200"
                  >
                    <Lock className="mt-0.5 size-3.5 shrink-0 text-amber-600 dark:text-amber-400" aria-hidden="true" />
                    <span>
                      缺少 <code className="font-mono-tabular font-semibold">ateng-job:definition:write</code>{' '}
                      权限时重跑 <code className="font-mono-tabular font-semibold">HttpJob</code> 不可修改参数，将严格沿用原执行快照。
                    </span>
                  </p>
                )}
                <textarea
                  id="rerun-params"
                  rows={5}
                  readOnly={isHttpJobRerunParamsLocked}
                  spellCheck={false}
                  value={isHttpJobRerunParamsLocked ? prettyPrintJson(exec.paramsSnapshot) || '{}' : rerunParamsText}
                  aria-invalid={rerunFieldErrors.params ? 'true' : 'false'}
                  aria-describedby={
                    isHttpJobRerunParamsLocked
                      ? 'rerun-params-lock-note'
                      : rerunFieldErrors.params
                        ? 'rerun-params-err'
                        : undefined
                  }
                  onChange={(e) => {
                    if (isHttpJobRerunParamsLocked) return;
                    setRerunParamsText(e.target.value);
                    if (rerunFieldErrors.params) {
                      setRerunFieldErrors((prev) => ({ ...prev, params: undefined }));
                    }
                  }}
                  placeholder={prettyPrintJson(exec.paramsSnapshot) || '{}'}
                  className={cn(
                    'console-field-input w-full rounded-md border border-[var(--border-strong)] p-2.5 text-xs font-mono-tabular',
                    isHttpJobRerunParamsLocked
                      ? 'bg-[var(--surface-canvas)] text-[var(--text-secondary)]'
                      : 'bg-[var(--surface-panel)] text-[var(--text-primary)]',
                  )}
                />
                {rerunFieldErrors.params && (
                  <p id="rerun-params-err" role="alert" className="text-xs text-[var(--status-danger)]">
                    {rerunFieldErrors.params}
                  </p>
                )}
              </div>
              <div className="flex items-center justify-end gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  onClick={() => {
                    setRerunFormOpen(false);
                    setRerunFieldErrors({});
                    setActionError(null);
                  }}
                >
                  收起
                </Button>
                <Button type="submit" size="sm" variant="primary" disabled={rerunMutation.isPending}>
                  确认派生重跑
                </Button>
              </div>
            </form>
          )}

          {/* WAI-ARIA Tabs：上下文现场 / 实时日志 */}
          <div
            role="tablist"
            aria-label="执行详情面板"
            className="flex items-center gap-4 border-b border-[var(--border-subtle)]"
            onKeyDown={(e) => {
              if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
                e.preventDefault();
                const next = activeTab === 'context' ? 'logs' : 'context';
                setActiveTab(next);
                document.getElementById(`${tabIdPrefix}-tab-${next}`)?.focus();
              }
            }}
          >
            <button
              id={`${tabIdPrefix}-tab-context`}
              type="button"
              role="tab"
              aria-selected={activeTab === 'context'}
              aria-controls={`${tabIdPrefix}-panel-context`}
              tabIndex={activeTab === 'context' ? 0 : -1}
              onClick={() => setActiveTab('context')}
              className={cn(
                'relative pb-2.5 text-xs font-medium transition-colors cursor-pointer',
                activeTab === 'context'
                  ? 'text-[var(--brand)] after:absolute after:inset-x-0 after:bottom-0 after:border-b-2 after:border-[var(--brand)]'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
              )}
            >
              上下文与 Attempt 轨迹
            </button>
            <button
              id={`${tabIdPrefix}-tab-logs`}
              type="button"
              role="tab"
              aria-selected={activeTab === 'logs'}
              aria-controls={`${tabIdPrefix}-panel-logs`}
              tabIndex={activeTab === 'logs' ? 0 : -1}
              onClick={() => setActiveTab('logs')}
              className={cn(
                'relative inline-flex items-center gap-1.5 pb-2.5 text-xs font-medium transition-colors cursor-pointer',
                activeTab === 'logs'
                  ? 'text-[var(--brand)] after:absolute after:inset-x-0 after:bottom-0 after:border-b-2 after:border-[var(--brand)]'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
              )}
            >
              <Terminal className="size-3.5" aria-hidden="true" />
              实时日志
            </button>
          </div>

          {activeTab === 'context' ? (
            <div
              id={`${tabIdPrefix}-panel-context`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-context`}
              className="console-reveal-in space-y-4"
            >
              {/* 关键元信息网格（支持关联实体跨页直达） */}
              <dl className="grid grid-cols-1 gap-x-4 gap-y-2.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5 text-xs sm:grid-cols-2">
                <MetaItem
                  label="执行 ID"
                  value={exec.id ?? '—'}
                  mono
                  copyable
                  copied={copiedKey === 'id'}
                  onCopy={() => exec.id && void handleCopy('id', exec.id)}
                />
                <MetaItem
                  label="定义键"
                  value={exec.definitionKey ?? '—'}
                  mono
                  linkTo={
                    exec.definitionKey
                      ? `/definitions?inspect=${encodeURIComponent(exec.definitionKey)}`
                      : undefined
                  }
                  onBeforeNavigate={() => onOpenChange(false)}
                />
                <MetaItem
                  label="工作组 (WorkerGroup)"
                  value={exec.workerGroup ?? 'default'}
                  mono
                  linkTo={`/definitions?workerGroup=${encodeURIComponent(exec.workerGroup ?? 'default')}`}
                  onBeforeNavigate={() => onOpenChange(false)}
                />
                <MetaItem label="处理器 (JobHandler)" value={exec.handlerName ?? '—'} mono />
                <MetaItem label="触发来源" value={exec.triggerSource ?? '—'} />
                <MetaItem label="触发人" value={exec.triggeredBy ?? 'system'} mono />
                <MetaItem label="执行形态 (executionKind)" value={exec.executionKind ?? 'STANDARD'} mono />
                {exec.executionKind === 'WORKFLOW_NODE' && exec.rootExecutionId && (
                  <MetaItem
                    label="所属工作流运行 (WorkflowRun)"
                    value={`${exec.rootExecutionId}${exec.workflowNodeId ? ` · 节点 ${exec.workflowNodeId}` : ''}`}
                    mono
                    linkTo={`/workflows?tab=runs&runId=${encodeURIComponent(exec.rootExecutionId)}`}
                    onBeforeNavigate={() => onOpenChange(false)}
                  />
                )}
                {exec.shardIndex !== undefined && exec.shardIndex !== null && (
                  <MetaItem
                    label="分片位置 (shardIndex / shardTotal)"
                    value={`索引 ${exec.shardIndex}${exec.shardTotal ? ` / 共 ${exec.shardTotal} 片` : ''}`}
                    mono
                  />
                )}
                {exec.resumedFromExecutionId && (
                  <MetaItem
                    label="续跑源实例 (resumedFromExecutionId)"
                    value={exec.resumedFromExecutionId}
                    mono
                    copyable
                    copied={copiedKey === 'resumedFrom'}
                    onCopy={() => void handleCopy('resumedFrom', exec.resumedFromExecutionId!)}
                  />
                )}
                {exec.targetNodeId && (
                  <MetaItem
                    label="目标节点 (targetNodeId)"
                    value={exec.targetNodeId}
                    mono
                    linkTo={`/nodes?nodeId=${encodeURIComponent(exec.targetNodeId)}`}
                    onBeforeNavigate={() => onOpenChange(false)}
                  />
                )}
                <MetaItem label="业务幂等键 (bizKey)" value={exec.bizKey ?? '—'} mono />
                <MetaItem
                  label="执行节点 (leaseOwner)"
                  value={exec.leaseOwner ?? '—'}
                  mono
                  linkTo={
                    exec.leaseOwner
                      ? `/nodes?nodeId=${encodeURIComponent(exec.leaseOwner)}`
                      : undefined
                  }
                  onBeforeNavigate={() => onOpenChange(false)}
                  copyable={Boolean(exec.leaseOwner)}
                  copied={copiedKey === 'leaseOwner'}
                  onCopy={exec.leaseOwner ? () => void handleCopy('leaseOwner', exec.leaseOwner!) : undefined}
                />
                <MetaItem label="计划触发" value={formatEpochMs(exec.scheduledAt)} mono />
                <MetaItem label="开始时间" value={formatEpochMs(exec.startedAt)} mono />
                <MetaItem label="结束时间" value={formatEpochMs(exec.finishedAt)} mono />
                <MetaItem
                  label="执行耗时"
                  value={formatExecutionDuration(exec.startedAt, exec.finishedAt, liveNowMs)}
                  mono
                />
                <MetaItem
                  label="TraceParent"
                  value={exec.traceParent ?? '—'}
                  mono
                  copyable={Boolean(exec.traceParent)}
                  copied={copiedKey === 'traceParent'}
                  onCopy={
                    exec.traceParent ? () => void handleCopy('traceParent', exec.traceParent!) : undefined
                  }
                />
                <MetaItem
                  label="故障转移 / 业务重试上限"
                  value={`${exec.failoverAttempts ?? 0} / ${exec.maxRetries ?? 0}`}
                  mono
                />
              </dl>

              {/* 广播父执行内嵌子执行进度、子日志跳转与单节点定向重跑 */}
              {exec.executionKind === 'BROADCAST_PARENT' && exec.id && (
                <BroadcastChildrenPanel
                  key={exec.id}
                  parentExecutionId={exec.id}
                  parentStatus={exec.status}
                  canTrigger={canTrigger}
                  canReadLog={canReadLog}
                  onSelectChild={(childId, tab) => drillToExecution(childId, tab)}
                />
              )}

              {/* 动态切片父执行内嵌实时进度条、状态筛选分页表格、单分片钻取与续跑失败分片 */}
              {exec.executionKind === 'SHARD_PARENT' && exec.id && (
                <ShardingShardsPanel
                  key={exec.id}
                  parentExecutionId={exec.id}
                  parentStatus={exec.status}
                  canTrigger={canTrigger}
                  canReadLog={canReadLog}
                  onSelectExecution={(targetId, tab) => drillToExecution(targetId, tab)}
                  onResumedParent={(newParentId) => drillToExecution(newParentId, 'context')}
                />
              )}

              {/* Attempt 分段轨迹 */}
              <section className="space-y-2">
                <h3 className="text-xs font-semibold text-[var(--text-primary)]">
                  {exec.reusedSnapshot
                    ? '执行轨迹（复用快照）'
                    : `Attempt 分段轨迹（共 ${totalAttempts} 次）`}
                </h3>
                {exec.reusedSnapshot ? (
                  <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-violet-500/30 bg-violet-500/8 px-3 py-2.5 text-xs">
                    <div className="flex items-center gap-2 text-[var(--text-secondary)]">
                      <History className="size-3.5 text-violet-600 dark:text-violet-300" aria-hidden="true" />
                      <span>本分片直接继承原成功分片快照，未触发新一轮 Worker 执行。</span>
                    </div>
                    {exec.resumedFromExecutionId && (
                      <Button
                        type="button"
                        size="sm"
                        variant="ghost"
                        onClick={() => drillToExecution(exec.resumedFromExecutionId!, 'logs')}
                        className="border border-[var(--brand)]/35 bg-[var(--brand-soft)] text-[var(--brand)] hover:bg-[var(--brand)]/15 hover:text-[var(--brand)] hover:underline"
                      >
                        查看原分片日志
                      </Button>
                    )}
                  </div>
                ) : (
                  <ol className="space-y-1.5">
                    {Array.from({ length: totalAttempts }, (_, idx) => {
                      const attemptNo = idx + 1;
                      const isLatest = attemptNo === totalAttempts;
                      return (
                        <li
                          key={attemptNo}
                          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 text-xs"
                        >
                          <div className="flex items-center gap-2">
                            <Badge tone={isLatest ? statusMeta?.tone ?? 'neutral' : 'neutral'}>
                              Attempt #{attemptNo}
                            </Badge>
                            <span className="text-[var(--text-secondary)]">
                              {isLatest
                                ? `${isActive ? '当前状态' : '最终状态'}：${exec.status}${exec.finishedAt !== undefined && exec.finishedAt !== null ? `（耗时 ${formatDurationMs(exec.finishedAt - (exec.startedAt ?? exec.finishedAt))}）` : ''}`
                                : '历史重试分段（已留痕）'}
                            </span>
                          </div>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            onClick={() => {
                              setLogAttemptFilter(attemptNo);
                              setActiveHighlightSeq(null);
                              setActiveHighlightAttempt(null);
                              setActiveTab('logs');
                            }}
                          >
                            查看日志
                          </Button>
                        </li>
                      );
                    })}
                  </ol>
                )}
              </section>

              {/* 入参快照 */}
              <section className="space-y-1.5">
                <div className="flex items-center justify-between">
                  <h3 className="text-xs font-semibold text-[var(--text-primary)]">入参快照 (paramsSnapshot)</h3>
                  {exec.paramsSnapshot && (
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() => void handleCopy('params', prettyPrintJson(exec.paramsSnapshot))}
                    >
                      {copiedKey === 'params' ? (
                        <Check className="size-3.5 text-emerald-600 dark:text-emerald-300" aria-hidden="true" />
                      ) : (
                        <Copy className="size-3.5" aria-hidden="true" />
                      )}
                      {copiedKey === 'params' ? '已复制' : '复制'}
                    </Button>
                  )}
                </div>
                <pre className="max-h-48 overflow-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3 font-mono-tabular text-xs text-[var(--text-primary)]">
                  {prettyPrintJson(exec.paramsSnapshot) || '（无入参）'}
                </pre>
              </section>

              {/* 结构化输出 JSON */}
              {exec.outputJson && (
                <section data-testid="execution-output-json" className="space-y-1.5">
                  <div className="flex items-center justify-between">
                    <h3 className="inline-flex items-center gap-1.5 text-xs font-semibold text-[var(--text-primary)]">
                      <Braces className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                      结构化输出 (outputJson)
                    </h3>
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() => void handleCopy('outputJson', prettyPrintJson(exec.outputJson))}
                    >
                      {copiedKey === 'outputJson' ? (
                        <Check className="size-3.5 text-emerald-600 dark:text-emerald-300" aria-hidden="true" />
                      ) : (
                        <Copy className="size-3.5" aria-hidden="true" />
                      )}
                      {copiedKey === 'outputJson' ? '已复制' : '复制'}
                    </Button>
                  </div>
                  <pre className="max-h-56 overflow-auto rounded-lg border border-emerald-500/30 bg-[var(--surface-canvas)] p-3 font-mono-tabular text-xs text-[var(--text-primary)]">
                    {prettyPrintJson(exec.outputJson)}
                  </pre>
                </section>
              )}

              {/* 执行结果摘要 */}
              {exec.resultSummary && (
                <section className="space-y-1.5">
                  <h3 className="text-xs font-semibold text-[var(--text-primary)]">结果摘要</h3>
                  <p className="rounded-lg border border-emerald-500/35 bg-emerald-500/10 px-3 py-2 font-mono-tabular text-xs text-emerald-700 dark:text-emerald-300">
                    {exec.resultSummary}
                  </p>
                </section>
              )}

              {/* 错误码、摘要与完整堆栈（支持一键复制堆栈） */}
              {(exec.errorCode || exec.errorMessage || exec.errorStack) && (
                <section className="space-y-1.5">
                  <div className="flex items-center justify-between">
                    <h3 className="text-xs font-semibold text-rose-700 dark:text-rose-300">错误现场</h3>
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() =>
                        void handleCopy(
                          'errorStack',
                          [
                            exec.errorCode ? `[${exec.errorCode}]` : '',
                            exec.errorMessage ?? '',
                            exec.errorStack ?? '',
                          ]
                            .filter(Boolean)
                            .join('\n'),
                        )
                      }
                    >
                      {copiedKey === 'errorStack' ? (
                        <Check className="size-3.5 text-emerald-500" aria-hidden="true" />
                      ) : (
                        <Copy className="size-3.5" aria-hidden="true" />
                      )}
                      {copiedKey === 'errorStack' ? '已复制' : '复制堆栈'}
                    </Button>
                  </div>
                  <div className="space-y-2 rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs">
                    {exec.errorCode && (
                      <p className="font-mono-tabular font-semibold text-rose-700 dark:text-rose-300">
                        错误码：{exec.errorCode}
                      </p>
                    )}
                    {exec.errorMessage && (
                      <p className="break-words text-rose-700 dark:text-rose-300">{exec.errorMessage}</p>
                    )}
                    {exec.errorStack && (
                      <pre className="max-h-60 overflow-auto rounded bg-[var(--surface-canvas)] p-2.5 font-mono-tabular text-[11px] leading-5 text-rose-700 dark:text-rose-300">
                        {exec.errorStack}
                      </pre>
                    )}
                  </div>
                </section>
              )}
            </div>
          ) : (
            <div
              id={`${tabIdPrefix}-panel-logs`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-logs`}
            >
              <ExecutionLogTerminal
                executionId={exec.id!}
                definitionKey={exec.definitionKey}
                latestAttempt={totalAttempts}
                canReadLog={canReadLog}
                initialAttemptFilter={logAttemptFilter}
                highlightSeq={activeHighlightSeq}
                highlightAttempt={activeHighlightAttempt}
              />
            </div>
          )}
        </div>
      )}
    </Dialog>
  );
}

function MetaItem({
  label,
  value,
  mono = false,
  copyable = false,
  copied = false,
  onCopy,
  linkTo,
  onBeforeNavigate,
}: {
  label: string;
  value: string;
  mono?: boolean;
  copyable?: boolean;
  copied?: boolean;
  onCopy?: () => void;
  linkTo?: string;
  onBeforeNavigate?: () => void;
}) {
  return (
    <div className="min-w-0">
      <dt className="text-[11px] text-[var(--text-muted)]">{label}</dt>
      <dd className="mt-0.5 flex min-w-0 items-center gap-1.5">
        {linkTo ? (
          <SafeRouterTrigger
            to={linkTo}
            label={value}
            mono={mono}
            onBeforeNavigate={onBeforeNavigate}
          />
        ) : (
          <span title={value} className={cn('truncate text-[var(--text-primary)]', mono && 'font-mono-tabular')}>
            {value}
          </span>
        )}
        {copyable && onCopy && (
          <button
            type="button"
            aria-label={`复制 ${label}`}
            onClick={onCopy}
            className="shrink-0 text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
          >
            {copied ? (
              <Check className="size-3.5 text-emerald-600 dark:text-emerald-300" aria-hidden="true" />
            ) : (
              <Copy className="size-3.5" aria-hidden="true" />
            )}
          </button>
        )}
      </dd>
    </div>
  );
}
