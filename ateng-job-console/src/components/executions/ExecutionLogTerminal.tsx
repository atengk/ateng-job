/**
 * 50,000 行高频原生 SSE 虚拟滚动实时日志终端组件。
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>底层持有默认容量 50,000 行的 LogRingBuffer，防无限增长打爆浏览器堆内存；</li>
 *   <li>通过 requestAnimationFrame 微批合帧（配合 50ms 兜底定时器）合并高频 SSE 推流渲染，保持主线程流畅；</li>
 *   <li>使用 @tanstack/react-virtual 仅挂载视口可见行（24px 固定行高 + overscan=12），
 *       且不为日志行容器设置 aria-live，仅在连接状态条使用 polite 播报避免读屏风暴。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useVirtualizer } from '@tanstack/react-virtual';
import { ArrowDownToLine, Pause, Play, RefreshCw, Search, ShieldAlert, Trash2 } from 'lucide-react';
import {
  DEFAULT_LOG_RING_CAPACITY,
  LogRingBuffer,
  streamExecutionLogs,
  type LogStreamStatus,
} from '../../api/logStream';
import type { ExecutionLogItemResponse, LogLevel } from '../../api/types';
import { formatLogTime } from '../../utils/format';
import { Badge, type BadgeTone } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';

const ROW_HEIGHT = 24;
const LEVEL_OPTIONS: Array<LogLevel | 'ALL'> = ['ALL', 'INFO', 'WARN', 'ERROR', 'SYSTEM'];

const LEVEL_COLOR_CLASSES: Record<LogLevel, string> = {
  INFO: 'text-sky-700 dark:text-sky-300',
  WARN: 'text-amber-700 dark:text-amber-300',
  ERROR: 'text-rose-700 dark:text-rose-300',
  SYSTEM: 'text-purple-700 dark:text-purple-300',
};

const STATUS_META: Record<LogStreamStatus, { label: string; tone: BadgeTone }> = {
  connecting: { label: '连接中', tone: 'info' },
  streaming: { label: '实时推流', tone: 'ok' },
  reconnecting: { label: '断线重连中', tone: 'warn' },
  ended: { label: '已收口', tone: 'neutral' },
  error: { label: '连接异常', tone: 'danger' },
  closed: { label: '已断开', tone: 'neutral' },
};

export interface ExecutionLogTerminalProps {
  executionId: string;
  latestAttempt: number;
  canReadLog: boolean;
  initialAttemptFilter?: number | 'ALL';
  capacity?: number;
}

export function ExecutionLogTerminal({
  executionId,
  latestAttempt,
  canReadLog,
  initialAttemptFilter = 'ALL',
  capacity = DEFAULT_LOG_RING_CAPACITY,
}: ExecutionLogTerminalProps) {
  // 仅在首次需要且具备日志读取权限时惰性分配环形缓冲，避免每次 render 重复创建 50,000 槽位数组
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
  const [autoFollow, setAutoFollow] = useState(true);
  const [reconnectToken, setReconnectToken] = useState(0);
  const [lastEventId, setLastEventId] = useState<string | undefined>();

  useEffect(() => {
    setAttemptFilter(initialAttemptFilter);
  }, [initialAttemptFilter]);

  const scheduleFlush = useCallback(() => {
    if (!mountedRef.current || rafRef.current !== null || flushTimerRef.current !== null) {
      return;
    }
    const commit = () => {
      // 同时取消另一条调度句柄，防止 50ms 定时器先触发后残留 rAF 误取消下一轮定时器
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
    // 后台标签页或高负载下 rAF 可能节流，用 50ms 定时器兜底提交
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

  // 切换 executionId 时重置环形缓冲、游标与自动跟随状态
  useEffect(() => {
    ringRef.current?.clear();
    lastEventIdRef.current = undefined;
    setAutoFollow(true);
    setSnapshotVersion((v) => v + 1);
    setLastEventId(undefined);
    setLastHeartbeatAt(null);
    setStatusDetail(undefined);
  }, [executionId]);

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
        // 仅写入 ref，交由 rAF / 50ms 合帧统一提交 React state，避免 50,000 次重渲染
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

  // 无筛选时直接按索引读取环形缓冲，避免为 50,000 行反复分配新数组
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
  });

  useEffect(() => {
    if (autoFollow && visibleCount > 0) {
      virtualizer.scrollToIndex(visibleCount - 1, { align: 'end' });
    }
  }, [autoFollow, visibleCount, virtualizer]);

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
        className="flex flex-col items-center justify-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-10 text-center"
      >
        <ShieldAlert className="size-8 text-amber-600 dark:text-amber-300" aria-hidden="true" />
        <p className="text-sm font-medium text-[var(--text-primary)]">缺少日志读取权限</p>
        <p className="text-xs text-[var(--text-secondary)]">
          需要具备 <code className="font-mono-tabular">ateng-job:log:read</code> 权限后方可建立 SSE 日志流。
        </p>
      </div>
    );
  }

  const attemptOptions = Array.from({ length: Math.max(1, latestAttempt) }, (_, idx) => idx + 1);
  const statusMeta = STATUS_META[streamStatus];

  return (
    <div className="flex flex-col gap-2.5">
      {/* 顶部连接状态与统计工具栏 */}
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 text-xs">
        <div className="flex flex-wrap items-center gap-2">
          {/* 仅对连接状态徽标启用 polite 播报，避免 50,000 行高频计数触发读屏风暴 */}
          <span role="status" aria-live="polite">
            <Badge tone={statusMeta.tone}>{statusMeta.label}</Badge>
          </span>
          <span className="font-mono-tabular text-[var(--text-secondary)]" data-testid="log-received-count">
            已接收 {totalReceived.toLocaleString('zh-CN')} 行
          </span>
          <span className="font-mono-tabular text-[var(--text-muted)]">
            缓冲 {bufferedCount.toLocaleString('zh-CN')} / {capacity.toLocaleString('zh-CN')}
          </span>
          {lastEventId && (
            <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
              游标 {lastEventId}
            </span>
          )}
          {lastHeartbeatAt && (
            <span className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
              心跳 {formatLogTime(lastHeartbeatAt)}
            </span>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <Button
            type="button"
            size="sm"
            variant="ghost"
            onClick={() => setAutoFollow((prev) => !prev)}
            aria-pressed={autoFollow}
          >
            {autoFollow ? (
              <>
                <Pause className="size-3.5" aria-hidden="true" />
                暂停跟随
              </>
            ) : (
              <>
                <Play className="size-3.5" aria-hidden="true" />
                恢复跟随
              </>
            )}
          </Button>
          <Button type="button" size="sm" variant="ghost" onClick={scrollToTop}>
            顶部
          </Button>
          <Button type="button" size="sm" variant="ghost" onClick={scrollToBottom}>
            <ArrowDownToLine className="size-3.5" aria-hidden="true" />
            底部
          </Button>
          <Button type="button" size="sm" variant="ghost" onClick={handleReconnect}>
            <RefreshCw className="size-3.5" aria-hidden="true" />
            重拉
          </Button>
          <Button type="button" size="sm" variant="ghost" onClick={handleClear}>
            <Trash2 className="size-3.5" aria-hidden="true" />
            清屏
          </Button>
        </div>
      </div>

      {/* 筛选栏 */}
      <div className="flex flex-wrap items-center gap-2">
        <div className="flex items-center gap-1.5">
          <label htmlFor="log-attempt-filter" className="text-xs text-[var(--text-secondary)]">
            Attempt
          </label>
          <select
            id="log-attempt-filter"
            value={attemptFilter === 'ALL' ? 'ALL' : String(attemptFilter)}
            onChange={(e) => setAttemptFilter(e.target.value === 'ALL' ? 'ALL' : Number(e.target.value))}
            className="h-8 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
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
          <label htmlFor="log-level-filter" className="text-xs text-[var(--text-secondary)]">
            级别
          </label>
          <select
            id="log-level-filter"
            value={levelFilter}
            onChange={(e) => setLevelFilter(e.target.value as LogLevel | 'ALL')}
            className="h-8 rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2 text-xs font-mono-tabular text-[var(--text-primary)]"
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
            placeholder="过滤关键词..."
            className="h-8 w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-canvas)] pl-8 pr-2.5 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
          />
        </div>
      </div>

      {droppedCount > 0 && (
        <div
          role="status"
          className="rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-1.5 text-xs text-amber-700 dark:text-amber-300"
        >
          日志超出前端环形缓冲上限（{capacity.toLocaleString('zh-CN')} 行），已自动淘汰最早的{' '}
          {droppedCount.toLocaleString('zh-CN')} 行以维持内存稳定。
        </div>
      )}

      {statusDetail && streamStatus === 'error' && (
        <div
          role="alert"
          className="rounded-md border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
        >
          日志流异常：{statusDetail}
        </div>
      )}

      {/* 虚拟滚动日志视口 */}
      <div
        ref={scrollContainerRef}
        tabIndex={0}
        role="region"
        aria-label="执行实时日志终端"
        onScroll={handleManualScroll}
        data-testid="log-virtual-viewport"
        className="h-[460px] w-full overflow-auto rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] font-mono-tabular text-xs leading-6 overscroll-contain focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
      >
        {visibleCount === 0 ? (
          <div className="flex h-full items-center justify-center text-xs text-[var(--text-muted)]">
            {streamStatus === 'connecting' || streamStatus === 'streaming'
              ? '等待日志输出...'
              : '暂无匹配的日志记录'}
          </div>
        ) : (
          <div
            style={{
              height: `${virtualizer.getTotalSize()}px`,
              width: '100%',
              position: 'relative',
            }}
          >
            {virtualizer.getVirtualItems().map((vRow) => {
              const bufferIdx = filteredIndices ? filteredIndices[vRow.index] : vRow.index;
              const entry = activeRing?.get(bufferIdx);
              if (!entry) return null;
              const lv: LogLevel = entry.level ?? 'INFO';
              return (
                <div
                  key={`${entry.attempt ?? 1}:${entry.seq ?? vRow.index}`}
                  data-testid="log-virtual-row"
                  style={{
                    position: 'absolute',
                    top: 0,
                    left: 0,
                    width: '100%',
                    height: `${vRow.size}px`,
                    transform: `translateY(${vRow.start}px)`,
                  }}
                  className="flex items-center gap-2 overflow-hidden whitespace-pre px-3 hover:bg-[var(--surface-hover)]/50"
                >
                  <span className="w-10 shrink-0 text-right text-[11px] text-[var(--text-muted)]">
                    #{entry.attempt ?? 1}
                  </span>
                  <span className="w-14 shrink-0 text-right text-[11px] text-[var(--text-muted)]">
                    {entry.seq ?? vRow.index + 1}
                  </span>
                  <span className="w-24 shrink-0 text-[11px] text-[var(--text-secondary)]">
                    {formatLogTime(entry.ts)}
                  </span>
                  <span className={cn('w-14 shrink-0 text-[11px] font-semibold', LEVEL_COLOR_CLASSES[lv])}>
                    {lv}
                  </span>
                  <span className="min-w-0 flex-1 truncate text-[var(--text-primary)]">{entry.message ?? ''}</span>
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
}
