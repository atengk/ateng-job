/**
 * 基于 @base-ui/react/dialog 的轻薄模态弹窗与右侧抽屉组件。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { ReactNode } from 'react';
import { Dialog as BaseDialog } from '@base-ui/react/dialog';
import { X } from 'lucide-react';
import { cn } from './cn';

export interface DialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  description?: string;
  variant?: 'modal' | 'drawer';
  maxWidthClass?: string;
  /** 可选固定吸底操作栏，始终停留在抽屉/弹窗底部，避免长表单按钮被滚出视口或裁切 */
  footer?: ReactNode;
  children: ReactNode;
}

export function Dialog({
  open,
  onOpenChange,
  title,
  description,
  variant = 'modal',
  maxWidthClass,
  footer,
  children,
}: DialogProps) {
  const resolvedMaxWidth = maxWidthClass ?? (variant === 'drawer' ? 'max-w-2xl' : 'max-w-xl');
  return (
    <BaseDialog.Root open={open} onOpenChange={onOpenChange}>
      <BaseDialog.Portal>
        <BaseDialog.Backdrop className="console-dialog-backdrop fixed inset-0 z-40 bg-slate-950/55 backdrop-blur-[3px]" />
        <BaseDialog.Popup
          className={cn(
            'console-dialog-surface fixed z-50 flex flex-col border-[var(--border-subtle)] bg-[var(--surface-panel)] text-[var(--text-primary)] focus:outline-none',
            variant === 'drawer'
              ? cn('inset-y-0 right-0 w-full border-l', resolvedMaxWidth)
              : cn(
                  'left-1/2 top-1/2 max-h-[88dvh] w-[calc(100vw-2rem)] -translate-x-1/2 -translate-y-1/2 rounded-2xl border',
                  resolvedMaxWidth,
                ),
          )}
        >
          <div className="flex items-start justify-between gap-4 border-b border-[var(--border-subtle)] px-6 py-4">
            <div className="min-w-0">
              <BaseDialog.Title className="text-[15px] font-semibold leading-6 tracking-tight text-[var(--text-primary)]">
                {title}
              </BaseDialog.Title>
              {description && (
                <BaseDialog.Description className="mt-0.5 text-xs font-mono-tabular text-[var(--text-muted)]">
                  {description}
                </BaseDialog.Description>
              )}
            </div>
            <BaseDialog.Close
              aria-label="关闭弹窗"
              className="rounded-lg p-1.5 text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
            >
              <X className="size-4" aria-hidden="true" />
            </BaseDialog.Close>
          </div>
          <div className="min-h-0 flex-1 overflow-y-auto px-6 py-5">{children}</div>
          {footer && (
            <div className="flex shrink-0 items-center justify-end gap-2 border-t border-[var(--border-subtle)] bg-[var(--surface-panel)] px-6 py-3.5">
              {footer}
            </div>
          )}
        </BaseDialog.Popup>
      </BaseDialog.Portal>
    </BaseDialog.Root>
  );
}
