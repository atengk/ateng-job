/**
 * 新建托管 AccessToken 后的一次性明文展示与安全复制弹窗（关闭后永不再回显）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { useEffect, useRef, useState } from 'react';
import { AlertTriangle, Check, Copy, KeyRound, ShieldCheck } from 'lucide-react';
import type { CreateAccessTokenResponse } from '../../api/types';
import { formatEpochMs } from '../../utils/format';
import { Dialog } from '../ui/Dialog';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';

export interface TokenPlaintextRevealDialogProps {
  created: CreateAccessTokenResponse | null;
  onClose: () => void;
}

function legacyCopyText(text: string): boolean {
  const previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  const field = document.createElement('textarea');
  field.value = text;
  field.setAttribute('readonly', '');
  field.style.cssText = 'position:fixed;inset-block-start:0;opacity:0';
  document.body.append(field);
  field.select();
  try {
    return document.execCommand('copy');
  } catch {
    return false;
  } finally {
    field.remove();
    previousFocus?.focus({ preventScroll: true });
  }
}

export function TokenPlaintextRevealDialog({ created, onClose }: TokenPlaintextRevealDialogProps) {
  const [copyState, setCopyState] = useState<'idle' | 'copied' | 'failed'>('idle');
  const [headerCopied, setHeaderCopied] = useState(false);
  const [liveMessage, setLiveMessage] = useState('');
  const lastMessageRef = useRef('');
  const timerRef = useRef<number | null>(null);

  useEffect(() => {
    setCopyState('idle');
    setLiveMessage('');
    if (timerRef.current !== null) {
      window.clearTimeout(timerRef.current);
      timerRef.current = null;
    }
    return () => {
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
        timerRef.current = null;
      }
    };
  }, [created]);

  const handleCopy = async (text: string) => {
    if (!text) return;
    if (timerRef.current !== null) {
      window.clearTimeout(timerRef.current);
      timerRef.current = null;
    }
    let ok = false;
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(text);
        ok = true;
      } else {
        ok = legacyCopyText(text);
      }
    } catch {
      ok = legacyCopyText(text);
    }

    setCopyState(ok ? 'copied' : 'failed');
    let nextMessage = ok ? '已复制明文访问令牌到剪贴板' : '复制失败，请手动选中上方明文令牌复制';
    if (nextMessage === lastMessageRef.current) {
      nextMessage += '\u00A0';
    }
    lastMessageRef.current = nextMessage;
    setLiveMessage(nextMessage);

    timerRef.current = window.setTimeout(() => {
      setCopyState('idle');
      setLiveMessage('');
      timerRef.current = null;
    }, 2500);
  };

  const token = created?.token;
  const plainText = created?.plainTextToken ?? '';

  return (
    <Dialog
      open={created !== null}
      onOpenChange={(open) => {
        if (!open) {
          onClose();
        }
      }}
      title="访问令牌已签发（仅展示这一次）"
      description={token ? `主体标识：${token.principalId} · 公开前缀：${token.tokenPrefix}` : undefined}
      maxWidthClass="max-w-xl"
      footer={
        <Button type="button" variant="primary" onClick={onClose}>
          我已妥善保存，关闭弹窗
        </Button>
      }
    >
      {token && (
        <div className="space-y-4">
          <div
            role="alert"
            className="flex items-start gap-2.5 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-3 text-xs leading-relaxed text-amber-800 dark:text-amber-200"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              服务端数据库仅保留 SHA-256 哈希，<strong>关闭本弹窗后明文令牌将永久不可再查</strong>。请立即复制并交付给使用方；若遗失请吊销后重新签发。
            </span>
          </div>

          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <span className="inline-flex items-center gap-1.5 text-xs font-medium text-[var(--text-primary)]">
                <KeyRound className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                明文访问令牌（Bearer Token）
              </span>
              <span className="flex items-center gap-2">
                <span
                  role="status"
                  className="text-[11px] font-medium text-emerald-700 dark:text-emerald-300"
                >
                  {liveMessage}
                </span>
                <Button
                  type="button"
                  variant={copyState === 'copied' ? 'primary' : 'secondary'}
                  size="sm"
                  onClick={() => void handleCopy(plainText)}
                  className="min-h-8 min-w-20"
                >
                  {copyState === 'copied' ? (
                    <>
                      <Check className="size-3.5" aria-hidden="true" />
                      已复制
                    </>
                  ) : (
                    <>
                      <Copy className="size-3.5" aria-hidden="true" />
                      复制令牌
                    </>
                  )}
                </Button>
              </span>
            </div>

            <div className="rounded-xl border border-[var(--border-strong)] bg-[var(--surface-canvas)] p-3">
              <code
                data-testid="plaintext-access-token"
                className="block select-all break-all font-mono-tabular text-xs font-semibold leading-relaxed text-[var(--text-primary)]"
              >
                {plainText}
              </code>
            </div>
          </div>

          <div className="grid grid-cols-1 gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)]/60 p-3 text-xs sm:grid-cols-2">
            <div>
              <span className="text-[var(--text-muted)]">展示名称：</span>
              <span className="font-medium text-[var(--text-primary)]">{token.displayName}</span>
            </div>
            <div>
              <span className="text-[var(--text-muted)]">有效期：</span>
              <span className="font-mono-tabular text-[var(--text-primary)]">
                {token.expiresAt ? formatEpochMs(token.expiresAt) : '永不过期'}
              </span>
            </div>
            <div className="sm:col-span-2 flex flex-wrap items-center gap-1.5">
              <span className="text-[var(--text-muted)]">权限原子：</span>
              {token.permissions.map((perm) => (
                <Badge key={perm} tone="neutral" className="font-mono-tabular">
                  {perm}
                </Badge>
              ))}
              {token.canManageTokens && (
                <Badge tone="info">
                  <ShieldCheck className="size-3" aria-hidden="true" />
                  令牌管理员
                </Badge>
              )}
            </div>
            <div className="sm:col-span-2 flex flex-wrap items-center gap-1.5">
              <span className="text-[var(--text-muted)]">工作组范围：</span>
              {token.allowedWorkerGroups.length === 0 ? (
                <Badge tone="neutral">不限工作组</Badge>
              ) : (
                token.allowedWorkerGroups.map((group) => (
                  <Badge key={group} tone="info" className="font-mono-tabular">
                    {group}
                  </Badge>
                ))
              )}
            </div>
          </div>

          <div className="space-y-1">
            <div className="flex items-center justify-between gap-2">
              <p className="text-[11px] font-medium text-[var(--text-muted)]">调用示例（Authorization Header）：</p>
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={async () => {
                  const snippet = `Authorization: Bearer ${plainText}`;
                  let ok = false;
                  try {
                    if (navigator.clipboard?.writeText) {
                      await navigator.clipboard.writeText(snippet);
                      ok = true;
                    } else {
                      ok = legacyCopyText(snippet);
                    }
                  } catch {
                    ok = legacyCopyText(snippet);
                  }
                  if (ok) {
                    setHeaderCopied(true);
                    window.setTimeout(() => setHeaderCopied(false), 1600);
                  }
                }}
              >
                {headerCopied ? (
                  <>
                    <Check className="size-3 text-emerald-500" aria-hidden="true" />
                    已复制 Header
                  </>
                ) : (
                  <>
                    <Copy className="size-3" aria-hidden="true" />
                    复制 Header
                  </>
                )}
              </Button>
            </div>
            <pre className="overflow-x-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 font-mono-tabular text-[11px] text-[var(--text-secondary)]">
              {`Authorization: Bearer ${plainText}`}
            </pre>
          </div>
        </div>
      )}
    </Dialog>
  );
}
