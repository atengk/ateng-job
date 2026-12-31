/**
 * 50,000 行高频原生 SSE 虚拟滚动实时日志终端组件（沉浸式深炭终端质感）。
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>底层持有默认容量 50,000 行的 LogRingBuffer，防无限增长打爆浏览器堆内存；</li>
 *   <li>通过 requestAnimationFrame 微批合帧（配合 50ms 兜底定时器）合并高频 SSE 推流渲染；</li>
 *   <li>日志视口声明独立 color-scheme: only dark 与深炭背景，在浅色与深色外层主题下均具备极佳终端可读性。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useVirtualizer } from '@tanstack/react-virtual';
import {
  ArrowDownToLine,
  ArrowUpToLine,
  Pause,
  Play,
  RefreshCw,
  Search,
  ShieldAlert,
  Trash2,
  WrapText,
} from 'lucide-react';
import {
  DEFAULT_LOG_RING_CAPACITY,
  LogRingBuffer,
  streamExecutionLogs,
  type LogStreamStatus,
} from '../../api/logStream';
import type { ExecutionLogItemResponse, LogLevel } from '../../api/types';
import { formatLogTime } from '../../utils/format';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';

const ROW_HEIGHT = 24;
const LEVEL_OPTIONS: Array<LogLevel | 'ALL'> = ['ALL', 'INFO', 'WARN', 'ERROR', 'SYSTEM'];

const LEVEL_BADGE_CLASSES: Record<LogLevel, string> = {
  INFO: 'bg-sky-400/15 text-sky-300 border-sky-400/25',
  WARN: 'bg-amber-400/15 text-amber-300 border-amber-400/30',
  ERROR: 'bg-rose-500/20 text-rose-300 border-rose-400/35',
  SYSTEM: 'bg-violet-400/15 text-violet-300 border-violet-400/30',
};

const LEVEL_ROW_TINT: Record<LogLevel, string> = {
  INFO: '',
  WARN: 'bg-amber-400/[0.04]',
  ERROR: 'bg-rose-500/[0.08]',
  SYSTEM: 'bg-violet-400/[0.06]',
};

const STATUS_META: Record<LogStreamStatus, { label: string; pillClass: string; dot: string }> = {
  connecting: {
    label: '连接中',
    pillClass: 'border-sky-400/30 bg-sky-400/15 text-sky-300',
    dot: 'bg-sky-400 animate-pulse',
  },
  streaming: {
    label: '实时推流',
    pillClass: 'border-emerald-400/30 bg-emerald-400/15 text-emerald-300',
    dot: 'bg-emerald-400 animate-pulse',
  },
  reconnecting: {
    label: '断线重连中',
    pillClass: 'border-amber-400/35 bg-amber-400/15 text-amber-300',
    dot: 'bg-amber-400 animate-pulse',
  },
  ended: {
    label: '已收口',
    pillClass: 'border-slate-700 bg-slate-800/90 text-slate-300',
    dot: 'bg-slate-400',
  },
  error: {
    label: '连接异常',
    pillClass: 'border-rose-400/35 bg-rose-500/20 text-rose-300',
    dot: 'bg-rose-500',
  },
  closed: {
    label: '已断开',
    pillClass: 'border-slate-700 bg-slate-800/90 text-slate-400',
    dot: 'bg-slate-500',
  },
};

export interface ExecutionLogTerminalProps {
  executionId: string;
  latestAttempt: number;
  canReadLog: boolean;
  initialAttemptFilter?: number | 'ALL';
  highlightSeq?: number | null;
  highlightAttempt?: number | null;
  capacity?: number;
}

export function ExecutionLogTerminal({
  executionId,
  latestAttempt,
  canReadLog,
  initialAttemptFilter = 'ALL',
  highlightSeq = null,
  highlightAttempt = null,
  capacity = DEFAULT_LOG_RING_CAPACITY,
}: ExecutionLogTerminalProps) {
  const ringRef = useRef<LogRingBuffer<ExecutionLogItemResponse> | null>(null);
  if (canReadLog && (!ringRef.current || ringRef.current.capacity !== capacity)) {
    ringRef.current = new LogRingBuffer(capacity);
  }
  const lastEventIdRef = useRef<string | undefined>(undefined);
  const mountedRef = useRef(true);
  const flushTimerRef = useRef<number | null>(null);
  const rafRef = useRef<number | null>(null);
  const scrollContainerRef = useRef<HTMLDivElement>(null);

  const [snapshotVersion, setSnapshotVersion] = useState(0);
  const [streamStatus, setStreamStatus] = useState<LogStreamStatus>('connecting');
  const [statusDetail, setStatusDetail] = useState<string | undefined>();
  const [lastHeartbeatAt, setLastHeartbeatAt] = useState<number | null>(null);
  const [attemptFilter, setAttemptFilter] = useState<number | 'ALL'>(initialAttemptFilter);
  const [levelFilter, setLevelFilter] = useState<LogLevel | 'ALL'>('ALL');
  const [keyword, setKeyword] = useState('');
  const [autoFollow, setAutoFollow] = useState(() => highlightSeq === null || highlightSeq === undefined);
  const [wrapLines, setWrapLines] = useState(true);
  const [reconnectToken, setReconnectToken] = useState(0);
  const [lastEventId, setLastEventId] = useState<string | undefined>();
  const scrolledHighlightKeyRef = useRef<string | null>(null);

  useEffect(() => {
    setAttemptFilter(initialAttemptFilter);
  }, [initialAttemptFilter]);

  const scheduleFlush = useCallback(() => {
    if (!mountedRef.current || rafRef.current !== null || flushTimerRef.current !== null) {
      return;
    }
    const commit = () => {
      if (rafRef.current !== null && typeof window.cancelAnimationFrame === 'function') {
        window.cancelAnimationFrame(rafRef.current);
      }
      rafRef.current = null;
      if (flushTimerRef.current !== null) {
        window.clearTimeout(flushTimerRef.current);
        flushTimerRef.current = null;
      }
      if (!mountedRef.current) {
        return;
      }
      setLastEventId(lastEventIdRef.current);
      setSnapshotVersion((v) => v + 1);
    };
    if (typeof window.requestAnimationFrame === 'function') {
      rafRef.current = window.requestAnimationFrame(commit);
    }
    flushTimerRef.current = window.setTimeout(commit, 50);
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      if (rafRef.current !== null && typeof window.cancelAnimationFrame === 'function') {
        window.cancelAnimationFrame(rafRef.current);
        rafRef.current = null;
      }
      if (flushTimerRef.current !== null) {
        window.clearTimeout(flushTimerRef.current);
        flushTimerRef.current = null;
      }
    };
  }, []);

  useEffect(() => {
    ringRef.current?.clear();
    lastEventIdRef.current = undefined;
    scrolledHighlightKeyRef.current = null;
    setSnapshotVersion((v) => v + 1);
    setLastEventId(undefined);
    setLastHeartbeatAt(null);
    setStatusDetail(undefined);
  }, [executionId]);

  useEffect(() => {
    scrolledHighlightKeyRef.current = null;
    setAutoFollow(highlightSeq === null || highlightSeq === undefined);
  }, [executionId, highlightSeq, highlightAttempt]);

  useEffect(() => {
    if (!canReadLog) {
      return;
    }
    const ac = new AbortController();

    void streamExecutionLogs({
      executionId,
      signal: ac.signal,
      onStatusChange: (status, detail) => {
        if (ac.signal.aborted) return;
        setStreamStatus(status);
        setStatusDetail(detail);
      },
      onLog: (entry, evId) => {
        if (ac.signal.aborted) return;
        ringRef.current?.push(entry);
        if (evId && evId !== lastEventIdRef.current) {
          lastEventIdRef.current = evId;
        }
        scheduleFlush();
      },
      onHeartbeat: (hb) => {
        if (ac.signal.aborted) return;
        setLastHeartbeatAt(hb.ts ?? Date.now());
      },
      onEnd: () => {
        if (ac.signal.aborted) return;
        scheduleFlush();
      },
      onError: (err) => {
        if (ac.signal.aborted) return;
        setStatusDetail(err.message);
      },
    });

    return () => {
      ac.abort();
    };
  }, [executionId, canReadLog, reconnectToken, scheduleFlush]);

  const activeRing = ringRef.current;
  const bufferedCount = activeRing?.length ?? 0;
  const droppedCount = activeRing?.droppedCount ?? 0;
  const totalReceived = activeRing?.totalReceived ?? 0;
  const hasFilter = attemptFilter !== 'ALL' || levelFilter !== 'ALL' || keyword.trim().length > 0;

  const filteredIndices = useMemo(() => {
    void snapshotVersion;
    const ring = ringRef.current;
    if (!ring || !hasFilter) {
      return null;
    }
    const kw = keyword.trim().toLowerCase();
    const indices: number[] = [];
    for (let i = 0; i < ring.length; i++) {
      const item = ring.get(i);
      if (!item) continue;
      if (attemptFilter !== 'ALL' && (item.attempt ?? 1) !== attemptFilter) continue;
      if (levelFilter !== 'ALL' && item.level !== levelFilter) continue;
      if (kw.length > 0 && !(item.message ?? '').toLowerCase().includes(kw)) continue;
      indices.push(i);
    }
    return indices;
  }, [snapshotVersion, hasFilter, attemptFilter, levelFilter, keyword]);

  const visibleCount = filteredIndices ? filteredIndices.length : bufferedCount;

  const virtualizer = useVirtualizer({
    count: visibleCount,
    getScrollElement: () => scrollContainerRef.current,
    estimateSize: () => ROW_HEIGHT,
    overscan: 12,
    measureElement: (el) => {
      const h = el.getBoundingClientRect().height;
      return h > 0 ? h : ROW_HEIGHT;
    },
  });

  useEffect(() => {
    virtualizer.measure();
  }, [wrapLines, virtualizer]);

  useEffect(() => {
    if (autoFollow && visibleCount > 0) {
      virtualizer.scrollToIndex(visibleCount - 1, { align: 'end' });
    }
  }, [autoFollow, visibleCount, virtualizer]);

  useEffect(() => {
    if (highlightSeq === null || highlightSeq === undefined || visibleCount === 0) {
      return;
    }
    const targetKey = `${executionId}:${highlightAttempt ?? 'any'}:${highlightSeq}`;
    if (scrolledHighlightKeyRef.current === targetKey) {
      return;
    }
    const ring = ringRef.current;
    if (!ring) {
      return;
    }
    for (let vIdx = 0; vIdx < visibleCount; vIdx++) {
      const bufferIdx = filteredIndices ? filteredIndices[vIdx] : vIdx;
      const item = ring.get(bufferIdx);
      if (!item) continue;
      if (
        item.seq === highlightSeq &&
        (highlightAttempt === null || highlightAttempt === undefined || (item.attempt ?? 1) === highlightAttempt)
      ) {
        scrolledHighlightKeyRef.current = targetKey;
        virtualizer.scrollToIndex(vIdx, { align: 'center' });
        break;
      }
    }
  }, [executionId, highlightSeq, highlightAttempt, visibleCount, filteredIndices, snapshotVersion, virtualizer]);

  const handleManualScroll = useCallback(() => {
    const el = scrollContainerRef.current;
    if (!el) return;
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    if (distanceFromBottom > ROW_HEIGHT * 3 && autoFollow) {
      setAutoFollow(false);
    }
  }, [autoFollow]);

  const scrollToTop = () => {
    setAutoFollow(false);
    if (visibleCount > 0) {
      virtualizer.scrollToIndex(0, { align: 'start' });
    }
  };

  const scrollToBottom = () => {
    setAutoFollow(true);
    if (visibleCount > 0) {
      virtualizer.scrollToIndex(visibleCount - 1, { align: 'end' });
    }
  };

  const handleClear = () => {
    ringRef.current?.clear();
    setSnapshotVersion((v) => v + 1);
  };

  const handleReconnect = () => {
    ringRef.current?.clear();
    lastEventIdRef.current = undefined;
    setSnapshotVersion((v) => v + 1);
    setLastEventId(undefined);
    setReconnectToken((t) => t + 1);
  };

  if (!canReadLog) {
    return (
      <div
        role="status"
        className="flex flex-col items-center justify-center gap-2 rounded-2xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-12 text-center"
      >
        <ShieldAlert className="size-8 text-amber-500" aria-hidden="true" />
        <p className="text-sm font-semibold text-[var(--text-primary)]">缺少日志读取权限</p>
        <p className="text-xs text-[var(--text-secondary)]">
          需要具备 <code className="font-mono-tabular">ateng-job:log:read</code> 权限后方可建立 SSE 日志流。
        </p>
      </div>
    );
  }

  const attemptOptions = Array.from({ length: Math.max(1, latestAttempt) }, (_, idx) => idx + 1);
  const statusMeta = STATUS_META[streamStatus];
  const isStreamEnded = streamStatus === 'ended' || streamStatus === 'closed';

  return (
    <div className="flex flex-col gap-3">
      {/* 筛选控制行 */}
      <div className="flex flex-wrap items-center gap-2">
        <div className="flex items-center gap-1.5">
          <label htmlFor="log-attempt-filter" className="text-xs text-[var(--text-muted)]">
            Attempt
          </label>
          <select
            id="log-attempt-filter"
            value={attemptFilter === 'ALL' ? 'ALL' : String(attemptFilter)}
            onChange={(e) => setAttemptFilter(e.target.value === 'ALL' ? 'ALL' : Number(e.target.value))}
            className="console-field-input h-8 min-w-20 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
          >
            <option value="ALL">全部</option>
            {attemptOptions.map((att) => (
              <option key={att} value={String(att)}>
                #{att}
              </option>
            ))}
          </select>
        </div>

        <div className="flex items-center gap-1.5">
          <label htmlFor="log-level-filter" className="text-xs text-[var(--text-muted)]">
            级别
          </label>
          <select
            id="log-level-filter"
            value={levelFilter}
            onChange={(e) => setLevelFilter(e.target.value as LogLevel | 'ALL')}
            className="console-field-input h-8 min-w-20 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
          >
            {LEVEL_OPTIONS.map((lv) => (
              <option key={lv} value={lv}>
                {lv === 'ALL' ? '全部' : lv}
              </option>
            ))}
          </select>
        </div>

        <div className="relative min-w-44 flex-1">
          <Search
            className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
            aria-hidden="true"
          />
          <input
            type="search"
            aria-label="筛选日志关键词"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            placeholder="过滤日志关键词..."
            className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-2.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
          />
        </div>
      </div>

      {droppedCount > 0 && (
        <div
          role="status"
          className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-700 dark:text-amber-300"
        >
          日志超出前端环形缓冲上限（{capacity.toLocaleString('zh-CN')} 行），已自动淘汰最早的{' '}
          {droppedCount.toLocaleString('zh-CN')} 行以维持内存稳定。
        </div>
      )}

      {statusDetail && streamStatus === 'error' && (
        <div
          role="alert"
          className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2 text-xs text-rose-700 dark:text-rose-300"
        >
          日志流异常：{statusDetail}
        </div>
      )}

      {/* 沉浸式深炭终端容器 */}
      <div className="console-log-terminal overflow-hidden rounded-2xl shadow-lg">
        {/* 终端顶部状态栏与操作条 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-800/90 bg-[#0f1624] px-3.5 py-2 text-xs">
          <div className="flex flex-wrap items-center gap-2.5">
            <span role="status" aria-live="polite">
              <span
                className={cn(
                  'inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-[11px] font-medium leading-4 whitespace-nowrap',
                  statusMeta.pillClass,
                )}
              >
                <span className={cn('size-1.5 rounded-full', statusMeta.dot)} aria-hidden="true" />
                {statusMeta.label}
              </span>
            </span>
            <span className="font-mono-tabular text-slate-300" data-testid="log-received-count">
              已接收 {totalReceived.toLocaleString('zh-CN')} 行
            </span>
            <span className="font-mono-tabular text-[11px] text-slate-400">
              缓冲 {bufferedCount.toLocaleString('zh-CN')} / {capacity.toLocaleString('zh-CN')}
            </span>
            {highlightSeq !== null &&
              highlightSeq !== undefined &&
              (attemptFilter === 'ALL' ||
                highlightAttempt === null ||
                highlightAttempt === undefined ||
                attemptFilter === highlightAttempt) && (
                <span
                  data-testid="log-highlight-indicator"
                  className="rounded border border-amber-400/40 bg-amber-400/15 px-1.5 py-0.5 font-mono-tabular text-[10px] font-semibold text-amber-200"
                >
                  定位行 #{highlightSeq}
                </span>
              )}
            {lastEventId && (
              <span className="hidden font-mono-tabular text-[11px] text-slate-400 sm:inline">
                游标 {lastEventId}
              </span>
            )}
            {lastHeartbeatAt && (
              <span className="hidden font-mono-tabular text-[11px] text-slate-400 md:inline">
                心跳 {formatLogTime(lastHeartbeatAt)}
              </span>
            )}
          </div>

          <div className="flex flex-wrap items-center gap-1">
            <Button
              type="button"
              size="sm"
              variant="ghost"
              data-testid="log-wrap-toggle"
              onClick={() => setWrapLines((prev) => !prev)}
              aria-pressed={wrapLines}
              title={wrapLines ? '已开启自动换行，点击切换为单行横向滚动' : '当前单行横向滚动，点击开启自动换行'}
              className={cn(
                'h-7 px-2 text-[11px] hover:bg-slate-800 hover:text-white',
                wrapLines
                  ? 'border border-sky-400/35 bg-sky-400/15 text-sky-200'
                  : 'text-slate-300',
              )}
            >
              <WrapText className="size-3" aria-hidden="true" />
              自动换行
            </Button>
            {(!isStreamEnded || !autoFollow) && (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={() => setAutoFollow((prev) => !prev)}
                aria-pressed={autoFollow}
                className="h-7 px-2 text-[11px] text-slate-300 hover:bg-slate-800 hover:text-white"
              >
                {autoFollow ? (
                  <>
                    <Pause className="size-3" aria-hidden="true" />
                    暂停跟随
                  </>
                ) : (
                  <>
                    <Play className="size-3" aria-hidden="true" />
                    恢复跟随
                  </>
                )}
              </Button>
            )}
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={scrollToTop}
              className="h-7 px-2 text-[11px] text-slate-300 hover:bg-slate-800 hover:text-white"
            >
              <ArrowUpToLine className="size-3" aria-hidden="true" />
              顶部
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={scrollToBottom}
              className="h-7 px-2 text-[11px] text-slate-300 hover:bg-slate-800 hover:text-white"
            >
              <ArrowDownToLine className="size-3" aria-hidden="true" />
              底部
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={handleReconnect}
              className="h-7 px-2 text-[11px] text-slate-300 hover:bg-slate-800 hover:text-white"
            >
              <RefreshCw className="size-3" aria-hidden="true" />
              重拉
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={handleClear}
              className="h-7 px-2 text-[11px] text-slate-300 hover:bg-slate-800 hover:text-white"
            >
              <Trash2 className="size-3" aria-hidden="true" />
              清屏
            </Button>
          </div>
        </div>

        {/* 虚拟滚动日志视口 */}
        <div
          ref={scrollContainerRef}
          tabIndex={0}
          role="region"
          aria-label="执行实时日志终端"
          onScroll={handleManualScroll}
          data-testid="log-virtual-viewport"
          className="h-[460px] w-full overflow-auto bg-[#0b101b] font-mono-tabular text-xs leading-6 text-slate-200 overscroll-contain focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
        >
          {visibleCount === 0 ? (
            <div className="flex h-full flex-col items-center justify-center gap-1.5 text-xs text-slate-500">
              <p>
                {streamStatus === 'connecting' || streamStatus === 'streaming'
                  ? '等待实时日志输出...'
                  : '暂无匹配的日志记录'}
              </p>
            </div>
          ) : (
            <div
              style={{
                height: `${virtualizer.getTotalSize()}px`,
                width: wrapLines ? '100%' : 'max-content',
                minWidth: '100%',
                position: 'relative',
              }}
            >
              {virtualizer.getVirtualItems().map((vRow) => {
                const bufferIdx = filteredIndices ? filteredIndices[vRow.index] : vRow.index;
                const entry = activeRing?.get(bufferIdx);
                if (!entry) return null;
                const lv: LogLevel = entry.level ?? 'INFO';
                const isHighlighted =
                  highlightSeq !== null &&
                  highlightSeq !== undefined &&
                  entry.seq === highlightSeq &&
                  (highlightAttempt === null ||
                    highlightAttempt === undefined ||
                    (entry.attempt ?? 1) === highlightAttempt);
                return (
                  <div
                    key={`${entry.attempt ?? 1}:${entry.seq ?? vRow.index}`}
                    ref={wrapLines ? virtualizer.measureElement : undefined}
                    data-index={vRow.index}
                    data-testid="log-virtual-row"
                    data-highlighted={isHighlighted ? 'true' : undefined}
                    style={{
                      position: 'absolute',
                      top: 0,
                      left: 0,
                      width: wrapLines ? '100%' : 'max-content',
                      minWidth: '100%',
                      ...(wrapLines ? {} : { height: `${ROW_HEIGHT}px` }),
                      transform: `translateY(${vRow.start}px)`,
                    }}
                    className={cn(
                      'flex gap-2.5 px-3.5 hover:bg-white/[0.04]',
                      wrapLines
                        ? 'min-h-6 items-start py-0.5'
                        : 'items-center whitespace-pre',
                      LEVEL_ROW_TINT[lv],
                      isHighlighted && 'bg-amber-400/20 ring-1 ring-inset ring-amber-400/60',
                    )}
                  >
                    <span className="w-8 shrink-0 text-right text-[11px] text-slate-400 select-none">
                      #{entry.attempt ?? 1}
                    </span>
                    <span className="w-12 shrink-0 text-right text-[11px] text-slate-400 select-none">
                      {entry.seq ?? vRow.index + 1}
                    </span>
                    <span className="w-24 shrink-0 text-[11px] text-slate-300">
                      {formatLogTime(entry.ts)}
                    </span>
                    <span
                      className={cn(
                        'mt-1 inline-flex w-14 shrink-0 justify-center rounded border px-1 text-[10px] font-semibold leading-4',
                        !wrapLines && 'mt-0',
                        LEVEL_BADGE_CLASSES[lv],
                      )}
                    >
                      {lv}
                    </span>
                    <span
                      className={cn(
                        'text-slate-100',
                        wrapLines
                          ? 'min-w-0 flex-1 whitespace-pre-wrap break-all'
                          : 'whitespace-pre pr-4',
                      )}
                    >
                      {entry.message ?? ''}
                    </span>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
