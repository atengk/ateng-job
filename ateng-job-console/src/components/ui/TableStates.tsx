/**
 * 全站统一的数据加载骨架屏、后台流式刷新条、引导型空态与一键重试错误提示组件。
 *
 * <p>配合 CSS 令牌驱动的 oklab 表面骨架色，确保浅色/深色与高对比模式下均无布局跳动，
 * 并通过 aria-busy / role="status" / role="alert" 提供一致的无障碍语义。</p>
 *
 * @author Ateng
 * @since 2027-01-02
 */
import type { ReactNode } from 'react';
import { AlertCircle, Inbox, RefreshCw } from 'lucide-react';
import { Button } from './Button';
import { cn } from './cn';

/** 通用矩形骨架占位块 */
export function SkeletonBlock({ className }: { className?: string }) {
  return <span aria-hidden="true" className={cn('console-skeleton inline-block', className)} />;
}

/** 表格首屏加载多行骨架占位，预留自然行高以降低加载完成时的布局跳动 */
export function TableSkeletonRows({
  columns,
  rows = 6,
  label = '正在加载数据...',
}: {
  columns: number;
  rows?: number;
  label?: string;
}) {
  const widthPattern = ['w-3/4', 'w-2/3', 'w-4/5', 'w-1/2', 'w-3/5', 'w-5/6'];
  return (
    <>
      <tr className="visually-hidden">
        <td colSpan={columns} role="status" aria-live="polite">
          {label}
        </td>
      </tr>
      {Array.from({ length: rows }).map((_, rowIdx) => (
        <tr key={`skeleton-row-${rowIdx}`} aria-hidden="true">
          {Array.from({ length: columns }).map((__, colIdx) => {
            const isFirst = colIdx === 0;
            const isLast = colIdx === columns - 1;
            const barWidth = widthPattern[(rowIdx + colIdx) % widthPattern.length];
            return (
              <td
                key={`skeleton-cell-${rowIdx}-${colIdx}`}
                className={cn(
                  'border-b border-[var(--border-subtle)] px-2.5 py-3.5 align-middle',
                  isLast && 'text-right',
                )}
              >
                {isFirst ? (
                  <div className="space-y-1.5">
                    <span className={cn('console-skeleton block h-3.5', barWidth)} />
                    <span className="console-skeleton block h-2.5 w-1/2 opacity-75" />
                  </div>
                ) : isLast ? (
                  <div className="inline-flex items-center justify-end gap-1.5">
                    <span className="console-skeleton block h-6 w-12 rounded-md" />
                    <span className="console-skeleton block h-6 w-7 rounded-md" />
                  </div>
                ) : (
                  <span className={cn('console-skeleton block h-3.5', barWidth)} />
                )}
              </td>
            );
          })}
        </tr>
      ))}
    </>
  );
}

/** 详情抽屉首屏骨架屏（头部状态条 + 网格元数据 + 主体内容块） */
export function DrawerSkeleton({ label = '正在加载详情...' }: { label?: string }) {
  return (
    <div className="space-y-4" aria-busy="true">
      <span role="status" className="visually-hidden">
        {label}
      </span>
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5">
        <div className="flex items-center gap-2">
          <SkeletonBlock className="h-5 w-16 rounded-full" />
          <SkeletonBlock className="h-5 w-20 rounded-full" />
          <SkeletonBlock className="h-5 w-24 rounded-full" />
        </div>
        <SkeletonBlock className="h-7 w-24 rounded-lg" />
      </div>
      <div className="grid grid-cols-1 gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-4 sm:grid-cols-2">
        {Array.from({ length: 6 }).map((_, idx) => (
          <div key={idx} className="space-y-1.5">
            <SkeletonBlock className="h-2.5 w-24 opacity-75" />
            <SkeletonBlock className={cn('h-4', idx % 2 === 0 ? 'w-3/4' : 'w-2/3')} />
          </div>
        ))}
      </div>
      <div className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-4">
        <SkeletonBlock className="h-3.5 w-36" />
        <SkeletonBlock className="h-24 w-full rounded-lg" />
      </div>
    </div>
  );
}

/** 表格/面板后台增量刷新时的顶部 2px 流式进度条 */
export function TableFetchingBar({ active }: { active: boolean }) {
  if (!active) {
    return null;
  }
  return (
    <div
      aria-hidden="true"
      className="console-fetching-bar pointer-events-none h-[2px] w-full shrink-0"
    />
  );
}

/** 统一引导型空态展示（图标 + 主标题 + 辅助说明 + 可选快捷操作区） */
export function TableEmptyState({
  icon,
  title,
  description,
  actions,
  className,
}: {
  icon?: ReactNode;
  title: string;
  description?: string;
  actions?: ReactNode;
  className?: string;
}) {
  return (
    <div
      role="status"
      className={cn(
        'mx-auto flex max-w-md flex-col items-center justify-center gap-2 py-12 text-center',
        className,
      )}
    >
      <div className="flex size-10 items-center justify-center rounded-2xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-[var(--text-muted)]">
        {icon ?? <Inbox className="size-5 opacity-75" aria-hidden="true" />}
      </div>
      <p className="text-sm font-medium text-[var(--text-primary)]">{title}</p>
      {description && (
        <p className="text-xs leading-relaxed text-[var(--text-muted)]">{description}</p>
      )}
      {actions && <div className="mt-1.5 flex flex-wrap items-center justify-center gap-2">{actions}</div>}
    </div>
  );
}

/** 统一接口报错条（内置一键重试按钮，便于运维就地恢复） */
export function QueryErrorBanner({
  title,
  error,
  onRetry,
  retrying = false,
  className,
}: {
  title: string;
  error: unknown;
  onRetry?: () => void;
  retrying?: boolean;
  className?: string;
}) {
  const detail = error instanceof Error ? error.message : '未知错误';
  return (
    <div
      role="alert"
      className={cn(
        'flex shrink-0 flex-wrap items-center justify-between gap-3 rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-700 dark:text-rose-300',
        className,
      )}
    >
      <div className="flex min-w-0 flex-1 items-start gap-2">
        <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
        <span className="min-w-0 break-words leading-5">
          <strong className="font-semibold">{title}：</strong>
          {detail}
        </span>
      </div>
      {onRetry && (
        <Button
          type="button"
          size="sm"
          variant="secondary"
          disabled={retrying}
          onClick={onRetry}
          className="h-7 shrink-0 border-rose-500/35 bg-[var(--surface-panel)] text-rose-700 hover:bg-rose-500/10 dark:text-rose-300"
        >
          <RefreshCw className={cn('size-3', retrying && 'animate-spin')} aria-hidden="true" />
          重试
        </Button>
      )}
    </div>
  );
}
