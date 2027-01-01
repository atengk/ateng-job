/**
 * 手动触发任务弹窗：加载参数 JSON Schema 并复用 SchemaDynamicForm 完成校验与入队，
 * 触发成功后实时轮询追踪至终态，并提供一键直达 SSE 实时日志抽屉的闭环入口。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  AlertCircle,
  CheckCircle2,
  Clock,
  Copy,
  Check,
  Loader2,
  Lock,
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
import { HTTP_JOB_HANDLER_NAME } from '../../utils/httpJobParams';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Badge';
import { SchemaDynamicForm } from '../schema-form/SchemaDynamicForm';

export interface TriggerDefinitionDialogProps {
  target: JobDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onTriggered: (execution: JobExecutionResponse) => void;
  onInspectLogs?: (executionId: string) => void;
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

export function TriggerDefinitionDialog({
  target,
  onOpenChange,
  onTriggered,
  onInspectLogs,
}: TriggerDefinitionDialogProps) {
  const { hasPermission } = useConsole();
  const canWriteDefinition = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const open = target !== null;
  const definitionKey = target?.definitionKey ?? '';

  const schemaQuery = useQuery({
    queryKey: ['definition-schema', definitionKey],
    queryFn: () => adminApi.getDefinitionSchema(definitionKey),
    enabled: open && definitionKey.length > 0,
  });

  const isHttpJobParamsLocked =
    (target?.handlerName === HTTP_JOB_HANDLER_NAME ||
      schemaQuery.data?.handlerName === HTTP_JOB_HANDLER_NAME) &&
    !canWriteDefinition;
  const defaultParamsPreview = prettyPrintJson(
    schemaQuery.data?.defaultParams ?? target?.defaultParams,
  );

  const [bizKey, setBizKey] = useState('');
  const [delayMs, setDelayMs] = useState('');
  const [conflictPolicy, setConflictPolicy] = useState<BizKeyConflictPolicy>('IGNORE_EXISTING');
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [createdExecution, setCreatedExecution] = useState<JobExecutionResponse | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (open) {
      setBizKey('');
      setDelayMs('');
      setConflictPolicy('IGNORE_EXISTING');
      setSubmitError(null);
      setCreatedExecution(null);
      setCopied(false);
    }
  }, [open, definitionKey]);

  // 触发成功后实时轮询追踪当前执行实例直至进入终态（让用户立刻感知是否执行完成）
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

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={`手动触发：${target?.displayName ?? target?.definitionKey ?? ''}`}
      description={`定义键 ${definitionKey} · 工作组 ${target?.workerGroup ?? 'default'}`}
      maxWidthClass="max-w-xl"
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
                  <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs opacity-85 font-mono-tabular">
                    <span>来源：{trackedExecution.triggerSource ?? 'MANUAL'}</span>
                    <span>尝试：#{trackedExecution.attempt ?? 1}</span>
                    {trackedExecution.startedAt && (
                      <span>
                        耗时：{formatExecutionDuration(trackedExecution.startedAt, trackedExecution.finishedAt)}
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
                <Button type="button" variant="secondary" size="sm" onClick={copyExecutionId}>
                  {copied ? (
                    <Check className="size-3.5 text-emerald-500" aria-hidden="true" />
                  ) : (
                    <Copy className="size-3.5" aria-hidden="true" />
                  )}
                  {copied ? '已复制' : '复制 ID'}
                </Button>

                <div className="flex items-center gap-2">
                  <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
                    完成
                  </Button>
                  {onInspectLogs && trackedExecution.id && (
                    <Button
                      type="button"
                      variant="primary"
                      onClick={() => {
                        const execId = trackedExecution.id!;
                        onOpenChange(false);
                        onInspectLogs(execId);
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
      ) : schemaQuery.isLoading ? (
        <p className="py-10 text-center text-sm text-[var(--text-muted)]">正在加载参数 Schema...</p>
      ) : schemaQuery.isError ? (
        <div role="alert" className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300">
          加载参数 Schema 失败：{schemaQuery.error instanceof Error ? schemaQuery.error.message : '未知错误'}
        </div>
      ) : (
        <div className="space-y-4">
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
                  {submitting ? '触发中...' : '确认触发'}
                </Button>
              </div>
            </form>
          ) : (
            <SchemaDynamicForm
              key={`${definitionKey}-${schemaQuery.dataUpdatedAt}`}
              schemaJson={schemaQuery.data?.paramsSchema ?? target?.paramsSchema}
              defaultParamsJson={schemaQuery.data?.defaultParams ?? target?.defaultParams}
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
