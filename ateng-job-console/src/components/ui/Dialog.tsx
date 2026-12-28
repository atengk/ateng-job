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
  children: ReactNode;
}

export function Dialog({
  open,
  onOpenChange,
  title,
  description,
  variant = 'modal',
  maxWidthClass,
  children,
}: DialogProps) {
  const resolvedMaxWidth = maxWidthClass ?? (variant === 'drawer' ? 'max-w-2xl' : 'max-w-xl');
  return (
    <BaseDialog.Root open={open} onOpenChange={onOpenChange}>
      <BaseDialog.Portal>
        <BaseDialog.Backdrop className="console-dialog-backdrop fixed inset-0 z-40 bg-black/60 backdrop-blur-[2px]" />
        <BaseDialog.Popup
          className={cn(
            'console-dialog-surface fixed z-50 flex flex-col border-[var(--border-subtle)] bg-[var(--surface-panel)] text-[var(--text-primary)] shadow-2xl focus:outline-none',
            variant === 'drawer'
              ? cn('inset-y-0 right-0 w-full border-l', resolvedMaxWidth)
              : cn(
                  'left-1/2 top-1/2 max-h-[88dvh] w-[calc(100vw-2rem)] -translate-x-1/2 -translate-y-1/2 rounded-xl border',
                  resolvedMaxWidth,
                ),
          )}
        >
          <div className="flex items-start justify-between gap-4 border-b border-[var(--border-subtle)] px-5 py-4">
            <div className="min-w-0">
              <BaseDialog.Title className="text-base font-semibold leading-6 text-[var(--text-primary)]">
                {title}
              </BaseDialog.Title>
              {description && (
                <BaseDialog.Description className="mt-1 text-xs text-[var(--text-secondary)]">
                  {description}
                </BaseDialog.Description>
              )}
            </div>
            <BaseDialog.Close
              aria-label="关闭弹窗"
              className="rounded-md p-1.5 text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
            >
              <X className="size-4" aria-hidden="true" />
            </BaseDialog.Close>
          </div>
          <div className="min-h-0 flex-1 overflow-y-auto px-5 py-4">{children}</div>
        </BaseDialog.Popup>
      </BaseDialog.Portal>
    </BaseDialog.Root>
  );
}
