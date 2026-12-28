/**
 * 原生 fetch() SSE 实时执行日志流客户端与有界环形缓冲区。
 *
 * <p>主流程：</p>
 * <ol>
 *   <li>LogRingBuffer 以 O(1) 摊还成本维持最多 50,000 行热日志，超限覆盖最旧条目并精确记录丢弃行数；</li>
 *   <li>SseFrameParser 基于 TextDecoder({ stream: true }) 增量解析跨 chunk 与多字节 UTF-8 帧，
 *       仅在 event: log 时推进 Last-Event-ID 断点，heartbeat 与 end 绝不覆盖游标；</li>
 *   <li>streamExecutionLogs 透传 Authorization、X-Tenant-Id 与 Last-Event-ID，
 *       遇 4xx 立即报错不重试，遇网络断流或 5xx 按指数退避携断点自动重连，收到 end 优雅收口。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import {
  createAuthHeaders,
  parseErrorResponse,
  refreshAccessTokenSingleFlight,
  resolveApiUrl,
} from './client';
import type {
  ExecutionLogEndEvent,
  ExecutionLogHeartbeatEvent,
  ExecutionLogItemResponse,
} from './types';

export const DEFAULT_LOG_RING_CAPACITY = 50_000;

// ===== 有界环形缓冲 =====

/**
 * 固定容量环形缓冲区：防 50,000+ 行高频日志流打爆浏览器堆内存。
 */
export class LogRingBuffer<T> {
  readonly capacity: number;
  private readonly buffer: Array<T | undefined>;
  private head = 0;
  private count = 0;
  private dropped = 0;
  private received = 0;

  constructor(capacity = DEFAULT_LOG_RING_CAPACITY) {
    if (!Number.isInteger(capacity) || capacity <= 0) {
      throw new Error('LogRingBuffer capacity 必须为正整数');
    }
    this.capacity = capacity;
    this.buffer = new Array<T | undefined>(capacity);
  }

  push(item: T): void {
    this.received++;
    if (this.count < this.capacity) {
      const idx = (this.head + this.count) % this.capacity;
      this.buffer[idx] = item;
      this.count++;
      return;
    }
    // 满容覆盖最旧槽位并推进头指针
    this.buffer[this.head] = item;
    this.head = (this.head + 1) % this.capacity;
    this.dropped++;
  }

  pushMany(items: readonly T[]): void {
    for (let i = 0; i < items.length; i++) {
      this.push(items[i]);
    }
  }

  get length(): number {
    return this.count;
  }

  get droppedCount(): number {
    return this.dropped;
  }

  get totalReceived(): number {
    return this.received;
  }

  get(index: number): T | undefined {
    if (index < 0 || index >= this.count) {
      return undefined;
    }
    return this.buffer[(this.head + index) % this.capacity];
  }

  clear(): void {
    this.buffer.fill(undefined);
    this.head = 0;
    this.count = 0;
    this.dropped = 0;
    this.received = 0;
  }

  toArray(): T[] {
    const out = new Array<T>(this.count);
    for (let i = 0; i < this.count; i++) {
      out[i] = this.buffer[(this.head + i) % this.capacity] as T;
    }
    return out;
  }
}

// ===== WHATWG SSE 增量帧解析器 =====

export interface ParsedSseEvent {
  id?: string;
  event: string;
  data: string;
}

/**
 * 增量式 SSE 帧解析器，兼容 CRLF / LF / CR 换行与跨 chunk 多字节 UTF-8 解码。
 */
export class SseFrameParser {
  private readonly decoder = new TextDecoder('utf-8');
  private lineBuffer = '';
  private currentId: string | undefined;
  private currentEvent = 'message';
  private dataLines: string[] = [];

  pushChunk(chunk: Uint8Array, onEvent: (ev: ParsedSseEvent) => void): void {
    const decoded = this.decoder.decode(chunk, { stream: true });
    this.consumeText(decoded, onEvent);
  }

  finish(onEvent: (ev: ParsedSseEvent) => void): void {
    const tail = this.decoder.decode();
    if (tail.length > 0) {
      this.consumeText(tail, onEvent);
    }
    if (this.lineBuffer.length > 0) {
      this.processLine(this.lineBuffer.replace(/\r$/, ''), onEvent);
      this.lineBuffer = '';
    }
    // 严格遵守 WHATWG SSE：流在未收到空行分隔符的情况下意外 EOF，不 flush 截断半帧
    this.currentId = undefined;
    this.currentEvent = 'message';
    this.dataLines = [];
  }

  private consumeText(text: string, onEvent: (ev: ParsedSseEvent) => void): void {
    if (text.length === 0) {
      return;
    }
    // 归一化 CRLF / CR 为 LF，避免末尾悬停 \r 跨 chunk 拆分误判为空行
    const combined = this.lineBuffer + text;
    let start = 0;
    const len = combined.length;

    for (let i = 0; i < len; i++) {
      const ch = combined.charCodeAt(i);
      if (ch === 13 /* \r */) {
        if (i + 1 === len) {
          // 末尾 \r 留待下一块确认是否紧随 \n
          this.lineBuffer = combined.slice(start);
          return;
        }
        const line = combined.slice(start, i);
        this.processLine(line, onEvent);
        if (combined.charCodeAt(i + 1) === 10 /* \n */) {
          i++;
        }
        start = i + 1;
      } else if (ch === 10 /* \n */) {
        const line = combined.slice(start, i);
        this.processLine(line, onEvent);
        start = i + 1;
      }
    }
    this.lineBuffer = combined.slice(start);
  }

  private processLine(line: string, onEvent: (ev: ParsedSseEvent) => void): void {
    if (line.length === 0) {
      this.flushEvent(onEvent);
      return;
    }
    if (line.startsWith(':')) {
      return;
    }
    const colonIdx = line.indexOf(':');
    const field = colonIdx >= 0 ? line.slice(0, colonIdx) : line;
    let value = colonIdx >= 0 ? line.slice(colonIdx + 1) : '';
    if (value.startsWith(' ')) {
      value = value.slice(1);
    }

    switch (field) {
      case 'id':
        // 按 WHATWG SSE 规范忽略包含 NUL 字符的 id 字段
        if (!value.includes('\0')) {
          this.currentId = value;
        }
        break;
      case 'event':
        this.currentEvent = value || 'message';
        break;
      case 'data':
        this.dataLines.push(value);
        break;
      default:
        break;
    }
  }

  private flushEvent(onEvent: (ev: ParsedSseEvent) => void): void {
    if (this.dataLines.length === 0) {
      this.currentId = undefined;
      this.currentEvent = 'message';
      return;
    }
    const ev: ParsedSseEvent = {
      id: this.currentId,
      event: this.currentEvent,
      data: this.dataLines.join('\n'),
    };
    this.currentId = undefined;
    this.currentEvent = 'message';
    this.dataLines = [];
    onEvent(ev);
  }
}

// ===== 原生 fetch SSE 连接与断点重连器 =====

export type LogStreamStatus = 'connecting' | 'streaming' | 'reconnecting' | 'ended' | 'error' | 'closed';

export interface LogStreamOptions {
  executionId: string;
  initialLastEventId?: string;
  signal: AbortSignal;
  onStatusChange?: (status: LogStreamStatus, detail?: string) => void;
  onLog?: (entry: ExecutionLogItemResponse, eventId: string | undefined) => void;
  onHeartbeat?: (event: ExecutionLogHeartbeatEvent) => void;
  onEnd?: (event: ExecutionLogEndEvent) => void;
  onError?: (error: Error) => void;
  /** 可选注入，仅用于确定性单元测试。 */
  fetchImpl?: typeof fetch;
  /** 可选退避毫秒计算器，默认 500ms 指数退避封顶 5000ms。 */
  retryDelayMs?: (attempt: number) => number;
  /** 可选最大连续重连次数，默认 8 次（收到有效日志帧后清零）。 */
  maxReconnectAttempts?: number;
}

function defaultRetryDelayMs(attempt: number): number {
  return Math.min(5_000, 500 * Math.pow(2, Math.max(0, attempt - 1)));
}

function sleepAbortable(ms: number, signal: AbortSignal): Promise<boolean> {
  if (signal.aborted) {
    return Promise.resolve(false);
  }
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve(true);
    }, ms);
    const onAbort = () => {
      clearTimeout(timer);
      resolve(false);
    };
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

function isNonRetryableHttpStatus(status: number): boolean {
  return (status >= 400 && status < 500 && status !== 429) || status === 501;
}

/**
 * 订阅执行日志原生 SSE 流，自动携带 Authorization、X-Tenant-Id 与 Last-Event-ID 断点。
 */
export async function streamExecutionLogs(options: LogStreamOptions): Promise<void> {
  const fetchFn = options.fetchImpl ?? fetch;
  const getRetryDelay = options.retryDelayMs ?? defaultRetryDelayMs;
  const maxRetries = options.maxReconnectAttempts ?? 8;
  const url = resolveApiUrl(`/executions/${encodeURIComponent(options.executionId)}/logs/stream`);

  let lastEventId = options.initialLastEventId;
  let consecutiveFailures = 0;
  let authRefreshAttempted = false;

  while (!options.signal.aborted) {
    if (consecutiveFailures === 0) {
      options.onStatusChange?.('connecting');
    }

    let receivedEnd = false;
    try {
      const headers = createAuthHeaders({
        accept: 'text/event-stream',
        extra: lastEventId ? { 'Last-Event-ID': lastEventId } : undefined,
      });

      const response = await fetchFn(url, {
        method: 'GET',
        headers,
        credentials: 'same-origin',
        cache: 'no-store',
        signal: options.signal,
      });

      if (!response.ok) {
        if (response.status === 401 && !authRefreshAttempted) {
          authRefreshAttempted = true;
          const refreshed = await refreshAccessTokenSingleFlight('unauthorized');
          if (refreshed && !options.signal.aborted) {
            continue;
          }
        }
        const apiErr = await parseErrorResponse(response);
        if (isNonRetryableHttpStatus(response.status)) {
          options.onStatusChange?.('error', apiErr.message);
          options.onError?.(apiErr);
          return;
        }
        throw apiErr;
      }
      authRefreshAttempted = false;

      if (!response.body) {
        throw new Error('SSE 响应体为空，无法读取实时日志流');
      }
      const contentType = response.headers.get('content-type') ?? '';
      if (contentType && !contentType.toLowerCase().includes('text/event-stream')) {
        throw new Error(`预期 text/event-stream 响应，实际收到: ${contentType}`);
      }

      options.onStatusChange?.('streaming');
      const parser = new SseFrameParser();
      const reader = response.body.getReader();

      const handleParsedEvent = (ev: ParsedSseEvent) => {
        if (ev.event === 'log') {
          try {
            const entry = JSON.parse(ev.data) as ExecutionLogItemResponse;
            // 仅在收到并成功解析有效 event: log 后清零失败计数并推进断点游标
            consecutiveFailures = 0;
            if (ev.id && ev.id.length > 0) {
              lastEventId = ev.id;
            } else if (entry.attempt !== undefined && entry.seq !== undefined) {
              lastEventId = `${entry.attempt}:${entry.seq}`;
            }
            options.onLog?.(entry, lastEventId);
          } catch {
            // 忽略单条损坏帧，不重置失败重连计数
          }
          return;
        }
        if (ev.event === 'heartbeat') {
          // 心跳仅更新保活时间，不重置 consecutiveFailures，防止仅吐心跳即断流引发无限重连
          try {
            const hb = JSON.parse(ev.data) as ExecutionLogHeartbeatEvent;
            options.onHeartbeat?.(hb);
          } catch {
            options.onHeartbeat?.({ ts: Date.now() });
          }
          return;
        }
        if (ev.event === 'end') {
          receivedEnd = true;
          let endPayload: ExecutionLogEndEvent = { executionId: options.executionId };
          try {
            endPayload = JSON.parse(ev.data) as ExecutionLogEndEvent;
          } catch {
            // 使用默认收口载荷
          }
          options.onStatusChange?.('ended');
          options.onEnd?.(endPayload);
        }
      };

      try {
        while (!options.signal.aborted && !receivedEnd) {
          const { done, value } = await reader.read();
          if (done) {
            break;
          }
          if (value && value.byteLength > 0) {
            parser.pushChunk(value, handleParsedEvent);
          }
        }
        if (!receivedEnd && !options.signal.aborted) {
          parser.finish(handleParsedEvent);
        }
      } finally {
        if (!receivedEnd) {
          await reader.cancel().catch(() => {});
        }
        reader.releaseLock();
      }

      if (receivedEnd) {
        return;
      }
      if (options.signal.aborted) {
        options.onStatusChange?.('closed');
        return;
      }
      // 服务端在未发送 event: end 的情况下提前结束连接，按断点自动重连
      consecutiveFailures++;
    } catch (err) {
      if (options.signal.aborted || (err instanceof DOMException && err.name === 'AbortError')) {
        options.onStatusChange?.('closed');
        return;
      }
      consecutiveFailures++;
      if (consecutiveFailures > maxRetries) {
        const finalErr = err instanceof Error ? err : new Error(String(err));
        options.onStatusChange?.('error', finalErr.message);
        options.onError?.(finalErr);
        return;
      }
    }

    if (consecutiveFailures > maxRetries) {
      const err = new Error('实时日志流连接中断，已达最大重连次数');
      options.onStatusChange?.('error', err.message);
      options.onError?.(err);
      return;
    }

    const delayMs = getRetryDelay(consecutiveFailures);
    options.onStatusChange?.('reconnecting', `连接断开，${delayMs}ms 后携断点重连（第 ${consecutiveFailures} 次）`);
    const continued = await sleepAbortable(delayMs, options.signal);
    if (!continued) {
      options.onStatusChange?.('closed');
      return;
    }
  }

  options.onStatusChange?.('closed');
}
