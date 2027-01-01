/**
 * 原生 fetch() SSE 流客户端、增量帧解析器与有界环形缓冲区单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  configureRequestHeaders,
  resetRequestHeaders,
  setAuthRefreshHandler,
  setMemoryAccessToken,
  setRuntimeApiPrefix,
  setTenantOverride,
} from './client';
import {
  LogRingBuffer,
  SseFrameParser,
  streamExecutionLogs,
  type LogStreamStatus,
} from './logStream';
import type { ExecutionLogItemResponse } from './types';

function makeStream(chunks: Uint8Array[]): ReadableStream<Uint8Array> {
  return new ReadableStream({
    start(controller) {
      for (const c of chunks) {
        controller.enqueue(c);
      }
      controller.close();
    },
  });
}

const enc = new TextEncoder();

afterEach(() => {
  resetRequestHeaders();
  setMemoryAccessToken(null);
  setAuthRefreshHandler(null);
  setTenantOverride(null);
  setRuntimeApiPrefix(null);
});

describe('LogRingBuffer', () => {
  it('满容时覆盖最旧条目并精确统计丢弃数与总接收数', () => {
    const ring = new LogRingBuffer<number>(3);
    ring.pushMany([1, 2, 3, 4, 5]);
    expect(ring.length).toBe(3);
    expect(ring.totalReceived).toBe(5);
    expect(ring.droppedCount).toBe(2);
    expect(ring.get(0)).toBe(3);
    expect(ring.get(2)).toBe(5);
    expect(ring.toArray()).toEqual([3, 4, 5]);
    ring.clear();
    expect(ring.length).toBe(0);
    expect(ring.droppedCount).toBe(0);
  });
});

describe('SseFrameParser', () => {
  it('正确重组跨 chunk 多字节 UTF-8、CRLF、多行 data 帧并处理悬停 CR 与截断尾帧', () => {
    const parser = new SseFrameParser();
    const raw = enc.encode(
      'id: 1:1\r\nevent: log\r\ndata: {"attempt":1,"seq":1,\r\ndata: "level":"INFO","message":"中文日志"}\r\n\r\n' +
        ': keep-alive comment\n' +
        'id: bad\0id\nevent: heartbeat\ndata: {"ts":170000}\n\n' +
        'event: log\ndata: {"truncated":true',
    );
    // 定位到 UTF-8 “中”(0xE4 0xB8 0xAD) 字节内部切分，以及第一个 CRLF 中间切分
    const firstCr = raw.indexOf(0x0d) + 1;
    const chineseStart = raw.indexOf(0xe4) + 1;
    const events: Array<{ id?: string; event: string; data: string }> = [];
    parser.pushChunk(raw.slice(0, firstCr), (e) => events.push(e));
    parser.pushChunk(raw.slice(firstCr, chineseStart), (e) => events.push(e));
    parser.pushChunk(raw.slice(chineseStart), (e) => events.push(e));
    parser.finish((e) => events.push(e));

    expect(events).toHaveLength(2);
    expect(events[0].id).toBe('1:1');
    expect(events[0].event).toBe('log');
    expect(JSON.parse(events[0].data).message).toBe('中文日志');
    // 含 NUL 字符的 id 应被忽略，截断尾帧不 flush
    expect(events[1].id).toBeUndefined();
    expect(events[1].event).toBe('heartbeat');
  });
});

describe('streamExecutionLogs', () => {
  it('透传鉴权与租户头、断流后携最新 Last-Event-ID 自动重连且 heartbeat 不覆写断点', async () => {
    setRuntimeApiPrefix('/biz-app/ops-job/api/v1');
    setMemoryAccessToken('YOUR_TEST_TOKEN');
    setTenantOverride('tenant-alpha');

    const capturedHeaders: Headers[] = [];
    const fetchMock = vi.fn<typeof fetch>(async (_input, init) => {
      capturedHeaders.push(new Headers(init?.headers));
      if (capturedHeaders.length === 1) {
        // 首次连接下发第 1 条日志 + 心跳后意外 EOF（未发 event: end）
        return new Response(
          makeStream([
            enc.encode(
              'id: 1:1\nevent: log\ndata: {"attempt":1,"seq":1,"ts":100,"level":"INFO","message":"line-1"}\n\n' +
                'event: heartbeat\ndata: {"ts":200}\n\n',
            ),
          ]),
          { status: 200, headers: { 'content-type': 'text/event-stream;charset=UTF-8' } },
        );
      }
      // 二次重连补发第 2 条日志并发送 end 终态收口
      return new Response(
        makeStream([
          enc.encode(
            'id: 1:2\nevent: log\ndata: {"attempt":1,"seq":2,"ts":300,"level":"WARN","message":"line-2"}\n\n' +
              'event: end\ndata: {"executionId":"exec-1","status":"SUCCEEDED","lastAttempt":1,"lastSeq":2}\n\n',
          ),
        ]),
        { status: 200, headers: { 'content-type': 'text/event-stream;charset=UTF-8' } },
      );
    });

    const receivedLogs: ExecutionLogItemResponse[] = [];
    const heartbeats: number[] = [];
    const statuses: LogStreamStatus[] = [];
    let endStatus: string | undefined;

    const ac = new AbortController();
    await streamExecutionLogs({
      executionId: 'exec-1',
      signal: ac.signal,
      fetchImpl: fetchMock,
      retryDelayMs: () => 1,
      onStatusChange: (s) => statuses.push(s),
      onLog: (entry) => receivedLogs.push(entry),
      onHeartbeat: (hb) => {
        if (hb.ts !== undefined) heartbeats.push(hb.ts);
      },
      onEnd: (end) => {
        endStatus = end.status;
      },
    });

    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(capturedHeaders[0].get('Authorization')).toBe('Bearer YOUR_TEST_TOKEN');
    expect(capturedHeaders[0].get('X-Tenant-Id')).toBe('tenant-alpha');
    expect(capturedHeaders[0].get('Accept')).toBe('text/event-stream');
    expect(capturedHeaders[0].get('Last-Event-ID')).toBeNull();
    // 第二次重连必须携带 1:1（未被 heartbeat 覆盖）
    expect(capturedHeaders[1].get('Last-Event-ID')).toBe('1:1');

    expect(receivedLogs.map((l) => l.message)).toEqual(['line-1', 'line-2']);
    expect(heartbeats).toEqual([200]);
    expect(endStatus).toBe('SUCCEEDED');
    expect(statuses).toContain('reconnecting');
    expect(statuses[statuses.length - 1]).toBe('ended');
  });

  it('遇 403 权限不足立即解析 RFC 9457 并终止，不陷入重连风暴', async () => {
    setRuntimeApiPrefix('/ateng-job/api/v1');
    const fetchMock = vi.fn<typeof fetch>(async () => {
      return new Response(
        JSON.stringify({
          code: 'PERMISSION_DENIED',
          detail: '缺少权限 ateng-job:log:read',
          requiredPermission: 'ateng-job:log:read',
        }),
        { status: 403, headers: { 'content-type': 'application/problem+json' } },
      );
    });

    const onError = vi.fn();
    await streamExecutionLogs({
      executionId: 'exec-deny',
      signal: new AbortController().signal,
      fetchImpl: fetchMock,
      retryDelayMs: () => 1,
      onError,
    });

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(onError).toHaveBeenCalledTimes(1);
    expect(onError.mock.calls[0][0].message).toContain('ateng-job:log:read');
  });

  it('AbortController 取消时立即终止重连并进入 closed 状态', async () => {
    setRuntimeApiPrefix('/ateng-job/api/v1');
    const ac = new AbortController();
    const fetchMock = vi.fn<typeof fetch>(async (_input, init) => {
      return new Promise<Response>((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          reject(new DOMException('aborted', 'AbortError'));
        });
      });
    });

    const statuses: LogStreamStatus[] = [];
    const task = streamExecutionLogs({
      executionId: 'exec-abort',
      signal: ac.signal,
      fetchImpl: fetchMock,
      onStatusChange: (s) => statuses.push(s),
    });

    ac.abort();
    await task;
    expect(statuses[statuses.length - 1]).toBe('closed');
  });

  it('仅收到 heartbeat 即断流时不重置失败计数，到达 maxReconnectAttempts 后终止', async () => {
    setRuntimeApiPrefix('/ateng-job/api/v1');
    const fetchMock = vi.fn<typeof fetch>(async () => {
      return new Response(makeStream([enc.encode('event: heartbeat\ndata: {"ts":123}\n\n')]), {
        status: 200,
        headers: { 'content-type': 'text/event-stream' },
      });
    });

    const onError = vi.fn();
    await streamExecutionLogs({
      executionId: 'exec-hb-drop',
      signal: new AbortController().signal,
      fetchImpl: fetchMock,
      retryDelayMs: () => 1,
      maxReconnectAttempts: 2,
      onError,
    });

    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(onError).toHaveBeenCalledTimes(1);
  });

  it('SSE 遇 401 自动触发单次静默续期并携新 Token 与 Last-Event-ID 断点重连', async () => {
    setRuntimeApiPrefix('/biz-app/ops-job/api/v1');
    setMemoryAccessToken('expired-sse-tok');
    const refreshSpy = vi.fn(async () => 'fresh-sse-tok');
    setAuthRefreshHandler(refreshSpy);

    const seenHeaders: Headers[] = [];
    const fetchMock = vi.fn<typeof fetch>(async (_input, init) => {
      const headers = new Headers(init?.headers);
      seenHeaders.push(headers);
      if (headers.get('Authorization') === 'Bearer expired-sse-tok') {
        return new Response(JSON.stringify({ code: 'UNAUTHORIZED', detail: 'expired' }), {
          status: 401,
          headers: { 'content-type': 'application/problem+json' },
        });
      }
      return new Response(
        makeStream([
          enc.encode(
            'id: 1:5\nevent: log\ndata: {"attempt":1,"seq":5,"ts":500,"level":"INFO","message":"after-refresh"}\n\n' +
              'event: end\ndata: {"executionId":"exec-401","status":"SUCCEEDED","lastAttempt":1,"lastSeq":5}\n\n',
          ),
        ]),
        { status: 200, headers: { 'content-type': 'text/event-stream;charset=UTF-8' } },
      );
    });

    const received: string[] = [];
    await streamExecutionLogs({
      executionId: 'exec-401',
      initialLastEventId: '1:4',
      signal: new AbortController().signal,
      fetchImpl: fetchMock,
      retryDelayMs: () => 1,
      onLog: (entry) => received.push(entry.message ?? ''),
    });

    expect(refreshSpy).toHaveBeenCalledTimes(1);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(seenHeaders[1].get('Authorization')).toBe('Bearer fresh-sse-tok');
    expect(seenHeaders[1].get('Last-Event-ID')).toBe('1:4');
    expect(received).toEqual(['after-refresh']);
  });

  it('配置自定义认证头与租户头后，SSE 实时日志流精确携带自定义头且不发送默认头', async () => {
    setRuntimeApiPrefix('/ateng-job/api/v1');
    configureRequestHeaders({
      authHeaderName: 'satoken-admin',
      authHeaderPrefix: '',
      tenantHeaderName: 'X-Ateng-Job-Tenant',
    });
    setMemoryAccessToken('sa-sse-token');
    setTenantOverride('global');

    const captured: Headers[] = [];
    const fetchMock = vi.fn<typeof fetch>(async (_input, init) => {
      captured.push(new Headers(init?.headers));
      return new Response(
        makeStream([
          enc.encode('event: end\ndata: {"executionId":"exec-custom","status":"SUCCEEDED","lastAttempt":1,"lastSeq":0}\n\n'),
        ]),
        { status: 200, headers: { 'content-type': 'text/event-stream;charset=UTF-8' } },
      );
    });

    await streamExecutionLogs({
      executionId: 'exec-custom',
      signal: new AbortController().signal,
      fetchImpl: fetchMock,
    });

    expect(captured).toHaveLength(1);
    expect(captured[0].get('satoken-admin')).toBe('sa-sse-token');
    expect(captured[0].get('X-Ateng-Job-Tenant')).toBe('global');
    expect(captured[0].get('Authorization')).toBeNull();
    expect(captured[0].get('X-Tenant-Id')).toBeNull();
  });
});
