/**
 * ExecutionDetailDrawer HttpJob 重跑权限单测：验证仅持 ateng-job:execution:trigger（无 definition:write）
 * 重跑 ateng.http 执行实例时，覆盖入参区以 readOnly 呈现原快照并附权限说明，提交重跑时省略 params 字段。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../../api/client';
import { JOB_PERMISSIONS } from '../../api/types';
import { ConsoleProvider } from '../../context/ConsoleContext';
import { ExecutionDetailDrawer } from './ExecutionDetailDrawer';

afterEach(() => {
  vi.restoreAllMocks();
});

describe('ExecutionDetailDrawer HttpJob 低权重跑参数锁定', () => {
  it('缺少 definition:write 时重跑 ateng.http 仅允许只读查看快照且提交省略 params', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
      apiPrefix: '/ateng-job/api/v1',
      principal: {
        id: 'ops-1',
        displayName: '值班员',
        permissions: [JOB_PERMISSIONS.READ, JOB_PERMISSIONS.EXECUTION_TRIGGER],
      },
      roles: { console: true, scheduler: true, worker: true },
      tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
    });
    vi.spyOn(adminApi, 'getExecution').mockResolvedValue({
      id: 'exec-http-1',
      tenantId: 'default',
      definitionKey: 'erp-http-sync',
      workerGroup: 'http-egress',
      handlerName: 'ateng.http',
      executionKind: 'STANDARD',
      status: 'FAILED',
      triggerSource: 'MANUAL',
      attempt: 1,
      paramsSnapshot: JSON.stringify({
        url: 'https://erp.example.com/sync',
        headers: { Authorization: 'Bearer ${ATENG_JOB_HTTP_SECRET_ERP}' },
      }),
    });
    const rerunSpy = vi.spyOn(adminApi, 'rerunExecution').mockResolvedValue({
      sourceExecutionId: 'exec-http-1',
      execution: {
        id: 'exec-http-2',
        definitionKey: 'erp-http-sync',
        status: 'PENDING',
      },
    });

    const qc = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });

    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <ExecutionDetailDrawer
            executionId="exec-http-1"
            onOpenChange={vi.fn()}
            onSelectExecution={vi.fn()}
          />
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    const openRerunBtn = await screen.findByRole('button', { name: '自定义重跑' });
    await user.click(openRerunBtn);

    const lockNote = await screen.findByRole('note');
    expect(lockNote).toHaveTextContent('ateng-job:definition:write');

    const paramsArea = screen.getByLabelText(/原执行入参快照（只读）|覆盖入参 JSON/) as HTMLTextAreaElement;
    expect(paramsArea).toHaveAttribute('readonly');
    expect(paramsArea.value).toContain('ATENG_JOB_HTTP_SECRET_ERP');

    await user.click(screen.getByRole('button', { name: '确认派生重跑' }));

    await waitFor(() => {
      expect(rerunSpy).toHaveBeenCalledTimes(1);
    });
    expect(rerunSpy).toHaveBeenCalledWith('exec-http-1', {
      params: undefined,
      delayMs: undefined,
      bizKey: undefined,
    });
  });
});
