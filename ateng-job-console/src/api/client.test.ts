/**
 * resolveBootstrapUrl 路径推导单元测试（覆盖非根 context-path 与自定义 basePath）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  adminApi,
  configureRequestHeaders,
  createAuthHeaders,
  getMemoryTokenExpiresAt,
  resetRequestHeaders,
  resolveApiUrl,
  resolveBootstrapUrl,
  setAuthRefreshHandler,
  setMemoryAccessToken,
  setRuntimeApiPrefix,
  setTenantOverride,
} from './client';

afterEach(() => {
  setMemoryAccessToken(null);
  setTenantOverride(null);
  resetRequestHeaders();
  setAuthRefreshHandler(null);
  setRuntimeApiPrefix(null);
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe('resolveBootstrapUrl & 同源安全校验', () => {
  it('正确适配根路径、自定义 basePath、index.html 与非根 context-path', () => {
    expect(resolveBootstrapUrl('/')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/ateng-job/')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/ateng-job/index.html')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/biz-app/ops-job/')).toBe('/biz-app/ops-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/biz-app/ops-job/index.html')).toBe('/biz-app/ops-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/gw/biz-app/ateng-job')).toBe('/gw/biz-app/ateng-job/api/v1/bootstrap');
  });

  it('拒绝外部绝对 URL、协议相对路径与篡改的 apiPrefix，防止鉴权头泄漏', () => {
    setRuntimeApiPrefix('//evil.example.com/api');
    expect(resolveApiUrl('/definitions')).toContain('/ateng-job/api/v1/definitions');

    setRuntimeApiPrefix('/biz-app/ops-job/api/v1');
    expect(resolveApiUrl('/definitions')).toBe('/biz-app/ops-job/api/v1/definitions');
    expect(() => resolveApiUrl('HTTPS://evil.example.com/steal')).toThrow();
    expect(() => resolveApiUrl('//evil.example.com/steal')).toThrow();
    expect(() => resolveApiUrl('\\\\evil.example.com\\steal')).toThrow();
    setRuntimeApiPrefix(null);
  });

  it('401 并发请求单飞静默续期并无感重放，且 Token 绝不写入 Web Storage', async () => {
    setMemoryAccessToken('expired-tok', 1700000000000);
    expect(getMemoryTokenExpiresAt()).toBe(1700000000000);

    const refreshSpy = vi.fn(async () => {
      await new Promise((r) => setTimeout(r, 10));
      return 'fresh-tok';
    });
    setAuthRefreshHandler(refreshSpy);

    const seenAuthHeaders: Array<string | null> = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
      const auth = new Headers(init?.headers).get('Authorization');
      seenAuthHeaders.push(auth);
      if (auth === 'Bearer expired-tok') {
        return new Response(JSON.stringify({ code: 'UNAUTHORIZED', detail: 'token expired' }), {
          status: 401,
          headers: { 'content-type': 'application/problem+json' },
        });
      }
      return new Response(JSON.stringify({ page: 1, size: 20, total: 0, items: [] }), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      });
    });

    await Promise.all([adminApi.listDefinitions({}), adminApi.listDefinitions({})]);
    expect(refreshSpy).toHaveBeenCalledTimes(1);
    expect(seenAuthHeaders.filter((h) => h === 'Bearer fresh-tok')).toHaveLength(2);
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it('fetchBootstrap 遇 401 触发静默续期重放；续期失败则抛出 401 避免死循环', async () => {
    setMemoryAccessToken('expired-tok');
    const refreshSpy = vi.fn<() => Promise<string | null>>().mockResolvedValueOnce('fresh-boot');
    setAuthRefreshHandler(refreshSpy);

    let calls = 0;
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
      calls++;
      const auth = new Headers(init?.headers).get('Authorization');
      if (auth === 'Bearer fresh-boot') {
        return new Response(JSON.stringify({ apiPrefix: '/ateng-job/api/v1' }), {
          status: 200,
          headers: { 'content-type': 'application/json' },
        });
      }
      return new Response(JSON.stringify({ code: 'UNAUTHORIZED', detail: 'expired' }), {
        status: 401,
        headers: { 'content-type': 'application/problem+json' },
      });
    });

    const data = await adminApi.fetchBootstrap(true);
    expect(data.apiPrefix).toBe('/ateng-job/api/v1');
    expect(calls).toBe(2);

    setMemoryAccessToken('expired-tok');
    refreshSpy.mockResolvedValueOnce(null);
    await expect(adminApi.listDefinitions({})).rejects.toMatchObject({ status: 401 });
  });

  it('正确拼装 M2 排除日历、修订回滚与广播子执行查询请求', async () => {
    const seen: Array<{ url: string; method: string; body?: string }> = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      seen.push({
        url: String(input),
        method: init?.method ?? 'GET',
        body: typeof init?.body === 'string' ? init.body : undefined,
      });
      if ((init?.method ?? 'GET') === 'DELETE') {
        return new Response(null, { status: 204 });
      }
      return new Response(JSON.stringify({}), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      });
    });

    await adminApi.listCalendars({ includeGlobal: true, keyword: 'cn', page: 2, size: 10 });
    await adminApi.createCalendar({ calendarKey: 'cn-2026', zoneId: 'Asia/Shanghai', rules: {} });
    await adminApi.updateCalendar('cn-2026', { version: 0, zoneId: 'Asia/Shanghai', rules: {} });
    await adminApi.importCalendars({ calendars: [{ calendarKey: 'cn-2026', zoneId: 'Asia/Shanghai', rules: {} }], overwrite: true });
    await adminApi.exportCalendars({ includeGlobal: true, keys: ['cn-2026', 'us-2026'] });
    await adminApi.deleteCalendar('cn-2026', 'global');
    await adminApi.listDefinitionRevisions('order-dispatch', { action: 'UPDATE', page: 1, size: 15 });
    await adminApi.getDefinitionRevision('order-dispatch', 2);
    await adminApi.rollbackDefinition('order-dispatch', 2, { version: 3, reason: '恢复正常 Cron' });
    await adminApi.listExecutionChildren('exec-parent-1');

    expect(seen).toEqual([
      { url: '/ateng-job/api/v1/calendars?includeGlobal=true&keyword=cn&page=2&size=10', method: 'GET', body: undefined },
      {
        url: '/ateng-job/api/v1/calendars',
        method: 'POST',
        body: JSON.stringify({ calendarKey: 'cn-2026', zoneId: 'Asia/Shanghai', rules: {} }),
      },
      {
        url: '/ateng-job/api/v1/calendars/cn-2026',
        method: 'PUT',
        body: JSON.stringify({ version: 0, zoneId: 'Asia/Shanghai', rules: {} }),
      },
      {
        url: '/ateng-job/api/v1/calendars/import',
        method: 'POST',
        body: JSON.stringify({ calendars: [{ calendarKey: 'cn-2026', zoneId: 'Asia/Shanghai', rules: {} }], overwrite: true }),
      },
      { url: '/ateng-job/api/v1/calendars/export?includeGlobal=true&keys=cn-2026%2Cus-2026', method: 'GET', body: undefined },
      { url: '/ateng-job/api/v1/calendars/cn-2026?scope=global', method: 'DELETE', body: undefined },
      { url: '/ateng-job/api/v1/definitions/order-dispatch/revisions?action=UPDATE&page=1&size=15', method: 'GET', body: undefined },
      { url: '/ateng-job/api/v1/definitions/order-dispatch/revisions/2', method: 'GET', body: undefined },
      {
        url: '/ateng-job/api/v1/definitions/order-dispatch/revisions/2/rollback',
        method: 'POST',
        body: JSON.stringify({ version: 3, reason: '恢复正常 Cron' }),
      },
      { url: '/ateng-job/api/v1/executions/exec-parent-1/children', method: 'GET', body: undefined },
    ]);
  });

  it('正确拼装 M3 动态切片分页、续跑失败分片与全文日志检索请求，并归一化 501 错误', async () => {
    const seen: Array<{ url: string; method: string; body?: string }> = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input);
      seen.push({
        url,
        method: init?.method ?? 'GET',
        body: typeof init?.body === 'string' ? init.body : undefined,
      });
      if (url.includes('trigger501')) {
        return new Response(
          JSON.stringify({
            status: 501,
            code: 'LOG_SEARCH_UNAVAILABLE',
            detail: '当前未装配支持全文检索的 SearchableJobLogStore 插件',
          }),
          {
            status: 501,
            headers: { 'content-type': 'application/problem+json' },
          },
        );
      }
      return new Response(JSON.stringify({ page: 1, size: 20, total: 0, items: [] }), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      });
    });

    await adminApi.listExecutionShards('shard-parent-1', { status: 'FAILED', page: 2, size: 10 });
    await adminApi.resumeFailedShards('shard-parent-1', { bizKey: 'resume-001', delayMs: 500 });
    await adminApi.searchLogs({
      keyword: 'ORDER_ERR',
      definitionKey: 'order-reconcile',
      workerGroup: 'billing',
      level: 'ERROR',
      from: 1700000000000,
      to: 1700003600000,
      page: 2,
      size: 25,
    });

    expect(seen).toEqual([
      {
        url: '/ateng-job/api/v1/executions/shard-parent-1/shards?status=FAILED&page=2&size=10',
        method: 'GET',
        body: undefined,
      },
      {
        url: '/ateng-job/api/v1/executions/shard-parent-1/resume-failed-shards',
        method: 'POST',
        body: JSON.stringify({ bizKey: 'resume-001', delayMs: 500 }),
      },
      {
        url: '/ateng-job/api/v1/logs/search?keyword=ORDER_ERR&definitionKey=order-reconcile&workerGroup=billing&level=ERROR&from=1700000000000&to=1700003600000&page=2&size=25',
        method: 'GET',
        body: undefined,
      },
    ]);

    await expect(adminApi.searchLogs({ keyword: 'trigger501' })).rejects.toMatchObject({
      status: 501,
      code: 'LOG_SEARCH_UNAVAILABLE',
    });
  });

  it('正确拼装 M3 工作流定义 CRUD、校验、修订回滚、触发运行与断点续跑请求', async () => {
    const seen: Array<{ url: string; method: string; body?: string }> = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      seen.push({
        url: String(input),
        method: init?.method ?? 'GET',
        body: typeof init?.body === 'string' ? init.body : undefined,
      });
      if ((init?.method ?? 'GET') === 'DELETE') {
        return new Response(null, { status: 204 });
      }
      return new Response(JSON.stringify({}), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      });
    });

    await adminApi.listWorkflows({ keyword: 'order', triggerType: 'MANUAL', enabled: true, page: 1, size: 10 });
    await adminApi.validateWorkflowDag({ dag: { nodes: [], edges: [] } });
    await adminApi.createWorkflow({ workflowKey: 'wf-1', dag: { nodes: [], edges: [] } });
    await adminApi.updateWorkflow('wf-1', { version: 0, displayName: '更新后', dag: { nodes: [], edges: [] } });
    await adminApi.enableWorkflow('wf-1', { reason: '上线' });
    await adminApi.disableWorkflow('wf-1', { reason: '维护' });
    await adminApi.listWorkflowRevisions('wf-1', { action: 'UPDATE', page: 1, size: 10 });
    await adminApi.getWorkflowRevision('wf-1', 2);
    await adminApi.rollbackWorkflow('wf-1', 1, { version: 2, reason: '回滚演练' });
    await adminApi.triggerWorkflow('wf-1', { input: { amount: 100 }, bizKey: 'wf-biz-1' });
    await adminApi.listWorkflowRuns({ workflowKey: 'wf-1', status: 'FAILED', page: 1, size: 20 });
    await adminApi.getWorkflowRunDetail('run-1');
    await adminApi.cancelWorkflowRun('run-1');
    await adminApi.resumeWorkflowRun('run-1', { fromNodeIds: ['step2'], input: { retry: true }, overrideInput: true });
    await adminApi.deleteWorkflow('wf-1');

    expect(seen.map((s) => `${s.method} ${s.url}`)).toEqual([
      'GET /ateng-job/api/v1/workflows?keyword=order&triggerType=MANUAL&enabled=true&page=1&size=10',
      'POST /ateng-job/api/v1/workflows/validate',
      'POST /ateng-job/api/v1/workflows',
      'PUT /ateng-job/api/v1/workflows/wf-1',
      'POST /ateng-job/api/v1/workflows/wf-1/enable',
      'POST /ateng-job/api/v1/workflows/wf-1/disable',
      'GET /ateng-job/api/v1/workflows/wf-1/revisions?action=UPDATE&page=1&size=10',
      'GET /ateng-job/api/v1/workflows/wf-1/revisions/2',
      'POST /ateng-job/api/v1/workflows/wf-1/revisions/1/rollback',
      'POST /ateng-job/api/v1/workflows/wf-1/trigger',
      'GET /ateng-job/api/v1/workflow-runs?workflowKey=wf-1&status=FAILED&page=1&size=20',
      'GET /ateng-job/api/v1/workflow-runs/run-1',
      'POST /ateng-job/api/v1/workflow-runs/run-1/cancel',
      'POST /ateng-job/api/v1/workflow-runs/run-1/resume',
      'DELETE /ateng-job/api/v1/workflows/wf-1',
    ]);
  });

  it('支持自定义认证头、裸令牌前缀与租户头，且非法或同名冲突时防御性回落默认值', () => {
    setMemoryAccessToken('sa-token-123');
    setTenantOverride('global');

    // 1. 缺省保持 Authorization: Bearer 与 X-Tenant-Id
    const defaults = createAuthHeaders();
    expect(defaults.get('Authorization')).toBe('Bearer sa-token-123');
    expect(defaults.get('X-Tenant-Id')).toBe('global');

    // 2. Sa-Token 裸令牌 + 自定义租户头：不再发送默认 Authorization / X-Tenant-Id
    configureRequestHeaders({
      authHeaderName: 'satoken-admin',
      authHeaderPrefix: '',
      tenantHeaderName: 'X-Ateng-Job-Tenant',
    });
    const custom = createAuthHeaders();
    expect(custom.get('satoken-admin')).toBe('sa-token-123');
    expect(custom.get('X-Ateng-Job-Tenant')).toBe('global');
    expect(custom.get('Authorization')).toBeNull();
    expect(custom.get('X-Tenant-Id')).toBeNull();

    // 3. 非空前缀保留尾随空格
    configureRequestHeaders({
      authHeaderName: 'X-Auth-Token',
      authHeaderPrefix: 'Token ',
      tenantHeaderName: 'X-Ateng-Job-Tenant',
    });
    expect(createAuthHeaders().get('X-Auth-Token')).toBe('Token sa-token-123');

    // 4. 非法头与同名冲突自动防御性回落，避免互相覆盖
    configureRequestHeaders({
      authHeaderName: 'X-Forwarded-User',
      authHeaderPrefix: 'Bad\nPrefix',
      tenantHeaderName: 'Authorization',
      fallbackTenantHeaderName: 'X-Ateng-Job-Tenant',
    });
    const fallback = createAuthHeaders();
    expect(fallback.get('Authorization')).toBe('Bearer sa-token-123');
    expect(fallback.get('X-Ateng-Job-Tenant')).toBe('global');
  });
});
