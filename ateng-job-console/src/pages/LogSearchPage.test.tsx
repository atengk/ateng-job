/**
 * LogSearchPage 与侧栏条件菜单显隐单测：验证 capabilities.logSearch 开关驱动导航显隐、
 * 关键词 <mark> 高亮渲染以及点击命中直达执行上下文深链。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import { JOB_PERMISSIONS } from '../api/types';
import { ConsoleProvider } from '../context/ConsoleContext';
import { ConsoleShell } from '../layout/ConsoleShell';
import { LogSearchPage } from './LogSearchPage';

function LocationProbe() {
  const loc = useLocation();
  return <div data-testid="location-probe">{`${loc.pathname}${loc.search}`}</div>;
}

function renderLogSearchApp(options: { logSearchCapability: boolean; permissions?: string[] }) {
  vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
    apiPrefix: '/ateng-job/api/v1',
    principal: {
      id: 'admin-1',
      displayName: '管理员',
      permissions: options.permissions ?? Object.values(JOB_PERMISSIONS),
    },
    roles: { console: true, scheduler: true, worker: true },
    tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
    capabilities: { logSearch: options.logSearchCapability, celExpression: false },
  });
  vi.spyOn(adminApi, 'listNodes').mockResolvedValue({
    page: 1,
    size: 100,
    total: 0,
    items: [],
  });
  vi.spyOn(adminApi, 'listHandlers').mockResolvedValue([]);

  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });

  return render(
    <QueryClientProvider client={qc}>
      <ConsoleProvider>
        <MemoryRouter initialEntries={['/log-search']}>
          <ConsoleShell>
            <Routes>
              <Route path="/log-search" element={<LogSearchPage />} />
              <Route path="/executions" element={<LocationProbe />} />
            </Routes>
          </ConsoleShell>
        </MemoryRouter>
      </ConsoleProvider>
    </QueryClientProvider>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('LogSearchPage 条件能力挂载、关键词高亮与执行上下文直达', () => {
  it('capabilities.logSearch=false 时隐藏侧栏「日志检索」菜单并展示降级提示', async () => {
    renderLogSearchApp({ logSearchCapability: false });
    expect(await screen.findByTestId('log-search-unavailable')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: '日志检索' })).not.toBeInTheDocument();
  });

  it('capabilities.logSearch=true 时展示侧栏菜单、高亮关键词并点击命中跳转至目标执行日志上下文', async () => {
    const user = userEvent.setup();
    const searchSpy = vi.spyOn(adminApi, 'searchLogs').mockResolvedValue({
      page: 1,
      size: 50,
      total: 1,
      items: [
        {
          executionId: 'exec-shard-hit-99',
          tenantId: 'default',
          definitionKey: 'order-reconcile',
          workerGroup: 'default',
          attempt: 2,
          seq: 17,
          level: 'ERROR',
          loggedAt: 1735600000000,
          message: 'SHARD_FAIL_TOKEN 订单对账分片校验失败',
        },
      ],
    });

    renderLogSearchApp({ logSearchCapability: true });

    expect(await screen.findByRole('link', { name: '日志检索' })).toBeInTheDocument();
    await user.type(screen.getByLabelText('关键词 (keyword)'), 'SHARD_FAIL_TOKEN');
    await user.selectOptions(screen.getByLabelText('日志级别 (level)'), 'ERROR');
    await user.click(screen.getByRole('button', { name: '检索日志' }));

    await waitFor(() => {
      expect(searchSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          keyword: 'SHARD_FAIL_TOKEN',
          level: 'ERROR',
          page: 1,
          size: 50,
        }),
      );
    });

    const hitRow = await screen.findByTestId('log-search-hit-row');
    const mark = hitRow.querySelector('mark');
    expect(mark).not.toBeNull();
    expect(mark?.textContent).toBe('SHARD_FAIL_TOKEN');

    await user.click(hitRow);
    expect(await screen.findByTestId('location-probe')).toHaveTextContent(
      '/executions?executionId=exec-shard-hit-99&tab=logs&attempt=2&seq=17',
    );
  }, 15_000);

  it('从 URL 查询参数恢复筛选条件，支持从执行详情回退后保留检索上下文', async () => {
    const searchSpy = vi.spyOn(adminApi, 'searchLogs').mockResolvedValue({
      page: 1,
      size: 50,
      total: 0,
      items: [],
    });
    vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
      apiPrefix: '/ateng-job/api/v1',
      principal: {
        id: 'admin-1',
        displayName: '管理员',
        permissions: Object.values(JOB_PERMISSIONS),
      },
      roles: { console: true, scheduler: true, worker: true },
      tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
      capabilities: { logSearch: true, celExpression: false },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <MemoryRouter initialEntries={['/log-search?keyword=TIMEOUT&level=ERROR&definitionKey=order-sync']}>
            <Routes>
              <Route path="/log-search" element={<LogSearchPage />} />
            </Routes>
          </MemoryRouter>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    await waitFor(() => {
      expect(searchSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          keyword: 'TIMEOUT',
          level: 'ERROR',
          definitionKey: 'order-sync',
        }),
      );
    });
    expect(screen.getByLabelText('关键词 (keyword)')).toHaveValue('TIMEOUT');
    expect(screen.getByLabelText('日志级别 (level)')).toHaveValue('ERROR');
  });

  it('默认开启日志内容自动换行以防止长 JSON/URL 撑破表格，支持切换为单行横向滚动', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'searchLogs').mockResolvedValue({
      page: 1,
      size: 50,
      total: 1,
      items: [
        {
          executionId: 'exec-long-line-1',
          tenantId: 'default',
          definitionKey: 'http-probe',
          workerGroup: 'alpha',
          attempt: 1,
          seq: 1,
          level: 'INFO',
          loggedAt: 1735600000000,
          message: '{"status":"UP","url":"http://127.0.0.1:28083/actuator/health/liveness","components":{"livenessState":{"status":"UP"}}}',
        },
      ],
    });

    renderLogSearchApp({ logSearchCapability: true });

    const msgEl = await screen.findByTestId('log-search-hit-message');
    const toggle = screen.getByTestId('log-search-wrap-toggle');
    expect(toggle).toHaveAttribute('aria-pressed', 'true');
    expect(msgEl).toHaveClass('whitespace-pre-wrap', 'break-all');

    await user.click(toggle);
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(msgEl).toHaveClass('whitespace-pre');
    expect(msgEl).not.toHaveClass('break-all');
  });
});
