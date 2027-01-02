/**
 * 遵循 Modern Web Guidance 可访问排序表头组件：仅在当前排序列的 th 标注 aria-sort，内部采用原生 button。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { ArrowDown, ArrowUp, ArrowUpDown } from 'lucide-react';
import { cn } from './cn';

export type SortDirection = 'asc' | 'desc';

export interface SortState<K extends string = string> {
  key: K;
  dir: SortDirection;
}

export interface SortableHeaderButtonProps {
  label: string;
  active: boolean;
  dir?: SortDirection;
  onToggle: () => void;
  className?: string;
}

export function SortableHeaderButton({
  label,
  active,
  dir,
  onToggle,
  className,
}: SortableHeaderButtonProps) {
  return (
    <button
      type="button"
      aria-description="可点击排序"
      onClick={onToggle}
      className={cn(
        'inline-flex min-h-6 items-center gap-1 rounded px-1 -ml-1 text-[11px] font-semibold uppercase tracking-wider transition-colors hover:text-[var(--text-primary)] cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
        active ? 'text-[var(--brand)]' : 'text-[var(--text-muted)]',
        className,
      )}
    >
      <span>{label}</span>
      {active ? (
        dir === 'asc' ? (
          <ArrowUp className="size-3 shrink-0" aria-hidden="true" />
        ) : (
          <ArrowDown className="size-3 shrink-0" aria-hidden="true" />
        )
      ) : (
        <ArrowUpDown className="size-3 shrink-0 opacity-45" aria-hidden="true" />
      )}
    </button>
  );
}

export function nextSortState<K extends string>(
  current: SortState<K> | null,
  key: K,
  defaultDir: SortDirection = 'desc',
): SortState<K> | null {
  if (!current || current.key !== key) {
    return { key, dir: defaultDir };
  }
  if (current.dir === defaultDir) {
    return { key, dir: defaultDir === 'asc' ? 'desc' : 'asc' };
  }
  return null;
}
