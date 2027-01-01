/**
 * AccessTokensPage 与导航/路由守卫/顶栏只读及工作组徽标完整交互测试（ADR-0014）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { setMemoryAccessToken } from '../api/client';
import { isReadOnlyPermissions, type AccessTokenItemResponse } from '../api/types';
import { ConsoleProvider } from '../context/ConsoleContext';
import { ConsoleShell } from '../layout/ConsoleShell';
import { AccessTokensPage } from './AccessTokensPage';
import { App } from '../App';

afterEach(() => {
  cleanup();
  setMemoryAccessToken(null);
  window.localStorage.clear();
  window.sessionStorage.clear();
  window.history.replaceState({}, '', '/ateng-job/');
  window.location.hash = '';
  document.querySelectorAll('meta[name="ateng-job-auth-mode"]').forEach((el) => el.remove());
  vi.restoreAllMocks();
});

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

describe('AccessTokensPage 与控制台菜单/顶栏联动', () => {
  it('覆盖引导根令牌提示、新建一次性明文弹窗、编辑不可改 principalId、永久吊销、状态筛选与自吊销保护', async () => {
    const tokensState: AccessTokenItemResponse[] = [
      {
        id: 'tok-self-admin',
        principalId: 'ops-alice',
        displayName: 'Alice Admin',
        tokenPrefix: 'ajk_alice123',
        status: 'ACTIVE',
        permissions: [
          'ateng-job:read',
          'ateng-job:log:read',
          'ateng-job:definition:write',
          'ateng-job:execution:trigger',
          'ateng-job:execution:cancel',
          'ateng-job:tenant:admin',
        ],
        allowedWorkerGroups: [],
        canManageTokens: true,
        description: '平台管理员',
        expiresAt: null,
        revokedAt: null,
        revokedBy: null,
        lastUsedAt: 1798761600000,
        createdBy: 'server-admin',
        createdAt: 1798760000000,
        updatedBy: 'server-admin',
        updatedAt: 1798760000000,
      },
      {
        id: 'tok-viewer-1',
        principalId: 'demo-viewer',
        displayName: 'Demo Viewer',
        tokenPrefix: 'ajk_demo1234',
        status: 'ACTIVE',
        permissions: ['ateng-job:read', 'ateng-job:log:read'],
        allowedWorkerGroups: ['demo'],
        canManageTokens: false,
        description: '公网体验只读',
        expiresAt: null,
        revokedAt: null,
        revokedBy: null,
        lastUsedAt: null,
        createdBy: 'ops-alice',
        createdAt: 1798760100000,
        updatedBy: 'ops-alice',
        updatedAt: 1798760100000,
      },
    ];

    const writeTextMock = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: writeTextMock },
    });

    const requestedUrls: string[] = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      const method = (init?.method ?? 'GET').toUpperCase();
      requestedUrls.push(`${method} ${url}`);

      if (url.includes('/bootstrap')) {
        return jsonResponse({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: false,
          roles: { scheduler: true, worker: false, console: true },
          authMode: 'server-access-token',
          principal: {
            id: 'ops-alice',
            displayName: tokensState.find((t) => t.id === 'tok-self-admin')?.displayName ?? 'Alice Admin',
            permissions: tokensState.find((t) => t.id === 'tok-self-admin')?.permissions ?? [],
            allowedWorkerGroups: [],
          },
          tenantScope: {
            multiTenantEnabled: false,
            current: 'default',
            globalSupported: false,
            availableTenants: ['default'],
          },
          capabilities: { celExpression: false, logSearch: false, accessTokens: true },
        });
      }

      if (url.includes('/access-tokens') && method === 'GET') {
        const parsed = new URL(url, 'http://localhost');
        const status = parsed.searchParams.get('status');
        const filtered = status ? tokensState.filter((t) => t.status === status) : tokensState;
        return jsonResponse({
          bootstrapRoot: {
            principalId: 'server-admin',
            displayName: 'Server Admin',
            envVarName: 'ATENG_JOB_SERVER_STATIC_TOKEN',
            active: true,
          },
          currentTokenId: 'tok-self-admin',
          currentIsBootstrapRoot: false,
          page: 1,
          size: 20,
          total: filtered.length,
          items: filtered,
        });
      }

      if (url.endsWith('/access-tokens') && method === 'POST') {
        const payload = JSON.parse(String(init?.body ?? '{}'));
        const createdItem: AccessTokenItemResponse = {
          id: 'tok-created-2',
          principalId: payload.principalId,
          displayName: payload.displayName || payload.principalId,
          tokenPrefix: 'ajk_new99887',
          status: 'ACTIVE',
          permissions: payload.permissions,
          allowedWorkerGroups: payload.allowedWorkerGroups ?? [],
          canManageTokens: Boolean(payload.canManageTokens),
          description: payload.description ?? null,
          expiresAt: payload.expiresAt ?? null,
          revokedAt: null,
          revokedBy: null,
          lastUsedAt: null,
          createdBy: 'ops-alice',
          createdAt: 1798762000000,
          updatedBy: 'ops-alice',
          updatedAt: 1798762000000,
        };
        tokensState.unshift(createdItem);
        return jsonResponse(
          {
            token: createdItem,
            plainTextToken: 'ajk_new99887766554433221100AABBCCDDEEFFGGHHIIJJ',
          },
          201,
        );
      }

      if (url.includes('/access-tokens/tok-self-admin') && method === 'PUT') {
        const payload = JSON.parse(String(init?.body ?? '{}'));
        const target = tokensState.find((t) => t.id === 'tok-self-admin')!;
        target.displayName = payload.displayName;
        return jsonResponse(target);
      }

      if (url.includes('/access-tokens/tok-viewer-1') && method === 'PUT') {
        const payload = JSON.parse(String(init?.body ?? '{}'));
        const target = tokensState.find((t) => t.id === 'tok-viewer-1')!;
        target.displayName = payload.displayName;
        return jsonResponse(target);
      }

      if (url.includes('/access-tokens/tok-viewer-1/revoke') && method === 'POST') {
        const target = tokensState.find((t) => t.id === 'tok-viewer-1')!;
        target.status = 'REVOKED';
        target.revokedAt = 1798763000000;
        target.revokedBy = 'ops-alice';
        return jsonResponse(target);
      }

      return jsonResponse({});
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <MemoryRouter initialEntries={['/access-tokens']}>
            <ConsoleShell>
              <Routes>
                <Route path="/access-tokens" element={<AccessTokensPage />} />
              </Routes>
            </ConsoleShell>
          </MemoryRouter>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // 1. 顶部只读引导根令牌卡与列表数据渲染，侧栏出现「访问令牌」菜单
    expect(await screen.findByText(/引导根令牌（受系统保护/)).toBeInTheDocument();
    expect(screen.getByText('ATENG_JOB_SERVER_STATIC_TOKEN')).toBeInTheDocument();
    expect(await screen.findByRole('link', { name: '访问令牌' })).toBeInTheDocument();
    expect(await screen.findByText('demo-viewer')).toBeInTheDocument();

    // 2. 当前会话自身令牌行禁用「吊销」按钮；只读行仅展示 1 枚「只读」状态徽标及语义短标签「读取」「日志」
    const selfRow = screen.getByText(/ajk_alice123/).closest('tr')!;
    expect(within(selfRow).getByText('当前会话')).toBeInTheDocument();
    expect(within(selfRow).getByRole('button', { name: '吊销' })).toBeDisabled();
    const initialViewerRow = screen.getByText('demo-viewer').closest('tr')!;
    expect(within(initialViewerRow).getAllByText('只读')).toHaveLength(1);
    expect(within(initialViewerRow).getByText('读取')).toBeInTheDocument();
    expect(within(initialViewerRow).getByText('日志')).toBeInTheDocument();

    // 3. 签发新只读令牌并展示一次性明文弹窗 + 复制到剪贴板
    fireEvent.click(screen.getByRole('button', { name: '签发访问令牌' }));
    const principalInput = await screen.findByLabelText(/主体标识（principalId）/);
    fireEvent.change(principalInput, { target: { value: 'oncall-bot' } });
    fireEvent.change(screen.getByLabelText(/受限工作组数据域/), { target: { value: 'demo' } });

    // 非全权 / 受限工作组时 canManageTokens 开关应处于禁用态
    expect(screen.getByRole('switch', { name: '授予访问令牌管理权' })).toHaveAttribute('aria-disabled', 'true');

    fireEvent.click(screen.getByRole('button', { name: '立即签发令牌' }));

    const plainEl = await screen.findByTestId('plaintext-access-token');
    expect(plainEl).toHaveTextContent('ajk_new99887766554433221100AABBCCDDEEFFGGHHIIJJ');
    fireEvent.click(screen.getByRole('button', { name: '复制令牌' }));
    await waitFor(() => {
      expect(writeTextMock).toHaveBeenCalledWith('ajk_new99887766554433221100AABBCCDDEEFFGGHHIIJJ');
    });
    fireEvent.click(screen.getByRole('button', { name: '我已妥善保存，关闭弹窗' }));

    // 4. 在线编辑确认 principalId 不可修改
    const viewerRow = screen.getByText('demo-viewer').closest('tr')!;
    fireEvent.click(within(viewerRow).getByRole('button', { name: '编辑' }));
    const editPrincipalInput = (await screen.findByLabelText(/主体标识（principalId）/)) as HTMLInputElement;
    expect(editPrincipalInput).toBeDisabled();
    expect(editPrincipalInput.value).toBe('demo-viewer');
    fireEvent.change(screen.getByLabelText('展示名称'), { target: { value: 'Demo Viewer Renamed' } });
    fireEvent.click(screen.getByRole('button', { name: '保存更改' }));
    expect(await screen.findByText('Demo Viewer Renamed')).toBeInTheDocument();

    // 4b. 编辑当前会话自身令牌展示名后应自动刷新 /bootstrap 并即时同步顶栏主体名
    const selfRowForEdit = screen.getByText(/ajk_alice123/).closest('tr')!;
    fireEvent.click(within(selfRowForEdit).getByRole('button', { name: '编辑' }));
    fireEvent.change(await screen.findByLabelText('展示名称'), { target: { value: 'Alice SRE Lead' } });
    fireEvent.click(screen.getByRole('button', { name: '保存更改' }));
    await waitFor(() => {
      const banner = screen.getByRole('banner');
      expect(within(banner).getByText('Alice SRE Lead')).toBeInTheDocument();
    });

    // 5. 永久吊销二次确认与状态筛选切换
    const viewerRowAfterEdit = screen.getByText('demo-viewer').closest('tr')!;
    fireEvent.click(within(viewerRowAfterEdit).getByRole('button', { name: '吊销' }));
    fireEvent.click(await screen.findByRole('button', { name: '确认永久吊销' }));
    await waitFor(() => {
      expect(requestedUrls.some((u) => u.includes('POST') && u.includes('/access-tokens/tok-viewer-1/revoke'))).toBe(
        true,
      );
    });

    fireEvent.click(screen.getByRole('tab', { name: '已吊销' }));
    await waitFor(() => {
      expect(requestedUrls.some((u) => u.includes('status=REVOKED'))).toBe(true);
    });
  }, 15_000);

  it('只读主体隐藏访问令牌菜单、顶栏显示只读与工作组范围徽标，且直访 #/access-tokens 自动重定向', async () => {
    window.location.hash = '#/access-tokens';
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.includes('/bootstrap')) {
        return jsonResponse({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: false,
          roles: { scheduler: true, worker: false, console: true },
          authMode: 'server-access-token',
          principal: {
            id: 'demo-viewer',
            displayName: 'Public Demo Viewer',
            permissions: ['ateng-job:read', 'ateng-job:log:read'],
            allowedWorkerGroups: ['demo', 'sandbox'],
          },
          tenantScope: {
            multiTenantEnabled: false,
            current: 'default',
            globalSupported: false,
            availableTenants: ['default'],
          },
          capabilities: { celExpression: false, logSearch: false, accessTokens: false },
        });
      }
      if (url.includes('/definitions')) {
        return jsonResponse({ page: 1, size: 20, total: 0, items: [] });
      }
      return jsonResponse([]);
    });

    render(<App />);

    // 1. 直访 #/access-tokens 被守卫重定向回 /definitions
    await waitFor(() => {
      expect(window.location.hash).toBe('#/definitions');
    });

    // 2. 侧边栏零「访问令牌」菜单
    expect(screen.queryByRole('link', { name: '访问令牌' })).not.toBeInTheDocument();

    // 3. 顶栏准确显示「只读」与受限工作组徽标
    const header = screen.getByRole('banner');
    expect(within(header).getByText('只读')).toBeInTheDocument();
    expect(within(header).getByText('组: demo +1')).toBeInTheDocument();
  });

  it('?embed=1 嵌入态即使后端下发 accessTokens=true 也严格隐藏菜单并拦截路由', async () => {
    window.history.replaceState({}, '', '/ateng-job/?embed=1&auth=cookie');
    window.location.hash = '#/access-tokens';
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.includes('/bootstrap')) {
        return jsonResponse({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: true,
          roles: { scheduler: true, worker: false, console: true },
          authMode: 'server-access-token',
          principal: {
            id: 'server-admin',
            displayName: 'Server Admin',
            permissions: [
              'ateng-job:read',
              'ateng-job:log:read',
              'ateng-job:definition:write',
              'ateng-job:execution:trigger',
              'ateng-job:execution:cancel',
              'ateng-job:tenant:admin',
            ],
            allowedWorkerGroups: [],
          },
          tenantScope: {
            multiTenantEnabled: false,
            current: 'default',
            globalSupported: false,
            availableTenants: ['default'],
          },
          capabilities: { celExpression: false, logSearch: false, accessTokens: true },
        });
      }
      if (url.includes('/definitions')) {
        return jsonResponse({ page: 1, size: 20, total: 0, items: [] });
      }
      return jsonResponse([]);
    });

    render(<App />);

    await waitFor(() => {
      expect(window.location.hash).toBe('#/definitions');
    });
    expect(screen.queryByRole('link', { name: '访问令牌' })).not.toBeInTheDocument();
  });

  it('独立态会话中令牌被吊销后，业务接口返回 401 立即清空凭据并回落解锁页', async () => {
    const meta = document.createElement('meta');
    meta.setAttribute('name', 'ateng-job-auth-mode');
    meta.setAttribute('content', 'server-access-token');
    document.head.appendChild(meta);
    window.sessionStorage.setItem('ateng-job-standalone-token', 'ajk_active_then_revoked');
    window.location.hash = '#/definitions';

    let revoked = false;
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.includes('/bootstrap') && !revoked) {
        return jsonResponse({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: false,
          roles: { scheduler: true, worker: false, console: true },
          authMode: 'server-access-token',
          principal: {
            id: 'demo-viewer',
            displayName: 'Public Demo Viewer',
            permissions: ['ateng-job:read'],
            allowedWorkerGroups: ['demo'],
          },
          tenantScope: {
            multiTenantEnabled: false,
            current: 'default',
            globalSupported: false,
            availableTenants: ['default'],
          },
          capabilities: { celExpression: false, logSearch: false, accessTokens: false },
        });
      }
      if (url.includes('/definitions')) {
        revoked = true;
        return new Response(JSON.stringify({ code: 'UNAUTHORIZED', detail: '访问令牌已吊销' }), {
          status: 401,
          headers: { 'content-type': 'application/problem+json' },
        });
      }
      return jsonResponse([]);
    });

    render(<App />);

    expect(await screen.findByRole('heading', { name: '访问令牌解锁' })).toBeInTheDocument();
    expect(screen.getByRole('alert')).toHaveTextContent('当前会话令牌已失效或已被吊销');
    expect(window.sessionStorage.getItem('ateng-job-standalone-token')).toBeNull();
  });

  it('零权限主体（如 TRUSTED_HEADER 传空权限头）不误判为只读，顶栏仅展示 0 权限', async () => {
    expect(isReadOnlyPermissions([])).toBe(false);
    expect(isReadOnlyPermissions(undefined)).toBe(false);
    expect(isReadOnlyPermissions(['ateng-job:read'])).toBe(true);
    expect(isReadOnlyPermissions(['ateng-job:log:read'])).toBe(true);
    expect(isReadOnlyPermissions(['ateng-job:read', 'ateng-job:execution:trigger'])).toBe(false);

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.includes('/bootstrap')) {
        return jsonResponse({
          apiPrefix: '/ateng-job/api/v1',
          basePath: '/ateng-job',
          version: '0.3.0-SNAPSHOT',
          embedMode: false,
          roles: { scheduler: true, worker: false, console: true },
          authMode: 'server-trusted-header',
          principal: {
            id: 'empty-perm-user',
            displayName: 'Zero Perm User',
            permissions: [],
            allowedWorkerGroups: [],
          },
          tenantScope: {
            multiTenantEnabled: false,
            current: 'default',
            globalSupported: false,
            availableTenants: ['default'],
          },
          capabilities: { celExpression: false, logSearch: false, accessTokens: false },
        });
      }
      return jsonResponse({ page: 1, size: 20, total: 0, items: [] });
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <MemoryRouter initialEntries={['/definitions']}>
            <ConsoleShell>
              <div>content</div>
            </ConsoleShell>
          </MemoryRouter>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    const header = await screen.findByRole('banner');
    expect(await within(header).findByText('Zero Perm User')).toBeInTheDocument();
    expect(within(header).getByText('0 权限')).toBeInTheDocument();
    expect(within(header).queryByText('只读')).not.toBeInTheDocument();
  });
});
