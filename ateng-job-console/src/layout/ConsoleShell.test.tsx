/**
 * ConsoleShell 壳体顶栏统一高度令牌与紧凑密度作用域守卫单测（Issue #175）：
 * 验证默认态、紧凑态与 THEME_CHANGE 切换下左右顶栏均绑定同一高度 CSS 令牌，
 * 折叠/展开态保持图标轴线一致，且紧凑态样式规则严格收敛在壳体专属属性内不误伤内部元素。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import { JOB_PERMISSIONS } from '../api/types';
import { ConsoleProvider } from '../context/ConsoleContext';
import { createEmbedMessage } from '../embed/protocol';
import indexCss from '../index.css?raw';
import { ConsoleShell } from './ConsoleShell';

const HOST_ORIGIN = 'https://portal.example.com';

describe('ConsoleShell 顶栏高度令牌与紧凑密度作用域', () => {
  const originalParentDescriptor = Object.getOwnPropertyDescriptor(window, 'parent');

  beforeEach(() => {
    vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
      apiPrefix: '/ateng-job/api/v1',
      version: '0.3.1',
      principal: {
        id: 'ops-admin',
        displayName: '调度管理员',
        permissions: Object.values(JOB_PERMISSIONS),
      },
      roles: { console: true, scheduler: true, worker: true },
      tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
      capabilities: { logSearch: false, celExpression: false, accessTokens: false },
    });
  });

  afterEach(() => {
    cleanup();
    if (originalParentDescriptor) {
      Object.defineProperty(window, 'parent', originalParentDescriptor);
    }
    delete document.documentElement.dataset.density;
    document.head.innerHTML = '';
    window.history.replaceState(null, '', '/');
    vi.restoreAllMocks();
  });

  function renderShell() {
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    return render(
      <QueryClientProvider client={queryClient}>
        <MemoryRouter initialEntries={['/definitions']}>
          <ConsoleProvider>
            <ConsoleShell>
              <section>
                <header data-testid="nested-dialog-header">嵌套抽屉语义页头</header>
                <main data-testid="nested-inner-main">嵌套主区</main>
              </section>
            </ConsoleShell>
          </ConsoleProvider>
        </MemoryRouter>
      </QueryClientProvider>,
    );
  }

  it('默认态与紧凑态下左右顶栏均绑定统一高度 CSS 令牌，且不误伤内部语义元素', async () => {
    window.history.replaceState(null, '', '/?density=compact#/definitions');
    const { container } = renderShell();

    await waitFor(() => {
      expect(document.documentElement.dataset.density).toBe('compact');
    });

    const brandBar = container.querySelector('[data-console-topbar="brand"]');
    const mainHeader = container.querySelector('header[data-console-topbar="main"]');
    const shellMain = container.querySelector('main[data-console-main]');

    expect(brandBar).not.toBeNull();
    expect(mainHeader).not.toBeNull();
    expect(shellMain).not.toBeNull();

    // 左右双顶栏严格共享同一 CSS 高度变量，杜绝写死 h-14 导致紧凑态错位
    expect(brandBar?.className).toContain('h-[var(--console-header-height)]');
    expect(brandBar?.className).not.toContain('h-14');
    // 左侧品牌头锁死 px-4（1rem）以维持折叠态 BrandMark 居中中轴线（x=32px）
    expect(brandBar?.className).toContain('px-4');

    expect(mainHeader?.className).toContain('h-[var(--console-header-height)]');
    expect(mainHeader?.className).not.toContain('h-14');

    // 双行文案统一收紧行高，保障 48px 紧凑高度下上下留白均衡
    expect(screen.getByText('AtengJob').className).toContain('leading-tight');
    expect(screen.getByRole('heading', { name: '任务定义' }).className).toContain('leading-tight');

    // 业务内容内部嵌套的 <header> / <main> 不携带壳体专属属性，免受紧凑态选择器波及
    expect(screen.getByTestId('nested-dialog-header')).not.toHaveAttribute('data-console-topbar');
    expect(screen.getByTestId('nested-inner-main')).not.toHaveAttribute('data-console-main');
  });

  it('侧栏折叠/展开切换及宿主 THEME_CHANGE 切换密度时，顶栏高度令牌与文档密度属性同步生效', async () => {
    const fakeParent = { postMessage: vi.fn() } as unknown as Window;
    Object.defineProperty(window, 'parent', { configurable: true, value: fakeParent });
    document.head.innerHTML = `<meta name="ateng-job-allowed-origins" content="${HOST_ORIGIN}" />`;
    window.history.replaceState(
      null,
      '',
      `/?embed=1&density=compact&parentOrigin=${encodeURIComponent(HOST_ORIGIN)}#/definitions`,
    );

    const { container } = renderShell();
    await waitFor(() => {
      expect(document.documentElement.dataset.density).toBe('compact');
    });

    // 先完成合法宿主 INIT 握手锁定起源（未完成 INIT 前的 THEME_CHANGE 会被安全边界拒绝）
    act(() => {
      window.dispatchEvent(
        new MessageEvent('message', {
          origin: HOST_ORIGIN,
          source: fakeParent,
          data: createEmbedMessage('INIT', {
            accessToken: 'YOUR_TEST_TOKEN',
            density: 'compact',
          }),
        }),
      );
    });

    const aside = container.querySelector('aside');
    expect(aside).toHaveAttribute('data-sidebar-mode', 'expanded');

    // 切换侧栏为图标折叠态
    fireEvent.click(screen.getByRole('button', { name: '折叠左侧菜单' }));
    expect(aside).toHaveAttribute('data-sidebar-mode', 'collapsed');

    // 通过合法宿主 THEME_CHANGE 将密度动态切回 default，再切回 compact
    act(() => {
      window.dispatchEvent(
        new MessageEvent('message', {
          origin: HOST_ORIGIN,
          source: fakeParent,
          data: createEmbedMessage('THEME_CHANGE', { density: 'default' }),
        }),
      );
    });
    expect(document.documentElement.dataset.density).toBe('default');

    act(() => {
      window.dispatchEvent(
        new MessageEvent('message', {
          origin: HOST_ORIGIN,
          source: fakeParent,
          data: createEmbedMessage('THEME_CHANGE', { density: 'compact' }),
        }),
      );
    });
    expect(document.documentElement.dataset.density).toBe('compact');

    // 折叠态下左右顶栏仍保持统一高度令牌绑定
    const brandBar = container.querySelector('[data-console-topbar="brand"]');
    const mainHeader = container.querySelector('header[data-console-topbar="main"]');
    expect(brandBar?.className).toContain('h-[var(--console-header-height)]');
    expect(mainHeader?.className).toContain('h-[var(--console-header-height)]');
  });

  it('全局样式表通过 CSS 令牌与壳体专属属性驱动紧凑密度，禁止宽泛 header/main 后代选择器', () => {
    expect(indexCss).toMatch(/--console-header-height:\s*3\.5rem;/);
    expect(indexCss).toMatch(/html\[data-density="compact"\]\s*\{[^}]*--console-header-height:\s*3rem;/s);
    expect(indexCss).toContain('html[data-density="compact"] [data-console-topbar="main"]');
    expect(indexCss).toContain('html[data-density="compact"] [data-console-main]');

    // 防回退守卫：禁止再使用宽泛的裸标签选择器
    expect(indexCss).not.toMatch(/html\[data-density="compact"\]\s+header\b/);
    expect(indexCss).not.toMatch(/html\[data-density="compact"\]\s+main\b/);
  });
});
