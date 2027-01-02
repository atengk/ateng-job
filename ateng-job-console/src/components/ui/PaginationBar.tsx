/**
 * 全站统一分页控制条（支持每页条数切换 10/20/50/100、智能紧凑页码跳转与总条数展示）。
 *
 * <p>默认以圆角卡片形态（console-card rounded-2xl）与上方工具条及表格卡片视觉对齐；
 * 嵌入表格卡片内部时传入 embedded 切换为无缝顶边分隔条。</p>
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { ChevronLeft, ChevronRight } from 'lucide-react';
import { Button } from './Button';
import { cn } from './cn';

export interface PaginationBarProps {
  page: number;
  size: number;
  total: number;
  pageSizeOptions?: readonly number[];
  /** 总条数前缀文案，默认“共” */
  totalPrefix?: string;
  /** 嵌入外层卡片内部时设为 true，去除外边框与圆角阴影 */
  embedded?: boolean;
  /** 可选汇总文本 testid（如 log-search-summary） */
  summaryTestId?: string;
  extraHint?: string;
  onPageChange: (nextPage: number) => void;
  onSizeChange?: (nextSize: number) => void;
}

const DEFAULT_PAGE_SIZES = [10, 20, 50, 100] as const;

/** 计算紧凑页码列表（多页时以省略号折叠中间区段，最多展示 7 个槽位） */
function buildCompactPageNumbers(current: number, totalPages: number): Array<number | 'ellipsis'> {
  if (totalPages <= 7) {
    return Array.from({ length: totalPages }, (_, idx) => idx + 1);
  }
  const pages: Array<number | 'ellipsis'> = [1];
  const start = Math.max(2, current - 1);
  const end = Math.min(totalPages - 1, current + 1);

  if (start > 2) {
    pages.push('ellipsis');
  }
  for (let p = start; p <= end; p++) {
    pages.push(p);
  }
  if (end < totalPages - 1) {
    pages.push('ellipsis');
  }
  pages.push(totalPages);
  return pages;
}

export function PaginationBar({
  page,
  size,
  total,
  pageSizeOptions = DEFAULT_PAGE_SIZES,
  totalPrefix = '共',
  embedded = false,
  summaryTestId,
  extraHint,
  onPageChange,
  onSizeChange,
}: PaginationBarProps) {
  const totalPages = Math.max(1, Math.ceil(total / Math.max(1, size)));
  const safePage = Math.min(Math.max(1, page), totalPages);
  const pageTokens = totalPages > 1 ? buildCompactPageNumbers(safePage, totalPages) : [];

  return (
    <nav
      aria-label="分页导航"
      className={cn(
        'flex shrink-0 flex-wrap items-center justify-between gap-2 px-4 py-2.5 text-xs text-[var(--text-secondary)]',
        embedded
          ? 'border-t border-[var(--border-subtle)] bg-[var(--surface-panel)]'
          : 'console-card rounded-2xl',
      )}
    >
      <div className="flex flex-wrap items-center gap-3 font-mono-tabular">
        <span data-testid={summaryTestId} role="status" aria-live="polite">
          {totalPrefix}{' '}
          <strong className="font-semibold text-[var(--text-primary)]">
            {total.toLocaleString('zh-CN')}
          </strong>{' '}
          条 · 第 {safePage} / {totalPages} 页
        </span>
        {extraHint && <span className="text-[11px] text-[var(--brand)]">{extraHint}</span>}
        {onSizeChange && (
          <label className="inline-flex items-center gap-1.5 text-[11px] text-[var(--text-muted)]">
            <span>每页</span>
            <select
              aria-label="每页显示条数"
              value={size}
              onChange={(e) => {
                const nextSize = Number(e.target.value);
                if (Number.isFinite(nextSize) && nextSize > 0) {
                  onSizeChange(nextSize);
                }
              }}
              className="console-field-input h-7 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-1.5 text-xs font-mono-tabular text-[var(--text-primary)]"
            >
              {pageSizeOptions.map((opt) => (
                <option key={opt} value={opt}>
                  {opt} 条
                </option>
              ))}
            </select>
          </label>
        )}
      </div>

      <div className="flex items-center gap-1.5">
        <Button
          type="button"
          size="sm"
          variant="secondary"
          disabled={safePage <= 1}
          onClick={() => onPageChange(Math.max(1, safePage - 1))}
        >
          <ChevronLeft className="size-3.5" aria-hidden="true" />
          上一页
        </Button>

        {pageTokens.length > 0 && (
          <div className="hidden items-center gap-1 sm:inline-flex">
            {pageTokens.map((token, idx) =>
              token === 'ellipsis' ? (
                <span
                  key={`ellipsis-${idx}`}
                  aria-hidden="true"
                  className="px-1 font-mono-tabular text-[var(--text-muted)] select-none"
                >
                  …
                </span>
              ) : (
                <button
                  key={token}
                  type="button"
                  aria-label={`第 ${token} 页`}
                  aria-current={token === safePage ? 'page' : undefined}
                  onClick={() => {
                    if (token !== safePage) {
                      onPageChange(token);
                    }
                  }}
                  className={cn(
                    'inline-flex h-8 min-w-8 items-center justify-center rounded-lg px-2 font-mono-tabular text-xs font-medium transition-colors cursor-pointer focus-visible:outline-2 focus-visible:outline-[var(--brand)]',
                    token === safePage
                      ? 'bg-[var(--brand-soft)] font-semibold text-[var(--brand)] ring-1 ring-[var(--brand)]/40'
                      : 'text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
                  )}
                >
                  {token}
                </button>
              ),
            )}
          </div>
        )}

        <Button
          type="button"
          size="sm"
          variant="secondary"
          disabled={safePage >= totalPages}
          onClick={() => onPageChange(Math.min(totalPages, safePage + 1))}
        >
          下一页
          <ChevronRight className="size-3.5" aria-hidden="true" />
        </Button>
      </div>
    </nav>
  );
}
