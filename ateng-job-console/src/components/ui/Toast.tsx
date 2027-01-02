/**
 * 增强型非阻塞 Toast 提示条：支持快捷操作按钮、鼠标悬停暂停倒计时、错误态延长展示、
 * 无障碍播报与基于 @starting-style / data-closing 的双向进出场过渡。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useRef, useState } from 'react';
import { AlertCircle, CheckCircle2, Info, X } from 'lucide-react';
import { cn } from './cn';

export interface ToastAction {
  label: string;
  onClick: () => void;
}

export interface ToastMessage {
  id: number;
  tone: 'success' | 'error' | 'info';
  text: string;
  action?: ToastAction;
}

export interface ToastViewportProps {
  items: ToastMessage[];
  onDismiss: (id: number) => void;
  onPauseChange?: (id: number, paused: boolean) => void;
}

interface RenderedToast {
  message: ToastMessage;
  closing: boolean;
}

const TOAST_EXIT_MS = 190;

function supportsWebAnimations(): boolean {
  return (
    typeof Element !== 'undefined' &&
    typeof Element.prototype.getAnimations === 'function'
  );
}

export function ToastViewport({ items, onDismiss, onPauseChange }: ToastViewportProps) {
  const [rendered, setRendered] = useState<RenderedToast[]>(() =>
    items.map((message) => ({ message, closing: false })),
  );
  const exitTimersRef = useRef<Map<number, number>>(new Map());

  useEffect(() => {
    const timers = exitTimersRef.current;
    return () => {
      for (const timer of timers.values()) {
        window.clearTimeout(timer);
      }
      timers.clear();
    };
  }, []);

  useEffect(() => {
    // 1. 不支持 Web Animations（如 jsdom 单测）时直接同步，避免引入异步清理时序干扰
    if (!supportsWebAnimations()) {
      setRendered(items.map((message) => ({ message, closing: false })));
      return;
    }

    const incomingIds = new Set(items.map((it) => it.id));

    setRendered((prev) => {
      const next: RenderedToast[] = [];
      const seen = new Set<number>();

      // 保留仍存活的条目与刚被移除需要播放退场动画的条目
      for (const entry of prev) {
        const id = entry.message.id;
        if (incomingIds.has(id)) {
          const timer = exitTimersRef.current.get(id);
          if (timer !== undefined) {
            window.clearTimeout(timer);
            exitTimersRef.current.delete(id);
          }
          const latest = items.find((it) => it.id === id) ?? entry.message;
          next.push({ message: latest, closing: false });
          seen.add(id);
        } else {
          // 触发退场动画并在过渡结束后移除 DOM
          next.push({ message: entry.message, closing: true });
          seen.add(id);
          if (!exitTimersRef.current.has(id)) {
            const timer = window.setTimeout(() => {
              exitTimersRef.current.delete(id);
              setRendered((curr) => curr.filter((e) => e.message.id !== id));
            }, TOAST_EXIT_MS);
            exitTimersRef.current.set(id, timer);
          }
        }
      }

      // 追加新进入的通知条目
      for (const item of items) {
        if (!seen.has(item.id)) {
          next.push({ message: item, closing: false });
        }
      }

      return next;
    });
  }, [items]);

  if (rendered.length === 0) {
    return null;
  }

  return (
    <div
      aria-live="polite"
      className="fixed top-2.5 left-1/2 z-[60] flex w-[calc(100%-2rem)] max-w-lg -translate-x-1/2 flex-col items-center gap-2 pointer-events-none"
    >
      {rendered.map(({ message: item, closing }) => (
        <div
          key={item.id}
          role="status"
          data-closing={closing ? 'true' : undefined}
          onMouseEnter={() => {
            if (!closing) onPauseChange?.(item.id, true);
          }}
          onMouseLeave={() => {
            if (!closing) onPauseChange?.(item.id, false);
          }}
          className={cn(
            'console-toast-item pointer-events-auto flex w-fit max-w-full items-center gap-2.5 rounded-xl border px-3.5 py-2 text-xs shadow-xl',
            item.tone === 'error'
              ? 'border-rose-500/45 bg-[var(--surface-panel)] text-rose-700 dark:text-rose-300'
              : item.tone === 'success'
                ? 'border-emerald-500/45 bg-[var(--surface-panel)] text-emerald-700 dark:text-emerald-300'
                : 'border-[var(--border-strong)] bg-[var(--surface-panel)] text-[var(--text-primary)]',
          )}
        >
          {item.tone === 'error' ? (
            <AlertCircle className="size-4 shrink-0" aria-hidden="true" />
          ) : item.tone === 'success' ? (
            <CheckCircle2 className="size-4 shrink-0" aria-hidden="true" />
          ) : (
            <Info className="size-4 shrink-0 text-[var(--brand)]" aria-hidden="true" />
          )}
          <span className="min-w-0 flex-1 break-words leading-5">{item.text}</span>
          {item.action && (
            <button
              type="button"
              onClick={() => {
                item.action?.onClick();
                onDismiss(item.id);
              }}
              className="shrink-0 rounded-md bg-[var(--brand-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--brand)] transition-colors hover:bg-[var(--brand)] hover:text-[var(--brand-foreground)] cursor-pointer"
            >
              {item.action.label}
            </button>
          )}
          <button
            type="button"
            aria-label="关闭通知"
            onClick={() => onDismiss(item.id)}
            className="shrink-0 text-[var(--text-muted)] transition-colors hover:text-[var(--text-primary)] cursor-pointer"
          >
            <X className="size-3.5" aria-hidden="true" />
          </button>
        </div>
      ))}
    </div>
  );
}
