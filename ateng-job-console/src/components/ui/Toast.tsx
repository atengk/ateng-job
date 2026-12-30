/**
 * 极简非阻塞 Toast 提示条（使用 role="status" 与 aria-live="polite" 广播操作反馈）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { AlertCircle, CheckCircle2, X } from 'lucide-react';
import { cn } from './cn';

export interface ToastMessage {
  id: number;
  tone: 'success' | 'error' | 'info';
  text: string;
}

export interface ToastViewportProps {
  items: ToastMessage[];
  onDismiss: (id: number) => void;
}

export function ToastViewport({ items, onDismiss }: ToastViewportProps) {
  if (items.length === 0) {
    return null;
  }
  return (
    <div
      aria-live="polite"
      className="fixed top-2.5 left-1/2 z-[60] flex w-[calc(100%-2rem)] max-w-md -translate-x-1/2 flex-col items-center gap-2 pointer-events-none"
    >
      {items.map((item) => (
        <div
          key={item.id}
          role="status"
          className={cn(
            'pointer-events-auto flex w-fit max-w-full items-start gap-2 rounded-lg border px-3.5 py-2 text-xs shadow-xl backdrop-blur',
            item.tone === 'error'
              ? 'border-rose-500/40 bg-[var(--surface-panel)] text-rose-700 dark:text-rose-300'
              : item.tone === 'success'
                ? 'border-emerald-500/40 bg-[var(--surface-panel)] text-emerald-700 dark:text-emerald-300'
                : 'border-[var(--border-strong)] bg-[var(--surface-panel)] text-[var(--text-primary)]',
          )}
        >
          {item.tone === 'error' ? (
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          ) : (
            <CheckCircle2 className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          )}
          <span className="min-w-0 flex-1 break-words leading-5">{item.text}</span>
          <button
            type="button"
            aria-label="关闭通知"
            onClick={() => onDismiss(item.id)}
            className="text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
          >
            <X className="size-3.5" aria-hidden="true" />
          </button>
        </div>
      ))}
    </div>
  );
}
