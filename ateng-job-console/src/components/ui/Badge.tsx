/**
 * 语义状态与告警徽标组件（精致圆角胶囊，文字 + 柔和边框 + 背景组合）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { ReactNode } from 'react';
import { cn } from './cn';

export type BadgeTone = 'neutral' | 'info' | 'ok' | 'warn' | 'danger';

const TONE_CLASSES: Record<BadgeTone, string> = {
  neutral:
    'border-[var(--border-subtle)] bg-[var(--surface-elevated)] text-[var(--text-secondary)]',
  info:
    'border-sky-500/30 bg-sky-500/10 text-sky-700 dark:border-sky-400/30 dark:bg-sky-400/12 dark:text-sky-300',
  ok:
    'border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:border-emerald-400/30 dark:bg-emerald-400/12 dark:text-emerald-300',
  warn:
    'border-amber-500/35 bg-amber-500/12 text-amber-700 dark:border-amber-400/35 dark:bg-amber-400/12 dark:text-amber-300',
  danger:
    'border-rose-500/35 bg-rose-500/12 text-rose-700 dark:border-rose-400/35 dark:bg-rose-400/12 dark:text-rose-300',
};

export interface BadgeProps {
  tone?: BadgeTone;
  className?: string;
  children: ReactNode;
}

export function Badge({ tone = 'neutral', className, children }: BadgeProps) {
  return (
    <span
      className={cn(
        'inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-[11px] font-medium leading-4 whitespace-nowrap tracking-tight',
        TONE_CLASSES[tone],
        className,
      )}
    >
      {children}
    </span>
  );
}
