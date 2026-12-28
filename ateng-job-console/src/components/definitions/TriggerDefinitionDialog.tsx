/**
 * 手动触发任务弹窗：加载参数 JSON Schema 并复用 SchemaDynamicForm 完成校验、切换与入队。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { AlertCircle, CheckCircle2, Copy } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { BizKeyConflictPolicy, JobDefinitionResponse, JobExecutionResponse } from '../../api/types';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { SchemaDynamicForm } from '../schema-form/SchemaDynamicForm';

export interface TriggerDefinitionDialogProps {
  target: JobDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onTriggered: (execution: JobExecutionResponse) => void;
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

export function TriggerDefinitionDialog({
  target,
  onOpenChange,
  onTriggered,
}: TriggerDefinitionDialogProps) {
  const open = target !== null;
  const definitionKey = target?.definitionKey ?? '';

  const schemaQuery = useQuery({
    queryKey: ['definition-schema', definitionKey],
    queryFn: () => adminApi.getDefinitionSchema(definitionKey),
    enabled: open && definitionKey.length > 0,
  });

  const [bizKey, setBizKey] = useState('');
  const [delayMs, setDelayMs] = useState('');
  const [conflictPolicy, setConflictPolicy] = useState<BizKeyConflictPolicy>('IGNORE_EXISTING');
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [createdExecution, setCreatedExecution] = useState<JobExecutionResponse | null>(null);

  useEffect(() => {
    if (open) {
      setBizKey('');
      setDelayMs('');
      setConflictPolicy('IGNORE_EXISTING');
      setSubmitError(null);
      setCreatedExecution(null);
    }
  }, [open, definitionKey]);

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
    if (!createdExecution?.id || !navigator.clipboard) return;
    try {
      await navigator.clipboard.writeText(createdExecution.id);
    } catch {
      // 忽略无剪贴板权限环境
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={`手动触发：${target?.displayName ?? target?.definitionKey ?? ''}`}
      description={`定义键 ${definitionKey} · 工作组 ${target?.workerGroup ?? 'default'}`}
      maxWidthClass="max-w-xl"
    >
      {createdExecution ? (
        <div className="space-y-4 py-2">
          <div
            role="status"
            className="flex items-start gap-2.5 rounded-lg border border-emerald-500/40 bg-emerald-500/10 p-3.5 text-sm text-emerald-700 dark:text-emerald-300"
          >
            <CheckCircle2 className="mt-0.5 size-5 shrink-0" aria-hidden="true" />
            <div className="min-w-0 flex-1 space-y-1">
              <p className="font-medium">执行实例已成功入队</p>
              <p className="font-mono-tabular break-all text-xs">
                executionId: <span data-testid="triggered-execution-id">{createdExecution.id}</span>
              </p>
              <p className="text-xs opacity-90">
                状态：{createdExecution.status} · 来源：{createdExecution.triggerSource}
              </p>
            </div>
          </div>
          <div className="flex items-center justify-end gap-2">
            <Button type="button" variant="secondary" onClick={copyExecutionId}>
              <Copy className="size-3.5" aria-hidden="true" />
              复制 ID
            </Button>
            <Button type="button" variant="primary" onClick={() => onOpenChange(false)}>
              完成
            </Button>
          </div>
        </div>
      ) : schemaQuery.isLoading ? (
        <p className="py-8 text-center text-sm text-[var(--text-secondary)]">正在加载参数 Schema...</p>
      ) : schemaQuery.isError ? (
        <div role="alert" className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300">
          加载参数 Schema 失败：{schemaQuery.error instanceof Error ? schemaQuery.error.message : '未知错误'}
        </div>
      ) : (
        <div className="space-y-4">
          {submitError && (
            <div
              role="alert"
              className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
            >
              <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{submitError}</span>
            </div>
          )}

          <SchemaDynamicForm
            key={`${definitionKey}-${schemaQuery.dataUpdatedAt}`}
            schemaJson={schemaQuery.data?.paramsSchema ?? target?.paramsSchema}
            defaultParamsJson={schemaQuery.data?.defaultParams ?? target?.defaultParams}
            submitLabel="确认触发"
            submitting={submitting}
            onCancel={() => onOpenChange(false)}
            onSubmit={handleSubmit}
            extraFields={
              <details className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3 py-2">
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
            }
          />
        </div>
      )}
    </Dialog>
  );
}
