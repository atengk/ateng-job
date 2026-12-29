/**
 * 删除 ExclusionCalendar 二次确认弹窗（清晰呈现 409 CALENDAR_IN_USE 引用保护错误）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useEffect, useRef, useState } from 'react';
import { AlertCircle, AlertTriangle } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { ExclusionCalendarResponse } from '../../api/types';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';

export interface DeleteCalendarDialogProps {
  target: ExclusionCalendarResponse | null;
  onOpenChange: (open: boolean) => void;
  onDeleted: (calendarKey: string) => void;
}

export function DeleteCalendarDialog({
  target,
  onOpenChange,
  onDeleted,
}: DeleteCalendarDialogProps) {
  const [error, setError] = useState<string | null>(null);
  const [deleting, setDeleting] = useState(false);
  const activeKeyRef = useRef<string | null>(null);

  useEffect(() => {
    activeKeyRef.current = target ? `${target.tenantId ?? 'default'}:${target.calendarKey ?? ''}` : null;
    setError(null);
    setDeleting(false);
  }, [target]);

  const handleConfirm = async () => {
    if (!target?.calendarKey) return;
    const expectedKey = `${target.tenantId ?? 'default'}:${target.calendarKey}`;
    setError(null);
    setDeleting(true);
    try {
      const scope = target.tenantId === 'global' ? 'global' : 'tenant';
      await adminApi.deleteCalendar(target.calendarKey, scope);
      onDeleted(target.calendarKey);
      if (activeKeyRef.current === expectedKey) {
        onOpenChange(false);
      }
    } catch (err) {
      if (activeKeyRef.current !== expectedKey) return;
      if (err instanceof AdminApiError && err.code === 'CALENDAR_IN_USE') {
        setError(`无法删除（CALENDAR_IN_USE）：${err.message}。请先解除关联任务定义的 calendarKey 绑定。`);
      } else {
        setError(err instanceof AdminApiError ? err.message : '删除排除日历失败，请稍后重试');
      }
    } finally {
      if (activeKeyRef.current === expectedKey) {
        setDeleting(false);
      }
    }
  };

  const refCount = target?.referencingDefinitionCount ?? 0;

  return (
    <Dialog
      open={target !== null}
      onOpenChange={onOpenChange}
      title="删除排除日历"
      description={target ? `日历键：${target.calendarKey}（域：${target.tenantId ?? 'default'}）` : undefined}
      maxWidthClass="max-w-md"
    >
      <div className="space-y-4">
        <p className="text-sm text-[var(--text-secondary)]">
          确认永久删除排除日历 <strong className="font-mono-tabular text-[var(--text-primary)]">{target?.calendarKey}</strong>？
          该操作不可撤销；若仍有任务定义正在引用此日历，服务端将以 <code className="font-mono-tabular">409 CALENDAR_IN_USE</code> 拒绝删除。
        </p>

        {refCount > 0 && (
          <div
            role="status"
            className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>当前检测到 {refCount} 条任务定义引用了该日历，删除将被服务端引用保护拦截。</span>
          </div>
        )}

        {error && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{error}</span>
          </div>
        )}

        <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] pt-3">
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={deleting}>
            取消
          </Button>
          <Button type="button" variant="danger" onClick={() => void handleConfirm()} disabled={deleting}>
            {deleting ? '删除中...' : '确认删除'}
          </Button>
        </div>
      </div>
    </Dialog>
  );
}
