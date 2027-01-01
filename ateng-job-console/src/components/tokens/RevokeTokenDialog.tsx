/**
 * 永久吊销托管 AccessToken 二次确认弹窗（多副本集群 0 秒生效且不可恢复）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { useEffect, useState } from 'react';
import { AlertCircle, ShieldOff } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { AccessTokenItemResponse } from '../../api/types';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';

export interface RevokeTokenDialogProps {
  target: AccessTokenItemResponse | null;
  onOpenChange: (open: boolean) => void;
  onRevoked: (revoked: AccessTokenItemResponse) => void;
}

export function RevokeTokenDialog({ target, onOpenChange, onRevoked }: RevokeTokenDialogProps) {
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setSubmitting(false);
    setError(null);
  }, [target]);

  const handleConfirm = async () => {
    if (!target) return;
    setSubmitting(true);
    setError(null);
    try {
      const revoked = await adminApi.revokeAccessToken(target.id);
      onRevoked(revoked);
      onOpenChange(false);
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : '吊销访问令牌失败，请稍后重试');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Dialog
      open={target !== null}
      onOpenChange={onOpenChange}
      title="永久吊销访问令牌"
      description={target ? `主体标识：${target.principalId} · 前缀：${target.tokenPrefix}` : undefined}
      maxWidthClass="max-w-md"
    >
      <div className="space-y-4">
        <div className="flex items-start gap-2.5 rounded-xl border border-rose-500/35 bg-rose-500/10 px-3 py-2.5 text-xs leading-relaxed text-rose-700 dark:text-rose-300">
          <ShieldOff className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>
            确认永久吊销 <strong className="font-mono-tabular">{target?.principalId}</strong>（{target?.displayName}，前缀{' '}
            <code className="font-mono-tabular">{target?.tokenPrefix}</code>）？吊销后所有集群副本将立即拒绝该令牌（返回{' '}
            <code>401</code>），且记录不可恢复，仅保留吊销审计留痕。
          </span>
        </div>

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
          <Button
            type="button"
            variant="secondary"
            autoFocus
            onClick={() => onOpenChange(false)}
            disabled={submitting}
          >
            取消
          </Button>
          <Button
            type="button"
            variant="danger"
            onClick={() => void handleConfirm()}
            disabled={submitting}
          >
            {submitting ? '吊销中...' : '确认永久吊销'}
          </Button>
        </div>
      </div>
    </Dialog>
  );
}
