/**
 * StandaloneTokenUnlockPage 独立态令牌解锁页组件行为测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { STANDALONE_TOKEN_SESSION_KEY } from '../../api/authSession';
import { getRequestHeadersConfig, resetRequestHeaders, setMemoryAccessToken, setTenantOverride } from '../../api/client';
import { ConsoleProvider, useConsole } from '../../context/ConsoleContext';
import { createEmbedMessage } from '../../embed/protocol';
import { StandaloneTokenUnlockPage } from './StandaloneTokenUnlockPage';

afterEach(() => {
  cleanup();
  setMemoryAccessToken(null);
  setTenantOverride(null);
  resetRequestHeaders();
  window.localStorage.clear();
  window.sessionStorage.clear();
  window.history.replaceState(null, '', '/ateng-job/');
  document.querySelectorAll('meta[name="ateng-job-auth-mode"]').forEach((el) => el.remove());
  document.querySelectorAll('meta[name="ateng-job-tenant-header"]').forEach((el) => el.remove());
  document.querySelectorAll('meta[name="ateng-job-allowed-origins"]').forEach((el) => el.remove());
  vi.restoreAllMocks();
});

function renderUnlockPage() {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <ConsoleProvider>
        <StandaloneTokenUnlockPage />
      </ConsoleProvider>
    </QueryClientProvider>,
  );
}

describe('StandaloneTokenUnlockPage', () => {
  it('默认不勾选当前标签页记住，校验错误令牌时提示错误且零存储写入', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ code: 'UNAUTHORIZED', detail: '未通过认证' }), {
        status: 401,
        headers: { 'content-type': 'application/problem+json' },
      }),
    );

    renderUnlockPage();

    const checkbox = screen.getByLabelText(/仅在当前标签页记住/) as HTMLInputElement;
    expect(checkbox.checked).toBe(false);

    const input = screen.getByLabelText(/访问令牌（Bearer Token）/);
    fireEvent.change(input, { target: { value: 'wrong-token' } });
    fireEvent.click(screen.getByRole('button', { name: '解锁进入控制台' }));

    await waitFor(() => {
      expect(screen.getByRole('alert')).toHaveTextContent('访问令牌无效或已过期');
    });
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it('勾选仅当前标签页记住并提交合法令牌后仅写入 sessionStorage', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
      const auth = new Headers(init?.headers).get('Authorization');
      if (auth === 'Bearer valid-static-token') {
        return new Response(
          JSON.stringify({
            apiPrefix: '/ateng-job/api/v1',
            basePath: '/ateng-job',
            version: '0.1.0-SNAPSHOT',
            embedMode: false,
            authMode: 'static-token',
            principal: { id: 'admin', displayName: '管理员', permissions: ['ateng-job:read'], allowedWorkerGroups: [] },
            tenantScope: { multiTenantEnabled: false, current: 'default', globalSupported: false, availableTenants: ['default'] },
          }),
          { status: 200, headers: { 'content-type': 'application/json' } },
        );
      }
      return new Response(JSON.stringify({ code: 'UNAUTHORIZED' }), {
        status: 401,
        headers: { 'content-type': 'application/problem+json' },
      });
    });

    renderUnlockPage();

    fireEvent.change(screen.getByLabelText(/访问令牌（Bearer Token）/), {
      target: { value: 'Bearer valid-static-token' },
    });
    fireEvent.click(screen.getByLabelText(/仅在当前标签页记住/));
    fireEvent.click(screen.getByRole('button', { name: '解锁进入控制台' }));

    await waitFor(() => {
      expect(window.sessionStorage.getItem(STANDALONE_TOKEN_SESSION_KEY)).toBe('valid-static-token');
    });
    expect(window.localStorage.length).toBe(0);
  });

  it('服务端注入 server-static-token 元数据时未登录首屏零 /bootstrap 401 探测请求', async () => {
    const meta = document.createElement('meta');
    meta.setAttribute('name', 'ateng-job-auth-mode');
    meta.setAttribute('content', 'server-static-token');
    document.head.appendChild(meta);

    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    function AuthProbe() {
      const { standaloneAuthRequired, loading } = useConsole();
      return (
        <div data-testid="auth-probe">
          {loading ? 'loading' : standaloneAuthRequired ? 'auth-required' : 'ready'}
        </div>
      );
    }

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <AuthProbe />
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    expect(await screen.findByTestId('auth-probe')).toHaveTextContent('auth-required');
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('服务端注入 server-access-token 元数据时未登录首屏同样零 /bootstrap 401 探测请求', async () => {
    const meta = document.createElement('meta');
    meta.setAttribute('name', 'ateng-job-auth-mode');
    meta.setAttribute('content', 'server-access-token');
    document.head.appendChild(meta);

    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    function AuthProbe() {
      const { standaloneAuthRequired, loading } = useConsole();
      return (
        <div data-testid="auth-probe">
          {loading ? 'loading' : standaloneAuthRequired ? 'auth-required' : 'ready'}
        </div>
      );
    }

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <AuthProbe />
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    expect(await screen.findByTestId('auth-probe')).toHaveTextContent('auth-required');
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('复合模式 server-trusted-header-or-access-token 独立访问先探测一次 /bootstrap：代理 200 免登、直连 401 进解锁页', async () => {
    const meta = document.createElement('meta');
    meta.setAttribute('name', 'ateng-job-auth-mode');
    meta.setAttribute('content', 'server-trusted-header-or-access-token');
    document.head.appendChild(meta);

    function AuthProbe() {
      const { standaloneAuthRequired, standaloneTokenActive, loading } = useConsole();
      return (
        <div data-testid="auth-probe">
          {loading
            ? 'loading'
            : standaloneAuthRequired
              ? 'auth-required'
              : `ready:${standaloneTokenActive ? 'token' : 'proxy'}`}
        </div>
      );
    }

    // 1. 前置代理免登场景：/bootstrap 返回 200，直接就绪且不显示令牌退出态
    const proxyFetch = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: false,
          authMode: 'server-trusted-header-or-access-token',
          principal: { id: 'sso-user', displayName: 'SSO', permissions: ['ateng-job:read'], allowedWorkerGroups: [] },
          tenantScope: { multiTenantEnabled: true, current: 'tenant-a', globalSupported: false, availableTenants: ['tenant-a'] },
          capabilities: { logSearch: false, celExpression: false, accessTokens: false },
        }),
        { status: 200, headers: { 'content-type': 'application/json' } },
      ),
    );
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <ConsoleProvider>
          <AuthProbe />
        </ConsoleProvider>
      </QueryClientProvider>,
    );
    await waitFor(() => {
      expect(screen.getByTestId('auth-probe')).toHaveTextContent('ready:proxy');
    });
    expect(proxyFetch).toHaveBeenCalledTimes(1);

    cleanup();
    vi.restoreAllMocks();

    // 2. 无代理直连场景：/bootstrap 返回单次 401（不重试），立即切入访问令牌解锁页
    const directFetch = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ code: 'UNAUTHORIZED', detail: '未通过认证' }), {
        status: 401,
        headers: { 'content-type': 'application/problem+json' },
      }),
    );
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <ConsoleProvider>
          <AuthProbe />
        </ConsoleProvider>
      </QueryClientProvider>,
    );
    await waitFor(() => {
      expect(screen.getByTestId('auth-probe')).toHaveTextContent('auth-required');
    });
    expect(directFetch).toHaveBeenCalledTimes(1);
  });

  it('独立态读取 <meta name="ateng-job-tenant-header">，嵌入态 INIT 自定义头优先生效并透传 /bootstrap', async () => {
    const tenantMeta = document.createElement('meta');
    tenantMeta.setAttribute('name', 'ateng-job-tenant-header');
    tenantMeta.setAttribute('content', 'X-Server-Tenant');
    document.head.appendChild(tenantMeta);

    const originsMeta = document.createElement('meta');
    originsMeta.setAttribute('name', 'ateng-job-allowed-origins');
    originsMeta.setAttribute('content', window.location.origin);
    document.head.appendChild(originsMeta);

    window.history.replaceState(null, '', '/ateng-job/?embed=1');

    const capturedHeaders: Headers[] = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
      capturedHeaders.push(new Headers(init?.headers));
      return new Response(
        JSON.stringify({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: true,
          authMode: 'custom-spi',
          principal: { id: 'u1', displayName: 'U1', permissions: ['ateng-job:read'], allowedWorkerGroups: [] },
          tenantScope: { multiTenantEnabled: true, current: '10086', globalSupported: true, availableTenants: ['10086', 'global'] },
        }),
        { status: 200, headers: { 'content-type': 'application/json' } },
      );
    });

    function Probe() {
      const { handshakeState } = useConsole();
      return <div data-testid="embed-probe">{handshakeState}</div>;
    }

    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <ConsoleProvider>
          <Probe />
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // 初始已读取服务端 meta 租户头
    expect(getRequestHeadersConfig().tenantHeaderName).toBe('X-Server-Tenant');

    // 下发 INIT 覆盖认证头、空前缀与租户头
    act(() => {
      window.dispatchEvent(
        new MessageEvent('message', {
          origin: window.location.origin,
          source: window.parent,
          data: createEmbedMessage('INIT', {
            accessToken: 'sa-tok-xyz',
            authHeaderName: 'satoken-admin',
            authHeaderPrefix: '',
            tenantHeaderName: 'X-Ateng-Job-Tenant',
            tenantId: '10086',
          }),
        }),
      );
    });

    await waitFor(() => {
      expect(screen.getByTestId('embed-probe')).toHaveTextContent('ready');
    });
    await waitFor(() => expect(capturedHeaders.length).toBeGreaterThanOrEqual(1));
    expect(capturedHeaders[0].get('satoken-admin')).toBe('sa-tok-xyz');
    expect(capturedHeaders[0].get('X-Ateng-Job-Tenant')).toBe('10086');
    expect(capturedHeaders[0].get('Authorization')).toBeNull();
    expect(capturedHeaders[0].get('X-Tenant-Id')).toBeNull();
  });
});
