/**
 * 表格行内低频/高危动作收纳菜单（⋯）：基于 @base-ui/react/menu，支持视口边缘防裁切自动翻转、
 * 触发器方向弹性展开/收起过渡、键盘方向键导航、Esc/外部点击关闭与危险区物理隔离。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { Fragment, useState, type ReactNode } from 'react';
import { Menu } from '@base-ui/react/menu';
import { MoreHorizontal } from 'lucide-react';
import { cn } from './cn';

export interface RowActionMenuItem {
  key: string;
  label: string;
  icon?: ReactNode;
  danger?: boolean;
  disabled?: boolean;
  hidden?: boolean;
  dividerBefore?: boolean;
  onSelect: () => void;
}

export interface RowActionMenuProps {
  ariaLabel: string;
  items: RowActionMenuItem[];
}

export function RowActionMenu({ ariaLabel, items }: RowActionMenuProps) {
  const [open, setOpen] = useState(false);
  const visibleItems = items.filter((item) => item && !item.hidden);

  if (visibleItems.length === 0) {
    return null;
  }

  return (
    <Menu.Root open={open} onOpenChange={setOpen} modal={false}>
      <Menu.Trigger
        type="button"
        aria-label={ariaLabel}
        title="更多操作"
        onClick={(e) => e.stopPropagation()}
        className={cn(
          'inline-flex h-7 w-7 items-center justify-center rounded-md text-[var(--text-secondary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
          open && 'bg-[var(--surface-hover)] text-[var(--text-primary)]',
        )}
      >
        <MoreHorizontal className="size-4" aria-hidden="true" />
      </Menu.Trigger>

      <Menu.Portal>
        <Menu.Positioner
          side="bottom"
          align="end"
          sideOffset={6}
          collisionPadding={8}
          className="z-[55]"
        >
          <Menu.Popup
            onClick={(e) => e.stopPropagation()}
            className="console-menu-popup min-w-40 rounded-xl border border-[var(--border-strong)] bg-[var(--surface-panel)] p-1.5 focus:outline-none"
          >
            {visibleItems.map((item) => (
              <Fragment key={item.key}>
                {item.dividerBefore && (
                  <Menu.Separator className="my-1 border-t border-[var(--border-subtle)]" />
                )}
                <Menu.Item
                  disabled={item.disabled}
                  onClick={() => item.onSelect()}
                  className={cn(
                    'flex w-full select-none items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-xs font-medium outline-none transition-colors cursor-pointer data-[disabled]:cursor-not-allowed data-[disabled]:opacity-45',
                    item.danger
                      ? 'text-[var(--status-danger)] data-[highlighted]:bg-rose-500/10'
                      : 'text-[var(--text-primary)] data-[highlighted]:bg-[var(--surface-hover)]',
                  )}
                >
                  {item.icon && <span className="shrink-0 opacity-85">{item.icon}</span>}
                  <span className="truncate">{item.label}</span>
                </Menu.Item>
              </Fragment>
            ))}
          </Menu.Popup>
        </Menu.Positioner>
      </Menu.Portal>
    </Menu.Root>
  );
}
