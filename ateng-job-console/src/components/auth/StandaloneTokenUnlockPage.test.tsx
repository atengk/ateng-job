/**
 * StandaloneTokenUnlockPage 独立态令牌解锁页组件行为测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { STANDALONE_TOKEN_SESSION_KEY } from '../../api/authSession';
import { setMemoryAccessToken } from '../../api/client';
import { ConsoleProvider, useConsole } from '../../context/ConsoleContext';
import { StandaloneTokenUnlockPage } from './StandaloneTokenUnlockPage';

afterEach(() => {
  cleanup();
  setMemoryAccessToken(null);
  window.localStorage.clear();
  window.sessionStorage.clear();
  document.querySelectorAll('meta[name="ateng-job-auth-mode"]').forEach((el) => el.remove());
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
});
