/**
 * 删除 JobDefinition 二次确认弹窗（默认聚焦安全「取消」按钮）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useState } from 'react';
import { adminApi, AdminApiError } from '../../api/client';
import type { JobDefinitionResponse } from '../../api/types';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';

export interface DeleteDefinitionDialogProps {
  target: JobDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onDeleted: (definitionKey: string) => void;
}

export function DeleteDefinitionDialog({
  target,
  onOpenChange,
  onDeleted,
}: DeleteDefinitionDialogProps) {
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleDelete = async () => {
    if (!target?.definitionKey) return;
    setError(null);
    setSubmitting(true);
    try {
      await adminApi.deleteDefinition(target.definitionKey);
      onDeleted(target.definitionKey);
      onOpenChange(false);
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : '删除失败，请稍后重试');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Dialog
      open={target !== null}
      onOpenChange={(next) => {
        if (!next) setError(null);
        onOpenChange(next);
      }}
      title="确认删除任务定义？"
      description="仅允许删除不存在活跃执行实例的 JobDefinition，该操作不可撤销。"
      maxWidthClass="max-w-md"
    >
      <div className="space-y-4">
        <p className="text-sm text-[var(--text-secondary)]">
          即将删除定义{' '}
          <span className="font-mono-tabular font-semibold text-[var(--text-primary)]">
            {target?.definitionKey}
          </span>
          （历史执行记录将保留于冷表）。
        </p>
        {error && (
          <p role="alert" className="rounded-md border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
            {error}
          </p>
        )}
        <div className="flex items-center justify-end gap-2">
          <Button type="button" variant="secondary" autoFocus onClick={() => onOpenChange(false)} disabled={submitting}>
            取消
          </Button>
          <Button type="button" variant="danger" onClick={handleDelete} disabled={submitting}>
            {submitting ? '删除中...' : '确认删除'}
          </Button>
        </div>
      </div>
    </Dialog>
  );
}
