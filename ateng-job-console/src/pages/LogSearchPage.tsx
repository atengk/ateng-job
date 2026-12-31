/**
 * 全局「日志检索」视图（仅在 /bootstrap capabilities.logSearch === true 时由侧栏条件挂载）。
 *
 * <p>主流程概览：1) 校验能力开关 capabilities.logSearch 与 ateng-job:log:read 权限，不满足时渲染降级/鉴权提示；
 * 2) 维护多维检索表单（关键词、定义键、工作组、日志级别、精确到秒时间窗）并调用 GET /logs/search 分页查询；
 * 3) 以纯文本 React <mark> 渲染多词高亮命中表格，点击任意行携 executionId/attempt/seq 深链直达执行日志终端。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useState } from 'react';
import { useNavigate } from 'react-router';
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import {
  ArrowUpRight,
  ChevronLeft,
  ChevronRight,
  FileSearch,
  RefreshCw,
  RotateCcw,
  Search,
  ShieldAlert,
  WrapText,
} from 'lucide-react';
import { adminApi, AdminApiError, type LogSearchParams } from '../api/client';
import {
  JOB_PERMISSIONS,
  type LogLevel,
  type LogSearchHitResponse,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { formatEpochMs, formatShortId } from '../utils/format';
import { splitHighlightSegments } from '../utils/highlightText';
import { Badge, type BadgeTone } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { cn } from '../components/ui/cn';
import {
  DateTimeRangePicker,
  type DateTimeRangeValue,
} from '../components/ui/DateTimeRangePicker';

// ===== 检索常量与日志级别样式映射 =====

const LEVEL_OPTIONS: LogLevel[] = ['INFO', 'WARN', 'ERROR', 'SYSTEM'];

const LEVEL_BADGE_TONE: Record<LogLevel, BadgeTone> = {
  INFO: 'info',
  WARN: 'warn',
  ERROR: 'danger',
  SYSTEM: 'neutral',
};

const DEFAULT_PAGE_SIZE = 50;

export function LogSearchPage() {
  // ===== 权限与能力开关 + 表单状态 =====
  const { bootstrap, hasPermission } = useConsole();
  const navigate = useNavigate();

  const logSearchEnabled = Boolean(bootstrap?.capabilities?.logSearch);
  const canReadLog = hasPermission(JOB_PERMISSIONS.LOG_READ);

  const [draftKeyword, setDraftKeyword] = useState('');
  const [draftDefKey, setDraftDefKey] = useState('');
  const [draftWorkerGroup, setDraftWorkerGroup] = useState('');
  const [draftLevel, setDraftLevel] = useState<LogLevel | ''>('');
  const [draftRange, setDraftRange] = useState<DateTimeRangeValue>({});
  const [rangeError, setRangeError] = useState<string | null>(null);
  // 默认开启自动换行（含超长无空格 JSON/URL 强制断行），避免桌面视口出现横向滚动条并裁切右侧「查看上下文」列
  const [wrapLines, setWrapLines] = useState(true);

  const [applied, setApplied] = useState<LogSearchParams>({
    page: 1,
    size: DEFAULT_PAGE_SIZE,
  });

  const searchQuery = useQuery({
    queryKey: ['log-search', applied],
    queryFn: () => adminApi.searchLogs(applied),
    enabled: logSearchEnabled && canReadLog,
    placeholderData: keepPreviousData,
  });

  const handleSearch = (event: React.FormEvent) => {
    event.preventDefault();
    if (rangeError) {
      return;
    }
    setApplied({
      keyword: draftKeyword.trim() || undefined,
      definitionKey: draftDefKey.trim() || undefined,
      workerGroup: draftWorkerGroup.trim() || undefined,
      level: draftLevel,
      from: draftRange.fromMs,
      to: draftRange.toMs,
      page: 1,
      size: applied.size ?? DEFAULT_PAGE_SIZE,
    });
  };

  const handleReset = () => {
    setDraftKeyword('');
    setDraftDefKey('');
    setDraftWorkerGroup('');
    setDraftLevel('');
    setDraftRange({});
    setRangeError(null);
    setApplied({ page: 1, size: DEFAULT_PAGE_SIZE });
  };

  const handleOpenHitContext = (hit: LogSearchHitResponse) => {
    if (!hit.executionId) {
      return;
    }
    const qs = new URLSearchParams({
      executionId: hit.executionId,
      tab: 'logs',
    });
    if (hit.attempt && hit.attempt > 0) {
      qs.set('attempt', String(hit.attempt));
    }
    if (hit.seq && hit.seq > 0) {
      qs.set('seq', String(hit.seq));
    }
    navigate(`/executions?${qs.toString()}`);
  };

  if (!logSearchEnabled) {
    return (
      <div
        data-testid="log-search-unavailable"
        role="status"
        className="console-card flex flex-1 flex-col items-center justify-center gap-3 rounded-2xl p-10 text-center"
      >
        <FileSearch className="size-10 text-[var(--text-muted)]" aria-hidden="true" />
        <h2 className="text-sm font-semibold text-[var(--text-primary)]">
          当前集群未启用跨执行全文日志检索能力
        </h2>
        <p className="max-w-lg text-xs leading-relaxed text-[var(--text-secondary)]">
          后端 <code className="font-mono-tabular">/bootstrap</code> 返回{' '}
          <code className="font-mono-tabular">capabilities.logSearch = false</code>。
          如需开启全局日志检索，请按需装配支持 <code className="font-mono-tabular">SearchableJobLogStore</code>{' '}
          的外部日志存储插件（如 <code className="font-mono-tabular">ateng-job-plugin-log-es</code> 或{' '}
          <code className="font-mono-tabular">ateng-job-plugin-log-clickhouse</code>）。
        </p>
        <Button type="button" variant="secondary" size="sm" onClick={() => navigate('/executions')}>
          前往执行历史查看单实例日志
        </Button>
      </div>
    );
  }

  if (!canReadLog) {
    return (
      <div
        data-testid="log-search-forbidden"
        role="status"
        className="console-card flex flex-1 flex-col items-center justify-center gap-3 rounded-2xl p-10 text-center"
      >
        <ShieldAlert className="size-10 text-amber-500" aria-hidden="true" />
        <h2 className="text-sm font-semibold text-[var(--text-primary)]">缺少全局日志检索权限</h2>
        <p className="max-w-md text-xs text-[var(--text-secondary)]">
          当前主体缺少 <code className="font-mono-tabular">ateng-job:log:read</code> 权限，无法执行跨执行实例日志检索。
        </p>
      </div>
    );
  }

  const items = searchQuery.data?.items ?? [];
  const total = searchQuery.data?.total ?? 0;
  const page = applied.page ?? 1;
  const size = applied.size ?? DEFAULT_PAGE_SIZE;
  const totalPages = Math.max(1, Math.ceil(total / size));

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3.5">
      {/* 多维全文检索表单（语义 <search> 地标 + 精确到秒时间范围） */}
      <search className="shrink-0">
        <form
          onSubmit={handleSearch}
          noValidate
          aria-label="全局日志检索表单"
          className="console-card space-y-3 rounded-2xl p-4"
        >
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <div className="space-y-1">
              <label
                htmlFor="log-search-keyword"
                className="block text-[11px] font-medium text-[var(--text-muted)]"
              >
                关键词 (keyword)
              </label>
              <div className="relative">
                <Search
                  className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
                  aria-hidden="true"
                />
                <input
                  id="log-search-keyword"
                  name="keyword"
                  type="search"
                  value={draftKeyword}
                  onChange={(e) => setDraftKeyword(e.target.value)}
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  enterKeyHint="search"
                  placeholder="输入报错码、订单号或日志关键词..."
                  className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-2.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
                />
              </div>
            </div>

            <div className="space-y-1">
              <label
                htmlFor="log-search-def"
                className="block text-[11px] font-medium text-[var(--text-muted)]"
              >
                任务定义键 (definitionKey)
              </label>
              <input
                id="log-search-def"
                name="definitionKey"
                type="text"
                value={draftDefKey}
                onChange={(e) => setDraftDefKey(e.target.value)}
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                placeholder="order-reconcile"
                className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
              />
            </div>

            <div className="space-y-1">
              <label
                htmlFor="log-search-group"
                className="block text-[11px] font-medium text-[var(--text-muted)]"
              >
                工作组 (workerGroup)
              </label>
              <input
                id="log-search-group"
                name="workerGroup"
                type="text"
                value={draftWorkerGroup}
                onChange={(e) => setDraftWorkerGroup(e.target.value)}
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                placeholder="default"
                className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs font-mono-tabular text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
              />
            </div>

            <div className="space-y-1">
              <label
                htmlFor="log-search-level"
                className="block text-[11px] font-medium text-[var(--text-muted)]"
              >
                日志级别 (level)
              </label>
              <select
                id="log-search-level"
                name="level"
                value={draftLevel}
                onChange={(e) => setDraftLevel(e.target.value as LogLevel | '')}
                className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2.5 text-xs text-[var(--text-primary)]"
              >
                <option value="">全部级别</option>
                {LEVEL_OPTIONS.map((lv) => (
                  <option key={lv} value={lv}>
                    {lv}
                  </option>
                ))}
              </select>
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3 border-t border-[var(--border-subtle)] pt-3">
            <DateTimeRangePicker
              value={draftRange}
              onChange={setDraftRange}
              onValidationChange={setRangeError}
              label="日志产生时间范围（精确到秒）"
              className="flex-1"
            />
            <div className="flex items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={() => void searchQuery.refetch()}
                disabled={searchQuery.isFetching}
              >
                <RefreshCw
                  className={cn('size-3.5', searchQuery.isFetching && 'animate-spin')}
                  aria-hidden="true"
                />
                刷新
              </Button>
              <Button type="button" size="sm" variant="secondary" onClick={handleReset}>
                <RotateCcw className="size-3.5" aria-hidden="true" />
                重置
              </Button>
              <Button type="submit" size="sm" variant="primary">
                <Search className="size-3.5" aria-hidden="true" />
                检索日志
              </Button>
            </div>
          </div>
        </form>
      </search>

      {searchQuery.isError && (
        <div
          role="alert"
          className="shrink-0 rounded-xl border border-rose-500/35 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300"
        >
          日志检索失败：
          {searchQuery.error instanceof AdminApiError
            ? `[${searchQuery.error.code}] ${searchQuery.error.message}`
            : searchQuery.error instanceof Error
              ? searchQuery.error.message
              : '未知错误'}
        </div>
      )}

      {/* 命中结果表格（支持关键词 <mark> 高亮、自动换行切换与点击直达执行上下文） */}
      <div className="console-card flex min-h-[260px] flex-1 flex-col overflow-hidden rounded-2xl">
        <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--surface-elevated)]/65 px-3.5 py-2 text-[11px] text-[var(--text-muted)]">
          <span>点击任意命中行可携 Attempt 与行号直达对应执行日志上下文</span>
          <Button
            type="button"
            size="sm"
            variant="ghost"
            data-testid="log-search-wrap-toggle"
            onClick={() => setWrapLines((prev) => !prev)}
            aria-pressed={wrapLines}
            title={wrapLines ? '已开启自动换行，点击切换为单行横向滚动' : '当前单行横向滚动，点击开启自动换行'}
            className={cn(
              'h-7 px-2 text-[11px]',
              wrapLines
                ? 'border border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                : 'text-[var(--text-secondary)]',
            )}
          >
            <WrapText className="size-3" aria-hidden="true" />
            自动换行
          </Button>
        </div>
        <div
          tabIndex={0}
          role="region"
          aria-label="全局日志检索结果列表"
          className="console-table-scroll min-h-0 flex-1 overflow-auto"
        >
          <table className="w-full border-separate border-spacing-0 text-left text-xs">
            <thead className="sticky top-0 z-10 bg-[var(--surface-elevated)] text-[11px] font-semibold tracking-wider text-[var(--text-muted)]">
              <tr>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-3 whitespace-nowrap">
                  时间
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">
                  级别
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">
                  定义 / 工作组
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-2.5 py-3 whitespace-nowrap">
                  执行实例
                </th>
                <th
                  scope="col"
                  className={cn(
                    'border-b border-[var(--border-subtle)] px-2.5 py-3',
                    wrapLines ? 'w-full min-w-[240px] max-w-0' : 'min-w-[240px] whitespace-nowrap',
                  )}
                >
                  日志内容
                </th>
                <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-3 text-right whitespace-nowrap">
                  上下文
                </th>
              </tr>
            </thead>
            <tbody>
              {searchQuery.isLoading ? (
                <tr>
                  <td colSpan={6} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                    正在检索日志...
                  </td>
                </tr>
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={6} className="px-4 py-14 text-center text-sm text-[var(--text-muted)]">
                    未检索到匹配的日志记录
                  </td>
                </tr>
              ) : (
                items.map((hit) => {
                  const lv: LogLevel = hit.level ?? 'INFO';
                  const key = `${hit.executionId ?? 'unknown'}:${hit.attempt ?? 1}:${hit.seq ?? 0}`;
                  const segments = splitHighlightSegments(hit.message ?? '', applied.keyword);
                  return (
                    <tr
                      key={key}
                      data-testid="log-search-hit-row"
                      onClick={() => handleOpenHitContext(hit)}
                      className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/50"
                    >
                      <td className="border-b border-[var(--border-subtle)] px-3 py-3 align-top whitespace-nowrap font-mono-tabular text-[var(--text-secondary)]">
                        {formatEpochMs(hit.loggedAt)}
                      </td>
                      <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-top whitespace-nowrap">
                        <Badge tone={LEVEL_BADGE_TONE[lv]}>{lv}</Badge>
                      </td>
                      <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-top whitespace-nowrap">
                        <p className="font-mono-tabular font-semibold text-[var(--text-primary)]">
                          {hit.definitionKey ?? '—'}
                        </p>
                        <p className="mt-0.5 font-mono-tabular text-[11px] text-[var(--text-muted)]">
                          {hit.workerGroup ?? 'default'}
                        </p>
                      </td>
                      <td className="border-b border-[var(--border-subtle)] px-2.5 py-3 align-top whitespace-nowrap">
                        <p
                          title={hit.executionId}
                          className="font-mono-tabular font-medium text-[var(--text-primary)]"
                        >
                          {formatShortId(hit.executionId)}
                        </p>
                        {hit.executionId && <span className="visually-hidden">{hit.executionId}</span>}
                        <p className="mt-0.5 font-mono-tabular text-[11px] text-[var(--text-muted)]">
                          Attempt #{hit.attempt ?? 1} · 行 #{hit.seq ?? 1}
                        </p>
                      </td>
                      <td
                        className={cn(
                          'border-b border-[var(--border-subtle)] px-2.5 py-3 align-top',
                          wrapLines ? 'w-full min-w-[240px] max-w-0' : 'whitespace-nowrap',
                        )}
                      >
                        <p
                          data-testid="log-search-hit-message"
                          className={cn(
                            'font-mono-tabular leading-5 text-[var(--text-primary)]',
                            wrapLines ? 'whitespace-pre-wrap break-all' : 'whitespace-pre',
                          )}
                        >
                          {segments.map((seg, idx) =>
                            seg.matched ? (
                              <mark
                                key={idx}
                                className="rounded bg-amber-300/65 px-0.5 font-semibold text-slate-950 dark:bg-amber-400/35 dark:text-amber-50 dark:ring-1 dark:ring-amber-300/40"
                              >
                                {seg.text}
                              </mark>
                            ) : (
                              <span key={idx}>{seg.text}</span>
                            ),
                          )}
                        </p>
                      </td>
                      <td className="border-b border-[var(--border-subtle)] px-3 py-3 text-right align-top whitespace-nowrap">
                        <Button
                          type="button"
                          size="sm"
                          variant="ghost"
                          aria-label={`跳转到执行 ${hit.executionId ?? ''} 日志上下文`}
                          onClick={(e) => {
                            e.stopPropagation();
                            handleOpenHitContext(hit);
                          }}
                        >
                          查看上下文
                          <ArrowUpRight className="size-3.5" aria-hidden="true" />
                        </Button>
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* 分页底栏 */}
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 text-xs text-[var(--text-muted)]">
        <span data-testid="log-search-summary" role="status" aria-live="polite" className="font-mono-tabular">
          共命中 <strong className="font-semibold text-[var(--text-primary)]">{total}</strong> 条 · 第 {page} /{' '}
          {totalPages} 页
        </span>
        <div className="flex items-center gap-2">
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={page <= 1}
            onClick={() => setApplied((prev) => ({ ...prev, page: Math.max(1, (prev.page ?? 1) - 1) }))}
          >
            <ChevronLeft className="size-3.5" aria-hidden="true" />
            上一页
          </Button>
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={page >= totalPages}
            onClick={() => setApplied((prev) => ({ ...prev, page: Math.min(totalPages, (prev.page ?? 1) + 1) }))}
          >
            下一页
            <ChevronRight className="size-3.5" aria-hidden="true" />
          </Button>
        </div>
      </div>
    </div>
  );
}
