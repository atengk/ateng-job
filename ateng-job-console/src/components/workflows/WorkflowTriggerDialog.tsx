/**
 * 手动触发工作流（WorkflowDefinition）弹窗：支持覆写全局 input JSON、bizKey 幂等键与延迟毫秒数，
 * 触发后直达 WorkflowRun 实时可视化追踪抽屉。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useRef, useState } from 'react';
import { AlertCircle, Play } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  BizKeyConflictPolicy,
  WorkflowDefinitionResponse,
  WorkflowRunResponse,
} from '../../api/types';
import { prettyPrintJson } from '../../utils/format';
import { Button } from '../ui/Button';
import { Dialog } from '../ui/Dialog';

export interface WorkflowTriggerDialogProps {
  target: WorkflowDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onTriggered: (run: WorkflowRunResponse) => void;
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

export function WorkflowTriggerDialog({
  target,
  onOpenChange,
  onTriggered,
}: WorkflowTriggerDialogProps) {
  const open = target !== null;
  const workflowKey = target?.workflowKey ?? '';

  const [inputText, setInputText] = useState('');
  const [bizKey, setBizKey] = useState('');
  const [delayMs, setDelayMs] = useState('');
  const [conflictPolicy, setConflictPolicy] = useState<BizKeyConflictPolicy>('IGNORE_EXISTING');
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const sessionSeqRef = useRef(0);

  useEffect(() => {
    sessionSeqRef.current += 1;
    setSubmitting(false);
    if (open) {
      setInputText(prettyPrintJson(target?.defaultInput) || '');
      setBizKey('');
      setDelayMs('');
      setConflictPolicy('IGNORE_EXISTING');
      setError(null);
    }
  }, [open, target?.defaultInput, workflowKey]);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!workflowKey) return;
    setError(null);

    let parsedInput: unknown = undefined;
    const trimmedInput = inputText.trim();
    if (trimmedInput.length > 0) {
      try {
        parsedInput = JSON.parse(trimmedInput);
      } catch (err) {
        setError(`全局入参 JSON 格式非法：${err instanceof Error ? err.message : String(err)}`);
        return;
      }
    }

    let parsedDelayMs: number | undefined;
    if (delayMs.trim().length > 0) {
      parsedDelayMs = Number(delayMs);
      if (!Number.isInteger(parsedDelayMs) || parsedDelayMs < 0) {
        setError('延迟毫秒数必须为非负整数');
        return;
      }
    }

    const reqSeq = sessionSeqRef.current;
    setSubmitting(true);
    try {
      const run = await adminApi.triggerWorkflow(workflowKey, {
        input: parsedInput,
        bizKey: bizKey.trim() || undefined,
        delayMs: parsedDelayMs,
        conflictPolicy: bizKey.trim() ? conflictPolicy : undefined,
      });
      if (sessionSeqRef.current !== reqSeq) return;
      onOpenChange(false);
      onTriggered(run);
    } catch (err) {
      if (sessionSeqRef.current !== reqSeq) return;
      setError(err instanceof AdminApiError ? err.message : '手动触发工作流失败');
    } finally {
      if (sessionSeqRef.current === reqSeq) {
        setSubmitting(false);
      }
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={`手动触发工作流：${target?.displayName ?? workflowKey}`}
      description={`工作流键 ${workflowKey} · 触发后将固化当前 DAG 快照并立即进入可视化运行追踪`}
      maxWidthClass="max-w-lg"
      footer={
        <>
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
            取消
          </Button>
          <Button type="submit" form="ateng-workflow-trigger-form" variant="primary" disabled={submitting}>
            <Play className="size-3.5" aria-hidden="true" />
            {submitting ? '触发中...' : '确认触发运行'}
          </Button>
        </>
      }
    >
      <form id="ateng-workflow-trigger-form" onSubmit={handleSubmit} noValidate className="space-y-3.5">
        {error && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{error}</span>
          </div>
        )}

        <div className="space-y-1">
          <label htmlFor="wf-trigger-input" className="block text-xs font-medium text-[var(--text-secondary)]">
            全局入参 JSON（workflow.input，留空则沿用默认入参）
          </label>
          <textarea
            id="wf-trigger-input"
            rows={5}
            spellCheck={false}
            value={inputText}
            onChange={(e) => setInputText(e.target.value)}
            placeholder='{"orderNo": "ORD-2026", "amount": 500}'
            className={`${INPUT_CLASS} font-mono-tabular leading-5`}
          />
        </div>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor="wf-trigger-bizkey" className="block text-xs font-medium text-[var(--text-secondary)]">
              业务幂等键 (bizKey，可选)
            </label>
            <input
              id="wf-trigger-bizkey"
              type="text"
              value={bizKey}
              onChange={(e) => setBizKey(e.target.value)}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              placeholder="wf-order-001"
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
          </div>
          <div className="space-y-1">
            <label htmlFor="wf-trigger-delay" className="block text-xs font-medium text-[var(--text-secondary)]">
              延迟执行（毫秒，可选）
            </label>
            <input
              id="wf-trigger-delay"
              type="number"
              min={0}
              step={1}
              value={delayMs}
              onChange={(e) => setDelayMs(e.target.value)}
              placeholder="0（立即）"
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
          </div>
        </div>

        {bizKey.trim().length > 0 && (
          <div className="space-y-1">
            <label htmlFor="wf-trigger-conflict" className="block text-xs font-medium text-[var(--text-secondary)]">
              活跃态 bizKey 冲突策略
            </label>
            <select
              id="wf-trigger-conflict"
              value={conflictPolicy}
              onChange={(e) => setConflictPolicy(e.target.value as BizKeyConflictPolicy)}
              className={INPUT_CLASS}
            >
              <option value="IGNORE_EXISTING">IGNORE_EXISTING（返回既有活跃运行实例）</option>
              <option value="RESCHEDULE_IF_PENDING">RESCHEDULE_IF_PENDING（待调度则改期）</option>
            </select>
          </div>
        )}
      </form>
    </Dialog>
  );
}
