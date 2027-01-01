/**
 * TriggerDefinitionDialog HttpJob 权限交互单测：验证仅持 ateng-job:execution:trigger（缺少
 * ateng-job:definition:write）时触发 ateng.http 锁定参数区为只读并在提交时省略 params；
 * 具备 definition:write 权限或触发普通任务时保留参数覆写能力。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../../api/client';
import { JOB_PERMISSIONS, type JobDefinitionResponse } from '../../api/types';
import { ConsoleProvider } from '../../context/ConsoleContext';
import { TriggerDefinitionDialog } from './TriggerDefinitionDialog';

const HTTP_DEF: JobDefinitionResponse = {
  id: 'def-http-1',
  tenantId: 'default',
  definitionKey: 'erp-http-sync',
  displayName: 'ERP 回调同步',
  workerGroup: 'http-egress',
  handlerName: 'ateng.http',
  executionMode: 'CLUSTER',
  triggerType: 'MANUAL',
  defaultParams: JSON.stringify({
    url: 'https://erp.example.com/sync',
    method: 'POST',
    headers: { Authorization: 'Bearer ${ATENG_JOB_HTTP_SECRET_ERP}' },
  }),
  enabled: true,
  version: 1,
};

function renderDialog(target: JobDefinitionResponse, permissions: string[]) {
  vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
    apiPrefix: '/ateng-job/api/v1',
    principal: { id: 'ops-1', displayName: '值班员', permissions },
    roles: { console: true, scheduler: true, worker: true },
    tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
  });
  vi.spyOn(adminApi, 'getDefinitionSchema').mockResolvedValue({
    definitionKey: target.definitionKey,
    handlerName: target.handlerName,
    paramsSchema: JSON.stringify({
      type: 'object',
      properties: {
        url: { type: 'string' },
        method: { type: 'string' },
      },
    }),
    defaultParams: target.defaultParams,
  });

  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });

  return render(
    <QueryClientProvider client={qc}>
      <ConsoleProvider>
        <TriggerDefinitionDialog
          target={target}
          onOpenChange={vi.fn()}
          onTriggered={vi.fn()}
        />
      </ConsoleProvider>
    </QueryClientProvider>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('TriggerDefinitionDialog HttpJob 低权触发参数锁定', () => {
  it('仅持 execution:trigger 触发 ateng.http 时展示只读默认参数并在提交时省略 params', async () => {
    const user = userEvent.setup();
    const triggerSpy = vi.spyOn(adminApi, 'triggerDefinition').mockResolvedValue({
      id: 'exec-http-99',
      definitionKey: HTTP_DEF.definitionKey,
      status: 'PENDING',
      triggerSource: 'MANUAL',
      attempt: 1,
    });
    vi.spyOn(adminApi, 'getExecution').mockResolvedValue({
      id: 'exec-http-99',
      definitionKey: HTTP_DEF.definitionKey,
      status: 'SUCCEEDED',
      triggerSource: 'MANUAL',
      attempt: 1,
    });

    renderDialog(HTTP_DEF, [JOB_PERMISSIONS.READ, JOB_PERMISSIONS.EXECUTION_TRIGGER]);

    const lockNote = await screen.findByRole('note');
    expect(lockNote).toHaveTextContent('ateng-job:definition:write');

    const readonlyField = screen.getByLabelText(/默认请求参数（只读）/) as HTMLTextAreaElement;
    expect(readonlyField).toHaveAttribute('readonly');
    expect(readonlyField.value).toContain('ATENG_JOB_HTTP_SECRET_ERP');

    await user.click(screen.getByRole('button', { name: '确认触发' }));

    await waitFor(() => {
      expect(triggerSpy).toHaveBeenCalledTimes(1);
    });
    expect(triggerSpy).toHaveBeenCalledWith(HTTP_DEF.definitionKey, {
      params: undefined,
      bizKey: undefined,
      delayMs: undefined,
      conflictPolicy: undefined,
    });
  });

  it('同时具备 definition:write 权限时允许通过动态表单编辑并提交 params', async () => {
    const user = userEvent.setup();
    const triggerSpy = vi.spyOn(adminApi, 'triggerDefinition').mockResolvedValue({
      id: 'exec-http-100',
      definitionKey: HTTP_DEF.definitionKey,
      status: 'SUCCEEDED',
      triggerSource: 'MANUAL',
      attempt: 1,
    });
    vi.spyOn(adminApi, 'getExecution').mockResolvedValue({
      id: 'exec-http-100',
      definitionKey: HTTP_DEF.definitionKey,
      status: 'SUCCEEDED',
      triggerSource: 'MANUAL',
      attempt: 1,
    });

    renderDialog(HTTP_DEF, [
      JOB_PERMISSIONS.READ,
      JOB_PERMISSIONS.EXECUTION_TRIGGER,
      JOB_PERMISSIONS.DEFINITION_WRITE,
    ]);

    await screen.findByRole('tablist', { name: '参数编辑模式' });
    expect(screen.queryByLabelText(/默认请求参数（只读）/)).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '确认触发' }));
    await waitFor(() => {
      expect(triggerSpy).toHaveBeenCalledTimes(1);
    });
    expect(triggerSpy.mock.calls[0]?.[1]?.params).toBeDefined();
  });
});
