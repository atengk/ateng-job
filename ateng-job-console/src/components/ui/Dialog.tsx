/**
 * 基于 @base-ui/react/dialog 的高性能模态弹窗与左右侧边抽屉组件：
 * - 依托 Base UI 原生 data-starting-style / data-ending-style 生命周期驱动纯合成器（transform/opacity）进出场过渡；
 * - 退场过渡期间自动冻结最后打开帧内容快照，彻底消除业务侧关闭清零 target 导致的闪白或标题突变；
 * - 去除高开销全屏大面积 backdrop-blur 重绘以保障复杂工作流与日志抽屉满帧流畅；
 * - 内置未保存修改（dirty）关闭拦截确认条，防止长表单或编排器误点遮罩/Esc 丢失成果。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Dialog as BaseDialog } from '@base-ui/react/dialog';
import { AlertTriangle, X } from 'lucide-react';
import { cn } from './cn';
import { Button } from './Button';

export type DialogVariant = 'modal' | 'drawer' | 'drawer-left';

export interface DialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  description?: string;
  variant?: DialogVariant;
  maxWidthClass?: string;
  /** 是否在打开态允许 max-width 平滑过渡（如工作流编排画布放大/还原） */
  resizable?: boolean;
  /** 可选顶栏右侧附加操作区（如全屏切换或返回按钮） */
  headerActions?: ReactNode;
  /** 是否存在未保存变更；为 true 时关闭前弹出内联确认条防误关 */
  dirty?: boolean;
  dirtyConfirmText?: string;
  /** 可选固定吸底操作栏，始终停留在抽屉/弹窗底部，避免长表单按钮被滚出视口或裁切 */
  footer?: ReactNode;
  children: ReactNode;
}

interface FrozenDialogContent {
  title: string;
  description?: string;
  variant: DialogVariant;
  maxWidthClass?: string;
  resizable: boolean;
  headerActions?: ReactNode;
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
  resizable = false,
  headerActions,
  dirty = false,
  dirtyConfirmText = '当前表单存在未保存修改，确定放弃修改并关闭吗？',
  footer,
  children,
}: DialogProps) {
  const [confirmDiscard, setConfirmDiscard] = useState(false);

  // 打开态同步刷新内容快照，退场动画期间沿用最后打开帧以避免父组件清空目标对象时内容闪白
  const frozenRef = useRef<FrozenDialogContent | null>(null);
  if (open) {
    frozenRef.current = {
      title,
      description,
      variant,
      maxWidthClass,
      resizable,
      headerActions,
      footer,
      children,
    };
  }

  useEffect(() => {
    if (!open || !dirty) {
      setConfirmDiscard(false);
    }
  }, [open, dirty]);

  const handleOpenChange = (nextOpen: boolean) => {
    if (!nextOpen && dirty && !confirmDiscard) {
      setConfirmDiscard(true);
      return;
    }
    setConfirmDiscard(false);
    onOpenChange(nextOpen);
  };

  const handleOpenChangeComplete = (nextOpen: boolean) => {
    // 退场过渡完全结束且 Portal 卸载后释放旧快照引用，避免长期驻留内存
    if (!nextOpen) {
      frozenRef.current = null;
    }
  };

  const display: FrozenDialogContent =
    open || !frozenRef.current
      ? { title, description, variant, maxWidthClass, resizable, headerActions, footer, children }
      : frozenRef.current;

  const isDrawer = display.variant === 'drawer' || display.variant === 'drawer-left';
  const resolvedMaxWidth =
    display.maxWidthClass ?? (isDrawer ? 'max-w-2xl' : 'max-w-xl');

  const popupBody = (
    <BaseDialog.Popup
      data-dialog-variant={display.variant}
      className={cn(
        'console-dialog-surface pointer-events-auto flex flex-col border-[var(--border-subtle)] bg-[var(--surface-panel)] text-[var(--text-primary)] focus:outline-none',
        display.variant === 'drawer'
          ? cn(
              'console-drawer-surface fixed inset-y-0 right-0 z-50 w-full border-l',
              display.resizable && 'console-drawer-resizable',
              resolvedMaxWidth,
            )
          : display.variant === 'drawer-left'
            ? cn(
                'console-drawer-left-surface fixed inset-y-0 left-0 z-50 w-full border-r',
                display.resizable && 'console-drawer-resizable',
                resolvedMaxWidth,
              )
            : cn(
                'console-modal-surface max-h-[88dvh] w-full rounded-2xl border',
                resolvedMaxWidth,
              ),
      )}
    >
      <div className="flex items-start justify-between gap-4 border-b border-[var(--border-subtle)] px-6 py-4">
        <div className="min-w-0 flex-1">
          <BaseDialog.Title className="truncate text-[15px] font-semibold leading-6 tracking-tight text-[var(--text-primary)]">
            {display.title}
          </BaseDialog.Title>
          {display.description && (
            <BaseDialog.Description className="mt-0.5 truncate text-xs font-mono-tabular text-[var(--text-muted)]">
              {display.description}
            </BaseDialog.Description>
          )}
        </div>
        <div className="flex shrink-0 items-center gap-1.5">
          {display.headerActions}
          <BaseDialog.Close
            aria-label="关闭弹窗"
            className="rounded-lg p-1.5 text-[var(--text-muted)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
          >
            <X className="size-4" aria-hidden="true" />
          </BaseDialog.Close>
        </div>
      </div>

      {/* 未保存变更放弃确认条：采用 grid-rows 平滑展开与收起，消除突发挤跳感 */}
      <div
        aria-hidden={!confirmDiscard || undefined}
        {...(!confirmDiscard ? { inert: true } : {})}
        className={cn(
          'grid shrink-0 transition-[grid-template-rows,opacity] duration-200 ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-opacity',
          confirmDiscard ? 'grid-rows-[1fr] opacity-100' : 'grid-rows-[0fr] opacity-0',
        )}
      >
        <div className="min-h-0 overflow-hidden">
          <div
            role={confirmDiscard ? 'alert' : undefined}
            className="flex flex-wrap items-center justify-between gap-2 border-b border-amber-500/35 bg-amber-500/12 px-6 py-2.5 text-xs text-amber-800 dark:text-amber-200"
          >
            <span className="inline-flex items-center gap-1.5 font-medium">
              <AlertTriangle className="size-4 shrink-0 text-amber-600 dark:text-amber-400" aria-hidden="true" />
              {dirtyConfirmText}
            </span>
            <div className="flex items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="secondary"
                onClick={() => setConfirmDiscard(false)}
              >
                继续编辑
              </Button>
              <Button
                type="button"
                size="sm"
                variant="danger"
                onClick={() => {
                  setConfirmDiscard(false);
                  onOpenChange(false);
                }}
              >
                放弃并关闭
              </Button>
            </div>
          </div>
        </div>
      </div>

      <div className="min-h-0 flex-1 overflow-y-auto px-6 py-5">{display.children}</div>
      {display.footer && (
        <div className="flex shrink-0 items-center justify-end gap-2 border-t border-[var(--border-subtle)] bg-[var(--surface-panel)] px-6 py-3.5">
          {display.footer}
        </div>
      )}
    </BaseDialog.Popup>
  );

  return (
    <BaseDialog.Root
      open={open}
      onOpenChange={handleOpenChange}
      onOpenChangeComplete={handleOpenChangeComplete}
    >
      <BaseDialog.Portal>
        <BaseDialog.Backdrop className="console-dialog-backdrop fixed inset-0 z-40 bg-slate-950/50" />
        {isDrawer ? (
          popupBody
        ) : (
          <BaseDialog.Viewport className="pointer-events-none fixed inset-0 z-50 flex items-center justify-center p-4">
            {popupBody}
          </BaseDialog.Viewport>
        )}
      </BaseDialog.Portal>
    </BaseDialog.Root>
  );
}
