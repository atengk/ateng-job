/**
 * 控制台核心 UX 回归单测：覆盖 NodesPage / DefinitionsPage URL 双向同步（含关闭抽屉、清空筛选不回弹）
 * 以及顶栏全局 WorkerGroup 切换联动。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import { JOB_PERMISSIONS } from '../api/types';
import { ConsoleProvider } from '../context/ConsoleContext';
import { ConsoleShell } from '../layout/ConsoleShell';
import { OverviewPage } from './OverviewPage';
import { DefinitionsPage } from './DefinitionsPage';
import { NodesPage } from './NodesPage';
import { PaginationBar } from '../components/ui/PaginationBar';
import { QueryErrorBanner } from '../components/ui/TableStates';

function LocationProbe() {
  const loc = useLocation();
  return <div data-testid="loc-probe">{`${loc.pathname}${loc.search}`}</div>;
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

function mockBaseBootstrap() {
  vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
    apiPrefix: '/ateng-job/api/v1',
    serverTimeMs: 1798848000000,
    principal: {
      id: 'admin-1',
      displayName: '平台管理员',
      permissions: Object.values(JOB_PERMISSIONS),
    },
    roles: { console: true, scheduler: true, worker: true },
    tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
    capabilities: { logSearch: false, celExpression: false },
  });
}

describe('控制台 URL 双向同步、抽屉关闭不回弹与全局 WorkerGroup 联动', () => {
  it('NodesPage 从 ?nodeId 打开节点详情抽屉后可干净关闭且联动顶栏全局工作组', async () => {
    mockBaseBootstrap();
    const listNodesSpy = vi.spyOn(adminApi, 'listNodes').mockResolvedValue({
      page: 1,
      size: 20,
      total: 1,
      items: [
        {
          nodeId: 'order@host-1:8080',
          workerGroup: 'order',
          hostName: 'host-1',
          ipAddress: '10.0.0.1',
          rolesMask: 7,
          roles: ['SCHEDULER', 'WORKER', 'CONSOLE'],
          registeredHandlers: ['order.sync'],
          maxConcurrency: 8,
          activeCount: 1,
          status: 'ONLINE',
          transportMode: 'DIRECT_JDBC',
          startedAt: 1798844400000,
          lastHeartbeatAt: 1798847995000,
        },
      ],
    });
    vi.spyOn(adminApi, 'listHandlers').mockResolvedValue([
      {
        handlerName: 'order.sync',
        workerGroup: 'order',
        onlineNodeIds: ['order@host-1:8080'],
      },
      {
        handlerName: 'billing.settle',
        workerGroup: 'billing',
        onlineNodeIds: ['billing@host-1:8080'],
      },
    ]);
    vi.spyOn(adminApi, 'getOverviewMetrics').mockResolvedValue({
      fromMs: 1798761600000,
      toMs: 1798848000000,
      totalDefinitions: 1,
      enabledDefinitions: 1,
      disabledDefinitions: 0,
      unregisteredDefinitions: 0,
      pendingActive: 0,
      runningActive: 1,
      totalInWindow: 10,
      succeededInWindow: 10,
      failedInWindow: 0,
      cancelledInWindow: 0,
      discardedInWindow: 0,
      avgDurationMs: 120,
      onlineNodes: 1,
      offlineNodes: 0,
      totalNodeCapacity: 8,
      totalNodeActiveCount: 1,
      trend: [],
    });
    vi.spyOn(adminApi, 'getNodeDetail').mockResolvedValue({
      node: {
        nodeId: 'order@host-1:8080',
        workerGroup: 'order',
        hostName: 'host-1',
        ipAddress: '10.0.0.1',
        rolesMask: 7,
        roles: ['SCHEDULER', 'WORKER', 'CONSOLE'],
        registeredHandlers: ['order.sync'],
        maxConcurrency: 8,
        activeCount: 1,
        status: 'ONLINE',
        transportMode: 'DIRECT_JDBC',
        startedAt: 1798844400000,
        lastHeartbeatAt: 1798847995000,
      },
      serverTimeMs: 1798848000000,
      activeExecutions: [],
      recentExecutions: [],
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <MemoryRouter initialEntries={['/nodes?nodeId=order%40host-1%3A8080']}>
            <ConsoleShell>
              <LocationProbe />
              <Routes>
                <Route path="/nodes" element={<NodesPage />} />
              </Routes>
            </ConsoleShell>
          </MemoryRouter>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // 1. 深链自动打开节点详情抽屉
    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    // 2. 点击关闭后抽屉消失且 URL 不再残留 nodeId（不发生回弹重开）
    fireEvent.click(screen.getByRole('button', { name: '关闭弹窗' }));
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    });
    await waitFor(() => {
      expect(screen.getByTestId('loc-probe').textContent).not.toContain('nodeId=');
    });

    // 3. 顶栏切换全局工作组为 billing，自动联动列表查询与 URL
    const globalGroupSelect = await screen.findByLabelText('全局工作组视角');
    await waitFor(() => {
      expect(globalGroupSelect.querySelector('option[value="billing"]')).not.toBeNull();
    });
    fireEvent.change(globalGroupSelect, { target: { value: 'billing' } });
    await waitFor(() => {
      expect(listNodesSpy).toHaveBeenCalledWith(
        expect.objectContaining({ workerGroup: 'billing' }),
      );
    });
  });

  it('DefinitionsPage 从 ?inspect&health=orphan 进入后可正常关闭抽屉并清空健康筛选', async () => {
    mockBaseBootstrap();
    vi.spyOn(adminApi, 'listNodes').mockResolvedValue({ page: 1, size: 100, total: 0, items: [] });
    vi.spyOn(adminApi, 'listHandlers').mockResolvedValue([]);
    const defItem = {
      id: 'def-1',
      tenantId: 'default',
      definitionKey: 'order-reconcile',
      displayName: '订单对账',
      handlerName: 'order.reconcile',
      workerGroup: 'order',
      triggerType: 'CRON' as const,
      executionMode: 'CLUSTER' as const,
      cronExpression: '0 0 2 * * ?',
      zoneId: 'Asia/Shanghai',
      enabled: true,
      handlerRegistered: false,
      onlineWorkerCount: 0,
      runningCount: 0,
      consecutiveFailures: 0,
      version: 1,
    };
    vi.spyOn(adminApi, 'listDefinitions').mockResolvedValue({
      page: 1,
      size: 20,
      total: 1,
      items: [defItem],
    });
    vi.spyOn(adminApi, 'getDefinition').mockResolvedValue(defItem);
    vi.spyOn(adminApi, 'listExecutions').mockResolvedValue({ page: 1, size: 10, total: 0, items: [] });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <MemoryRouter initialEntries={['/definitions?inspect=order-reconcile&health=orphan']}>
            <LocationProbe />
            <Routes>
              <Route path="/definitions" element={<DefinitionsPage />} />
            </Routes>
          </MemoryRouter>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // 1. 深链自动打开任务详情抽屉
    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    // 2. 点击关闭抽屉，验证彻底关闭且 URL 清除 inspect
    fireEvent.click(screen.getByRole('button', { name: '关闭弹窗' }));
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    });
    await waitFor(() => {
      expect(screen.getByTestId('loc-probe').textContent).not.toContain('inspect=');
    });

    // 3. 将健康筛选从「处理器未注册」切回「全部健康状态」，验证不再回弹为 orphan
    const healthSelect = screen.getByLabelText('健康度筛选');
    expect(healthSelect).toHaveValue('orphan');
    fireEvent.change(healthSelect, { target: { value: '' } });
    await waitFor(() => {
      expect(healthSelect).toHaveValue('');
      expect(screen.getByTestId('loc-probe').textContent).not.toContain('health=');
    });
  });

  it('OverviewPage 正确从 URL ?buckets=48 恢复分桶，且异常焦点接口报错时给出错误恢复重试而非假健康提示', async () => {
    mockBaseBootstrap();
    const metricsSpy = vi.spyOn(adminApi, 'getOverviewMetrics').mockResolvedValue({
      fromMs: 1798761600000,
      toMs: 1798848000000,
      totalDefinitions: 1,
      enabledDefinitions: 1,
      disabledDefinitions: 0,
      unregisteredDefinitions: 0,
      pendingActive: 0,
      runningActive: 0,
      totalInWindow: 0,
      succeededInWindow: 0,
      failedInWindow: 0,
      cancelledInWindow: 0,
      discardedInWindow: 0,
      avgDurationMs: 0,
      onlineNodes: 1,
      offlineNodes: 0,
      totalNodeCapacity: 8,
      totalNodeActiveCount: 0,
      trend: [],
    });
    const failedExecSpy = vi
      .spyOn(adminApi, 'listExecutions')
      .mockRejectedValueOnce(new Error('模拟后端查询超时'))
      .mockResolvedValue({ page: 1, size: 6, total: 0, items: [] });
    vi.spyOn(adminApi, 'listDefinitions').mockResolvedValue({
      page: 1,
      size: 100,
      total: 0,
      items: [],
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <MemoryRouter initialEntries={['/overview?buckets=48']}>
            <Routes>
              <Route path="/overview" element={<OverviewPage />} />
            </Routes>
          </MemoryRouter>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // 1. 分桶下拉框正确恢复为 48 桶并携带 buckets=48 请求后端
    const bucketSelect = await screen.findByLabelText('分桶');
    expect(bucketSelect).toHaveValue('48');
    await waitFor(() => {
      expect(metricsSpy).toHaveBeenCalledWith(expect.objectContaining({ buckets: 48 }));
    });

    // 2. 最近失败执行报错时显示告警与重试按钮，不误报“近期暂无失败执行”
    expect(await screen.findByText(/加载最近失败记录失败/)).toBeInTheDocument();
    expect(screen.queryByText('近期暂无失败执行')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    await waitFor(() => {
      expect(failedExecSpy).toHaveBeenCalledTimes(2);
    });
    expect(await screen.findByText('近期暂无失败执行')).toBeInTheDocument();
  });

  it('PaginationBar 支持独立圆角卡片/嵌入模式切换与多页紧凑页码直跳，QueryErrorBanner 支持一键重试', () => {
    const onPageChange = vi.fn();
    const { rerender } = render(
      <PaginationBar page={5} size={20} total={240} onPageChange={onPageChange} />,
    );

    const nav = screen.getByRole('navigation', { name: '分页导航' });
    expect(nav.className).toContain('console-card');
    expect(nav.className).toContain('rounded-2xl');

    const currentBtn = screen.getByRole('button', { name: '第 5 页' });
    expect(currentBtn).toHaveAttribute('aria-current', 'page');

    fireEvent.click(screen.getByRole('button', { name: '第 12 页' }));
    expect(onPageChange).toHaveBeenCalledWith(12);

    rerender(<PaginationBar embedded page={1} size={20} total={40} onPageChange={onPageChange} />);
    expect(screen.getByRole('navigation', { name: '分页导航' }).className).not.toContain('rounded-2xl');

    const onRetry = vi.fn();
    render(<QueryErrorBanner title="加载失败" error={new Error('网络断开')} onRetry={onRetry} />);
    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(onRetry).toHaveBeenCalledTimes(1);
  });
});
