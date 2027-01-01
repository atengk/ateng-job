/**
 * 宿主侧免登 iframe 桥接 SDK（embed-sdk.js）单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { EMBED_NAMESPACE, EMBED_VERSION } from './protocol';
import { mount } from './sdk';

describe('embed/sdk 宿主桥接控制器', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
    window.history.replaceState(null, '', '/portal/?tab=jobs');
  });

  afterEach(() => {
    document.body.innerHTML = '';
    vi.restoreAllMocks();
  });

  function dispatchFromIframe(iframe: HTMLIFrameElement, origin: string, data: unknown) {
    const ev = new MessageEvent('message', {
      origin,
      data,
      source: iframe.contentWindow,
    });
    window.dispatchEvent(ev);
  }

  it('完成 READY→INIT 握手、AUTH_REFRESH_REQUEST→AUTH_TOKEN、主题/租户/路由推送与 URL ?jobPath= 同步', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    window.history.replaceState(null, '', '/portal/?tab=jobs&jobPath=%2Fexecutions');

    const tokenCalls: string[] = [];
    const onReady = vi.fn();
    const onRouteChange = vi.fn();

    const handle = mount({
      container,
      consoleUrl: 'https://jobs.example.com:443/biz-app/ops-job/',
      tenantId: 'tenant-alpha',
      theme: 'light',
      primaryColor: '#e11d48',
      density: 'compact',
      sidebar: 'hidden',
      getAccessToken: async (reason) => {
        tokenCalls.push(reason);
        return reason === 'init'
          ? { accessToken: 'tok-init', expiresAt: 1800000000000 }
          : { accessToken: 'tok-refresh', expiresAt: 1800000005000 };
      },
      onReady,
      onRouteChange,
    });

    const parsedSrc = new URL(handle.iframe.src);
    expect(parsedSrc.origin).toBe('https://jobs.example.com');
    expect(parsedSrc.searchParams.get('embed')).toBe('1');
    expect(parsedSrc.searchParams.get('theme')).toBe('light');
    expect(parsedSrc.searchParams.get('primaryColor')).toBe('#e11d48');
    expect(parsedSrc.searchParams.get('density')).toBe('compact');
    expect(parsedSrc.searchParams.get('sidebar')).toBe('hidden');
    expect(parsedSrc.searchParams.get('parentOrigin')).toBe(window.location.origin);
    expect(parsedSrc.hash).toBe('#/executions');

    const postSpy = vi.spyOn(handle.iframe.contentWindow!, 'postMessage').mockImplementation(() => {});

    // 1. 错源与 "null" 起源消息以及非目标 source 一律丢弃
    dispatchFromIframe(handle.iframe, 'https://evil.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'READY',
      payload: {},
    });
    dispatchFromIframe(handle.iframe, 'null', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'READY',
      payload: {},
    });
    window.dispatchEvent(
      new MessageEvent('message', {
        origin: 'https://jobs.example.com',
        source: window,
        data: { namespace: EMBED_NAMESPACE, version: EMBED_VERSION, type: 'READY', payload: {} },
      }),
    );
    expect(postSpy).not.toHaveBeenCalled();

    // 2. 合法 READY 触发 INIT 回送（严禁使用 '*' 作为 targetOrigin）
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'READY',
      payload: { version: '0.1.0', currentPath: '/executions', authMode: 'token' },
    });
    await vi.waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
    expect(postSpy).toHaveBeenLastCalledWith(
      {
        namespace: EMBED_NAMESPACE,
        version: EMBED_VERSION,
        type: 'INIT',
        payload: {
          accessToken: 'tok-init',
          expiresAt: 1800000000000,
          tenantId: 'tenant-alpha',
          theme: 'light',
          primaryColor: '#e11d48',
          density: 'compact',
          sidebar: 'hidden',
          initialPath: '/executions',
        },
      },
      'https://jobs.example.com',
    );
    expect(onReady).toHaveBeenCalledTimes(1);

    // 3. AUTH_REFRESH_REQUEST 触发 refresh 并原样回传 requestId
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'AUTH_REFRESH_REQUEST',
      payload: { reason: 'unauthorized', requestId: 'r-9' },
    });
    await vi.waitFor(() => expect(postSpy).toHaveBeenCalledTimes(2));
    expect(postSpy).toHaveBeenLastCalledWith(
      {
        namespace: EMBED_NAMESPACE,
        version: EMBED_VERSION,
        type: 'AUTH_TOKEN',
        payload: {
          accessToken: 'tok-refresh',
          expiresAt: 1800000005000,
          requestId: 'r-9',
        },
      },
      'https://jobs.example.com',
    );
    expect(tokenCalls).toEqual(['init', 'refresh']);

    // 4. ROUTE_CHANGE 更新宿主 URL Query（保留既有参数）
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'ROUTE_CHANGE',
      payload: { path: '/nodes', search: '' },
    });
    expect(window.location.search).toContain('tab=jobs');
    expect(window.location.search).toContain('jobPath=%2Fnodes');
    expect(onRouteChange).toHaveBeenCalledWith('/nodes', '');

    // 5. 句柄主动下发 THEME_CHANGE / setSidebar / TENANT_CHANGE / NAVIGATE / 原子 AUTH_TOKEN
    handle.setTheme({ theme: 'dark', primaryColor: '#10b981', density: 'default' });
    handle.setSidebar('collapsed');
    handle.setTenant('tenant-beta');
    handle.navigate('/overview');
    expect(window.location.search).toContain('tab=jobs');
    expect(window.location.search).toContain('jobPath=%2Foverview');
    handle.setToken('tok-manual', 1800000010000, 'tenant-gamma');
    expect(postSpy).toHaveBeenNthCalledWith(
      3,
      expect.objectContaining({ type: 'THEME_CHANGE', payload: { theme: 'dark', primaryColor: '#10b981', density: 'default' } }),
      'https://jobs.example.com',
    );
    expect(postSpy).toHaveBeenNthCalledWith(
      4,
      expect.objectContaining({ type: 'THEME_CHANGE', payload: { sidebar: 'collapsed' } }),
      'https://jobs.example.com',
    );
    expect(postSpy).toHaveBeenNthCalledWith(
      5,
      expect.objectContaining({ type: 'TENANT_CHANGE', payload: { tenantId: 'tenant-beta' } }),
      'https://jobs.example.com',
    );
    expect(postSpy).toHaveBeenNthCalledWith(
      6,
      expect.objectContaining({ type: 'NAVIGATE', payload: { path: '/overview' } }),
      'https://jobs.example.com',
    );
    expect(postSpy).toHaveBeenNthCalledWith(
      7,
      expect.objectContaining({
        type: 'AUTH_TOKEN',
        payload: { accessToken: 'tok-manual', expiresAt: 1800000010000, tenantId: 'tenant-gamma' },
      }),
      'https://jobs.example.com',
    );

    // 6. popstate 同步发送 NAVIGATE，destroy 后停止监听
    window.history.pushState(null, '', '/portal/?tab=jobs&jobPath=%2Fdefinitions');
    window.dispatchEvent(new PopStateEvent('popstate'));
    expect(postSpy).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: 'NAVIGATE', payload: { path: '/definitions' } }),
      'https://jobs.example.com',
    );

    handle.destroy();
    const countBeforeDestroy = postSpy.mock.calls.length;
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'ROUTE_CHANGE',
      payload: { path: '/overview' },
    });
    expect(postSpy.mock.calls.length).toBe(countBeforeDestroy);
  });

  it('支持同源 authMode=cookie 且拒绝通配符 allowedOrigin 与非 HTTP(S) 目标地址', () => {
    const iframe = document.createElement('iframe');
    document.body.appendChild(iframe);

    expect(() =>
      mount({
        iframe,
        consoleUrl: 'https://jobs.example.com/ateng-job/',
        allowedOrigin: '*',
      }),
    ).toThrow();

    expect(() =>
      mount({
        iframe,
        consoleUrl: 'javascript:alert(1)',
      }),
    ).toThrow();

    const handle = mount({
      iframe,
      consoleUrl: '/ateng-job/',
      authMode: 'cookie',
    });
    const url = new URL(handle.iframe.src);
    expect(url.searchParams.get('embed')).toBe('1');
    expect(url.searchParams.get('auth')).toBe('cookie');
    handle.destroy();
  });

  it('通过 container 自动创建的 iframe 在 destroy() 后从 DOM 移除，且重复调用幂等（兼容 StrictMode 双挂载）', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);

    const first = mount({
      container,
      consoleUrl: 'https://jobs.example.com/ateng-job/',
    });
    expect(container.querySelectorAll('iframe')).toHaveLength(1);
    expect(container.contains(first.iframe)).toBe(true);

    // 模拟 React <StrictMode> 首次 unmount 清理（重复调用 destroy 应保持幂等）
    first.destroy();
    first.destroy();
    expect(container.contains(first.iframe)).toBe(false);
    expect(container.querySelectorAll('iframe')).toHaveLength(0);

    // 模拟二次 mount：容器内仅存在 1 个新 iframe，不会发生双 iframe 堆叠遮挡
    const second = mount({
      container,
      consoleUrl: 'https://jobs.example.com/ateng-job/',
    });
    expect(container.querySelectorAll('iframe')).toHaveLength(1);
    expect(container.firstElementChild).toBe(second.iframe);

    second.destroy();
    expect(container.querySelectorAll('iframe')).toHaveLength(0);
  });

  it('通过外部传入的 iframe 在 destroy() 后仅解绑监听并保留 DOM 所有权', () => {
    const iframe = document.createElement('iframe');
    document.body.appendChild(iframe);

    const handle = mount({
      iframe,
      consoleUrl: 'https://jobs.example.com/ateng-job/',
    });
    expect(handle.iframe).toBe(iframe);

    const postSpy = vi.spyOn(iframe.contentWindow!, 'postMessage').mockImplementation(() => {});
    handle.destroy();

    expect(document.body.contains(iframe)).toBe(true);
    dispatchFromIframe(iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'READY',
      payload: {},
    });
    expect(postSpy).not.toHaveBeenCalled();
  });

  it('接收 CAPABILITIES 消息后触发 onCapabilities 去重回调并更新 getCapabilities() 副本，拒绝错源与畸形载荷', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const onCapabilities = vi.fn();

    const handle = mount({
      container,
      consoleUrl: 'https://jobs.example.com/ateng-job/',
      sidebar: 'hidden',
      onCapabilities,
    });

    expect(handle.getCapabilities()).toBeNull();

    // 1. 错源与畸形载荷一律忽略
    dispatchFromIframe(handle.iframe, 'https://evil.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'CAPABILITIES',
      payload: { logSearch: true, celExpression: true },
    });
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'CAPABILITIES',
      payload: { logSearch: 'invalid' },
    });
    expect(onCapabilities).not.toHaveBeenCalled();
    expect(handle.getCapabilities()).toBeNull();

    // 2. 合法 CAPABILITIES 触发回调并更新快照；重复同值去重不重发
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'CAPABILITIES',
      payload: { logSearch: false, celExpression: true },
    });
    expect(onCapabilities).toHaveBeenCalledTimes(1);
    expect(onCapabilities).toHaveBeenLastCalledWith({ logSearch: false, celExpression: true });
    const snapshot = handle.getCapabilities();
    expect(snapshot).toEqual({ logSearch: false, celExpression: true });
    // 修改返回副本不应污染内部快照
    if (snapshot) {
      snapshot.logSearch = true;
    }
    expect(handle.getCapabilities()).toEqual({ logSearch: false, celExpression: true });

    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'CAPABILITIES',
      payload: { logSearch: false, celExpression: true },
    });
    expect(onCapabilities).toHaveBeenCalledTimes(1);

    // 3. 能力值变更时再次回调
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'CAPABILITIES',
      payload: { logSearch: true, celExpression: true },
    });
    expect(onCapabilities).toHaveBeenCalledTimes(2);
    expect(onCapabilities).toHaveBeenLastCalledWith({ logSearch: true, celExpression: true });
    expect(handle.getCapabilities()).toEqual({ logSearch: true, celExpression: true });

    handle.destroy();
  });

  it('支持自定义认证头、裸令牌前缀与租户头并在非法配置或同名冲突时快速失败', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);

    // 1. 非法或高危头、以及 auth/tenant 同名冲突立即 Fail-Fast
    expect(() =>
      mount({ container, consoleUrl: 'https://jobs.example.com/ateng-job/', authHeaderName: 'X-Forwarded-User' }),
    ).toThrow();
    expect(() =>
      mount({ container, consoleUrl: 'https://jobs.example.com/ateng-job/', authHeaderName: 'Cookie' }),
    ).toThrow();
    expect(() =>
      mount({ container, consoleUrl: 'https://jobs.example.com/ateng-job/', authHeaderPrefix: 'Bad\nPrefix' }),
    ).toThrow();
    expect(() =>
      mount({ container, consoleUrl: 'https://jobs.example.com/ateng-job/', tenantHeaderName: 'Authorization' }),
    ).toThrow();
    expect(() =>
      mount({
        container,
        consoleUrl: 'https://jobs.example.com/ateng-job/',
        authHeaderName: 'X-Shared-Header',
        tenantHeaderName: 'x-shared-header',
      }),
    ).toThrow();

    // 2. 合法 Sa-Token 与企业网关头在 INIT 载荷中精确透传（含空前缀 ''）
    const handle = mount({
      container,
      consoleUrl: 'https://jobs.example.com/ateng-job/',
      authHeaderName: 'satoken-admin',
      authHeaderPrefix: '',
      tenantHeaderName: 'X-Ateng-Job-Tenant',
      tenantId: '10086',
      getAccessToken: async () => 'sa-token-raw-value',
    });

    const postSpy = vi.spyOn(handle.iframe.contentWindow!, 'postMessage').mockImplementation(() => {});
    dispatchFromIframe(handle.iframe, 'https://jobs.example.com', {
      namespace: EMBED_NAMESPACE,
      version: EMBED_VERSION,
      type: 'READY',
      payload: { version: '0.3.0', currentPath: '/definitions', authMode: 'token' },
    });

    await vi.waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
    expect(postSpy).toHaveBeenLastCalledWith(
      {
        namespace: EMBED_NAMESPACE,
        version: EMBED_VERSION,
        type: 'INIT',
        payload: {
          accessToken: 'sa-token-raw-value',
          authHeaderName: 'satoken-admin',
          authHeaderPrefix: '',
          tenantHeaderName: 'X-Ateng-Job-Tenant',
          tenantId: '10086',
        },
      },
      'https://jobs.example.com',
    );
    handle.destroy();
  });
});
