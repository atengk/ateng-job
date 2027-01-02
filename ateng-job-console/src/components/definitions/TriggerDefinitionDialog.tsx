/**
 * 手动触发任务弹窗：首帧直接复用列表已返回的 Schema / 默认参数实现零二次跳动渲染，
 * 针对内置 HttpJob (`ateng.http`) 直接启用结构化可视化编辑器避免降级黄条，
 * 触发后支持实时耗时跳动、协作取消、再次触发与直达详情/实时日志的调试闭环。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  AlertTriangle,
  Check,
  CheckCircle2,
  Clock,
  Copy,
  Eye,
  Loader2,
  Lock,
  Play,
  RotateCcw,
  StopCircle,
  Terminal,
  XCircle,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type BizKeyConflictPolicy,
  type JobDefinitionResponse,
  type JobExecutionResponse,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { formatExecutionDuration, prettyPrintJson } from '../../utils/format';
import { useServerNowTick } from '../../utils/serverClock';
import {
  HTTP_JOB_HANDLER_NAME,
  parseHttpJobParamsJson,
  serializeHttpJobDraft,
} from '../../utils/httpJobParams';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Badge';
import { SchemaDynamicForm } from '../schema-form/SchemaDynamicForm';
import { HttpJobParamsEditor } from './HttpJobParamsEditor';

export interface TriggerDefinitionDialogProps {
  target: JobDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onTriggered: (execution: JobExecutionResponse) => void;
  onInspectLogs?: (executionId: string) => void;
  /** 可选直达执行详情（支持指定打开 context 或 logs 标签页）。 */
  onInspectDetail?: (executionId: string, tab: 'context' | 'logs') => void;
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

export function TriggerDefinitionDialog({
  target,
  onOpenChange,
  onTriggered,
  onInspectLogs,
  onInspectDetail,
}: TriggerDefinitionDialogProps) {
  const { hasPermission, notify } = useConsole();
  const queryClient = useQueryClient();
  const canWriteDefinition = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canCancel = hasPermission(JOB_PERMISSIONS.EXECUTION_CANCEL);

  const open = target !== null;
  const definitionKey = target?.definitionKey ?? '';
  const isHttpJob = target?.handlerName === HTTP_JOB_HANDLER_NAME;
  const hasInlineSchema = Boolean(target?.paramsSchema && target.paramsSchema.trim().length > 0);

  // 仅当目标不是 HttpJob 且列表 DTO 尚未携带 paramsSchema 时才按需补拉，并开启 30s 缓存防止二次抖动重挂载
  const schemaQuery = useQuery({
    queryKey: ['definition-schema', definitionKey],
    queryFn: () => adminApi.getDefinitionSchema(definitionKey),
    enabled: open && definitionKey.length > 0 && !isHttpJob && !hasInlineSchema,
    staleTime: 30_000,
  });

  const resolvedHandlerName = target?.handlerName ?? schemaQuery.data?.handlerName;
  const isHttpJobEffective = resolvedHandlerName === HTTP_JOB_HANDLER_NAME;
  const isHttpJobParamsLocked = isHttpJobEffective && !canWriteDefinition;

  const effectiveSchemaJson = target?.paramsSchema ?? schemaQuery.data?.paramsSchema;
  const effectiveDefaultParams = target?.defaultParams ?? schemaQuery.data?.defaultParams;
  const defaultParamsPreview = prettyPrintJson(effectiveDefaultParams);

  const [bizKey, setBizKey] = useState('');
  const [delayMs, setDelayMs] = useState('');
  const [conflictPolicy, setConflictPolicy] = useState<BizKeyConflictPolicy>('IGNORE_EXISTING');
  const [httpParamsJson, setHttpParamsJson] = useState('');
  const [httpParamsError, setHttpParamsError] = useState<string | undefined>(undefined);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [createdExecution, setCreatedExecution] = useState<JobExecutionResponse | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (open) {
      setBizKey('');
      setDelayMs('');
      setConflictPolicy('IGNORE_EXISTING');
      setHttpParamsJson(prettyPrintJson(target?.defaultParams) || '');
      setHttpParamsError(undefined);
      setSubmitError(null);
      setCreatedExecution(null);
      setCopied(false);
    }
  }, [open, definitionKey, target?.defaultParams]);

  // 触发成功后实时轮询追踪当前执行实例直至进入终态
  const liveExecutionQuery = useQuery({
    queryKey: ['triggered-execution-live', createdExecution?.id],
    queryFn: () => adminApi.getExecution(createdExecution!.id!),
    enabled: open && Boolean(createdExecution?.id),
    refetchInterval: (query) => {
      const st = query.state.data?.status ?? createdExecution?.status;
      return st === 'PENDING' || st === 'RUNNING' ? 600 : false;
    },
  });

  const trackedExecution = liveExecutionQuery.data ?? createdExecution;
  const isTrackedActive =
    trackedExecution?.status === 'PENDING' || trackedExecution?.status === 'RUNNING';
  const liveNowMs = useServerNowTick(isTrackedActive ? 1000 : 60_000);

  const cancelMutation = useMutation({
    mutationFn: (id: string) => adminApi.cancelExecution(id),
    onSuccess: (res, id) => {
      void queryClient.invalidateQueries({ queryKey: ['triggered-execution-live', id] });
      void queryClient.invalidateQueries({ queryKey: ['executions'] });
      const msg =
        res.result === 'CANCELLED_IMMEDIATELY'
          ? '已立即取消待执行实例'
          : res.result === 'CANCEL_REQUESTED'
            ? '已下发协作取消信号'
            : '执行实例已结束';
      notify('success', msg);
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '取消执行失败');
    },
  });

  const handleSubmit = async (params: Record<string, unknown> | undefined) => {
    if (!target?.definitionKey) return;
    setSubmitError(null);

    let parsedDelayMs: number | undefined;
    if (delayMs.trim().length > 0) {
      parsedDelayMs = Number(delayMs);
      if (!Number.isFinite(parsedDelayMs) || parsedDelayMs < 0) {
        setSubmitError('延迟毫秒数必须为大于等于 0 的数字');
        return;
      }
    }

    setSubmitting(true);
    try {
      const exec = await adminApi.triggerDefinition(target.definitionKey, {
        params,
        bizKey: bizKey.trim() || undefined,
        delayMs: parsedDelayMs,
        conflictPolicy: bizKey.trim() ? conflictPolicy : undefined,
      });
      setCreatedExecution(exec);
      onTriggered(exec);
    } catch (err) {
      setSubmitError(err instanceof AdminApiError ? err.message : '手动触发失败，请稍后重试');
    } finally {
      setSubmitting(false);
    }
  };

  const handleSubmitHttpJob = async (event: React.FormEvent) => {
    event.preventDefault();
    setHttpParamsError(undefined);
    setSubmitError(null);

    const trimmed = httpParamsJson.trim();
    if (trimmed.length === 0) {
      await handleSubmit(undefined);
      return;
    }
    const parsedHttp = parseHttpJobParamsJson(trimmed);
    if (!parsedHttp.ok) {
      setHttpParamsError(parsedHttp.error);
      return;
    }
    const serialized = serializeHttpJobDraft(parsedHttp.draft);
    if (!serialized.ok) {
      setHttpParamsError(Object.values(serialized.fieldErrors)[0]);
      return;
    }
    try {
      const parsedObj = JSON.parse(serialized.json) as Record<string, unknown>;
      await handleSubmit(parsedObj);
    } catch {
      setHttpParamsError('HttpJob 参数序列化失败，请检查 JSON 语法');
    }
  };

  const copyExecutionId = async () => {
    if (!trackedExecution?.id || !navigator.clipboard) return;
    try {
      await navigator.clipboard.writeText(trackedExecution.id);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      // 忽略无剪贴板权限环境
    }
  };

  const renderTrackingStatus = (exec: JobExecutionResponse) => {
    const status = exec.status ?? 'PENDING';
    if (status === 'SUCCEEDED') {
      return {
        tone: 'ok' as const,
        title: '任务已执行成功',
        boxClass: 'border-emerald-500/35 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300',
        icon: <CheckCircle2 className="mt-0.5 size-5 shrink-0 text-emerald-500" aria-hidden="true" />,
      };
    }
    if (status === 'FAILED') {
      return {
        tone: 'danger' as const,
        title: '任务执行失败',
        boxClass: 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300',
        icon: <XCircle className="mt-0.5 size-5 shrink-0 text-rose-500" aria-hidden="true" />,
      };
    }
    if (status === 'CANCELLED' || status === 'DISCARDED') {
      return {
        tone: 'warn' as const,
        title: status === 'CANCELLED' ? '任务已取消' : '任务已被并发策略丢弃',
        boxClass: 'border-amber-500/35 bg-amber-500/10 text-amber-700 dark:text-amber-300',
        icon: <AlertCircle className="mt-0.5 size-5 shrink-0 text-amber-500" aria-hidden="true" />,
      };
    }
    if (status === 'RUNNING') {
      return {
        tone: 'info' as const,
        title: '工作节点正在执行中...',
        boxClass: 'border-sky-500/35 bg-sky-500/10 text-sky-700 dark:text-sky-300',
        icon: <Loader2 className="mt-0.5 size-5 shrink-0 animate-spin text-sky-500" aria-hidden="true" />,
      };
    }
    return {
      tone: 'info' as const,
      title: '执行实例已入队，等待工作节点认领...',
      boxClass: 'border-sky-500/35 bg-sky-500/10 text-sky-700 dark:text-sky-300',
      icon: <Clock className="mt-0.5 size-5 shrink-0 text-sky-500" aria-hidden="true" />,
    };
  };

  const zeroOnlineWorkers =
    target !== null &&
    ((target.onlineWorkerCount !== undefined && target.onlineWorkerCount === 0) ||
      (target.groupOnlineWorkerCount !== undefined && target.groupOnlineWorkerCount === 0));

  const advancedFieldsSection = (
    <details className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2.5">
      <summary className="cursor-pointer text-xs font-medium text-[var(--text-secondary)]">
        高级选项（bizKey 幂等与延迟触发）
      </summary>
      <div className="mt-3 grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div className="space-y-1">
          <label htmlFor="trigger-biz-key" className="block text-xs text-[var(--text-secondary)]">
            业务幂等键 (bizKey)
          </label>
          <input
            id="trigger-biz-key"
            type="text"
            value={bizKey}
            onChange={(e) => setBizKey(e.target.value)}
            className={`${INPUT_CLASS} font-mono-tabular`}
            placeholder="可选"
          />
        </div>
        <div className="space-y-1">
          <label htmlFor="trigger-delay-ms" className="block text-xs text-[var(--text-secondary)]">
            延迟执行（毫秒）
          </label>
          <input
            id="trigger-delay-ms"
            type="number"
            min={0}
            value={delayMs}
            onChange={(e) => setDelayMs(e.target.value)}
            className={`${INPUT_CLASS} font-mono-tabular`}
            placeholder="0（立即）"
          />
        </div>
        {bizKey.trim().length > 0 && (
          <div className="space-y-1 sm:col-span-2">
            <label htmlFor="trigger-conflict-policy" className="block text-xs text-[var(--text-secondary)]">
              活跃态 bizKey 冲突策略
            </label>
            <select
              id="trigger-conflict-policy"
              value={conflictPolicy}
              onChange={(e) => setConflictPolicy(e.target.value as BizKeyConflictPolicy)}
              className={INPUT_CLASS}
            >
              <option value="IGNORE_EXISTING">IGNORE_EXISTING（返回既有活跃实例）</option>
              <option value="RESCHEDULE_IF_PENDING">RESCHEDULE_IF_PENDING（待执行则改期）</option>
            </select>
          </div>
        )}
      </div>
    </details>
  );

  // 广播 / 切片父实例默认聚焦上下文进度面板，普通任务默认直达实时日志
  const isCompositeParent =
    trackedExecution?.executionKind === 'BROADCAST_PARENT' ||
    trackedExecution?.executionKind === 'SHARD_PARENT';

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={`手动触发：${target?.displayName ?? target?.definitionKey ?? ''}`}
      description={`定义键 ${definitionKey} · 工作组 ${target?.workerGroup ?? 'default'}`}
      maxWidthClass={isHttpJobEffective && canWriteDefinition ? 'max-w-2xl' : 'max-w-xl'}
    >
      {trackedExecution ? (
        (() => {
          const ui = renderTrackingStatus(trackedExecution);
          return (
            <div className="space-y-4 py-1">
              <div role="status" className={`flex items-start gap-3 rounded-xl border p-4 text-sm ${ui.boxClass}`}>
                {ui.icon}
                <div className="min-w-0 flex-1 space-y-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <p className="font-semibold">{ui.title}</p>
                    <Badge tone={ui.tone}>{trackedExecution.status}</Badge>
                  </div>
                  <p className="font-mono-tabular break-all text-xs opacity-90">
                    executionId:{' '}
                    <span data-testid="triggered-execution-id" className="font-semibold">
                      {trackedExecution.id}
                    </span>
                  </p>
                  <div className="flex flex-wrap items-center gap-x-4 gap-y-1 font-mono-tabular text-xs opacity-85">
                    <span>来源：{trackedExecution.triggerSource ?? 'MANUAL'}</span>
                    <span>尝试：#{trackedExecution.attempt ?? 1}</span>
                    {trackedExecution.startedAt && (
                      <span>
                        耗时：
                        {formatExecutionDuration(
                          trackedExecution.startedAt,
                          trackedExecution.finishedAt,
                          liveNowMs,
                        )}
                      </span>
                    )}
                    {trackedExecution.leaseOwner && <span>节点：{trackedExecution.leaseOwner}</span>}
                  </div>
                  {trackedExecution.resultSummary && (
                    <p className="rounded-lg bg-black/5 px-2.5 py-1.5 font-mono-tabular text-xs dark:bg-white/5">
                      结果摘要：{trackedExecution.resultSummary}
                    </p>
                  )}
                  {trackedExecution.errorMessage && (
                    <p className="rounded-lg bg-rose-500/15 px-2.5 py-1.5 font-mono-tabular text-xs">
                      {trackedExecution.errorCode ? `[${trackedExecution.errorCode}] ` : ''}
                      {trackedExecution.errorMessage}
                    </p>
                  )}
                </div>
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
                <div className="flex flex-wrap items-center gap-2">
                  <Button type="button" variant="secondary" size="sm" onClick={copyExecutionId}>
                    {copied ? (
                      <Check className="size-3.5 text-emerald-500" aria-hidden="true" />
                    ) : (
                      <Copy className="size-3.5" aria-hidden="true" />
                    )}
                    {copied ? '已复制' : '复制 ID'}
                  </Button>
                  {canCancel && isTrackedActive && trackedExecution.id && (
                    <Button
                      type="button"
                      variant="danger"
                      size="sm"
                      disabled={cancelMutation.isPending}
                      onClick={() => cancelMutation.mutate(trackedExecution.id!)}
                    >
                      <StopCircle className="size-3.5" aria-hidden="true" />
                      {cancelMutation.isPending ? '取消中...' : '取消执行'}
                    </Button>
                  )}
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    onClick={() => {
                      setCreatedExecution(null);
                      setSubmitError(null);
                    }}
                  >
                    <RotateCcw className="size-3.5" aria-hidden="true" />
                    再次触发
                  </Button>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                  <Button type="button" variant="secondary" size="sm" onClick={() => onOpenChange(false)}>
                    完成
                  </Button>
                  {trackedExecution.id && onInspectDetail && (
                    <Button
                      type="button"
                      variant={isCompositeParent ? 'primary' : 'secondary'}
                      size="sm"
                      onClick={() => {
                        const execId = trackedExecution.id!;
                        onOpenChange(false);
                        onInspectDetail(execId, 'context');
                      }}
                    >
                      <Eye className="size-3.5" aria-hidden="true" />
                      查看详情
                    </Button>
                  )}
                  {trackedExecution.id && (onInspectLogs || onInspectDetail) && (
                    <Button
                      type="button"
                      variant={isCompositeParent ? 'secondary' : 'primary'}
                      size="sm"
                      onClick={() => {
                        const execId = trackedExecution.id!;
                        onOpenChange(false);
                        if (onInspectDetail) {
                          onInspectDetail(execId, 'logs');
                        } else {
                          onInspectLogs?.(execId);
                        }
                      }}
                    >
                      <Terminal className="size-3.5" aria-hidden="true" />
                      查看实时日志
                    </Button>
                  )}
                </div>
              </div>
            </div>
          );
        })()
      ) : (
        <div className="space-y-4">
          {zeroOnlineWorkers && (
            <div
              role="status"
              className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200"
            >
              <AlertTriangle className="mt-0.5 size-4 shrink-0 text-amber-600 dark:text-amber-400" aria-hidden="true" />
              <span>
                当前工作组 <code className="font-mono-tabular font-semibold">{target?.workerGroup ?? 'default'}</code>{' '}
                暂无在线可执行节点，触发后实例将暂留 <code className="font-mono-tabular font-semibold">PENDING</code>{' '}
                等待节点恢复在线后自动认领。
              </span>
            </div>
          )}

          {schemaQuery.isError && !hasInlineSchema && (
            <div
              role="status"
              className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-800 dark:text-amber-200"
            >
              <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>
                参数 Schema 拉取失败（{schemaQuery.error instanceof Error ? schemaQuery.error.message : '网络异常'}），已自动切至原始 JSON 模式仍可正常触发。
              </span>
            </div>
          )}

          {submitError && (
            <div
              role="alert"
              className="flex items-start gap-2 rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-700 dark:text-rose-300"
            >
              <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{submitError}</span>
            </div>
          )}

          {isHttpJobParamsLocked ? (
            <form
              className="space-y-4"
              onSubmit={(event) => {
                event.preventDefault();
                void handleSubmit(undefined);
              }}
            >
              <div
                id="http-trigger-params-lock-note"
                role="note"
                className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200"
              >
                <Lock className="mt-0.5 size-4 shrink-0 text-amber-600 dark:text-amber-400" aria-hidden="true" />
                <span>
                  当前账号仅具备触发权限，覆写 <code className="font-mono-tabular font-semibold">HttpJob</code>{' '}
                  请求参数需要 <code className="font-mono-tabular font-semibold">ateng-job:definition:write</code>{' '}
                  权限；将按原定义默认参数原样触发。
                </span>
              </div>

              <div className="space-y-1">
                <label
                  htmlFor="http-trigger-readonly-params"
                  className="block text-xs font-medium text-[var(--text-secondary)]"
                >
                  默认请求参数（只读）
                </label>
                <textarea
                  id="http-trigger-readonly-params"
                  rows={6}
                  readOnly
                  spellCheck={false}
                  aria-describedby="http-trigger-params-lock-note"
                  value={defaultParamsPreview || '{}'}
                  className={`${INPUT_CLASS} bg-[var(--surface-panel)] font-mono-tabular text-xs text-[var(--text-secondary)]`}
                />
              </div>

              {advancedFieldsSection}

              <div className="flex items-center justify-end gap-2 pt-1">
                <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
                  取消
                </Button>
                <Button type="submit" variant="primary" disabled={submitting}>
                  <Play className="size-3.5" aria-hidden="true" />
                  {submitting ? '触发中...' : '确认触发'}
                </Button>
              </div>
            </form>
          ) : isHttpJobEffective ? (
            <form className="space-y-4" onSubmit={(e) => void handleSubmitHttpJob(e)} noValidate>
              <HttpJobParamsEditor
                value={httpParamsJson}
                onChange={(next) => {
                  setHttpParamsJson(next);
                  if (httpParamsError) setHttpParamsError(undefined);
                }}
                externalError={httpParamsError}
                tabListAriaLabel="参数编辑模式"
              />

              {advancedFieldsSection}

              <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] pt-3">
                <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
                  取消
                </Button>
                <Button type="submit" variant="primary" disabled={submitting}>
                  <Play className="size-3.5" aria-hidden="true" />
                  {submitting ? '触发中...' : '确认触发'}
                </Button>
              </div>
            </form>
          ) : !hasInlineSchema && schemaQuery.isLoading ? (
            <div className="flex min-h-[220px] flex-col items-center justify-center gap-2 text-xs text-[var(--text-muted)]">
              <Loader2 className="size-4 animate-spin text-[var(--brand)]" aria-hidden="true" />
              <span>正在读取参数定义...</span>
            </div>
          ) : (
            <SchemaDynamicForm
              key={definitionKey}
              schemaJson={effectiveSchemaJson}
              defaultParamsJson={effectiveDefaultParams}
              submitLabel="确认触发"
              submitting={submitting}
              onCancel={() => onOpenChange(false)}
              onSubmit={handleSubmit}
              extraFields={advancedFieldsSection}
            />
          )}
        </div>
      )}
    </Dialog>
  );
}
