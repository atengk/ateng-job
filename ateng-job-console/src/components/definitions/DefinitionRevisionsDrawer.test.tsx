/**
 * DefinitionRevisionsDrawer 组件渲染单测：验证字段级 Diff 高亮 DOM、筛选态下最新修订号防误回滚、
 * 只读权限裁剪以及回滚 409 版本冲突提示。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AdminApiError, adminApi } from '../../api/client';
import { JOB_PERMISSIONS, type JobDefinitionResponse } from '../../api/types';
import { ConsoleProvider } from '../../context/ConsoleContext';
import { DefinitionRevisionsDrawer } from './DefinitionRevisionsDrawer';

const SAMPLE_DEF: JobDefinitionResponse = {
  id: 'def-1',
  tenantId: 'default',
  definitionKey: 'order-dispatch',
  displayName: '订单派发',
  workerGroup: 'default',
  handlerName: 'order-dispatch',
  executionMode: 'CLUSTER',
  triggerType: 'CRON',
  enabled: true,
  version: 2,
};

function renderWithProviders(
  permissions: string[],
  onRolledBack = vi.fn(),
) {
  vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
    apiPrefix: '/ateng-job/api/v1',
    principal: { id: 'u1', displayName: '测试用户', permissions },
    roles: { console: true, scheduler: true, worker: true },
    tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
  });

  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });

  return render(
    <QueryClientProvider client={qc}>
      <ConsoleProvider>
        <DefinitionRevisionsDrawer
          target={SAMPLE_DEF}
          onOpenChange={vi.fn()}
          onRolledBack={onRolledBack}
        />
      </ConsoleProvider>
    </QueryClientProvider>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('DefinitionRevisionsDrawer 变更历史 Diff 渲染与权限边界', () => {
  it('正确渲染增/删/改字段 Diff，且按动作筛选时仍保持最新版本不可回滚', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getDefinition').mockResolvedValue(SAMPLE_DEF);
    vi.spyOn(adminApi, 'listDefinitionRevisions').mockImplementation(async (_key, params) => {
      if (params?.size === 1) {
        return {
          page: 1,
          size: 1,
          total: 2,
          items: [{ id: 'r2', revisionNo: 2, action: 'UPDATE', operator: 'alice', createdAt: 1700000002000 }],
        };
      }
      if (params?.action === 'UPDATE') {
        return {
          page: 1,
          size: 20,
          total: 1,
          items: [
            {
              id: 'r2',
              revisionNo: 2,
              action: 'UPDATE',
              operator: 'alice',
              reason: '绑定日历并调整模式',
              createdAt: 1700000002000,
              diff: [
                { field: 'executionMode', before: 'CLUSTER', after: 'BROADCAST' },
                { field: 'calendarKey', before: undefined, after: 'cn-2026' },
                { field: 'description', before: '旧说明', after: undefined },
              ],
            },
          ],
        };
      }
      return {
        page: 1,
        size: 20,
        total: 2,
        items: [
          {
            id: 'r2',
            revisionNo: 2,
            action: 'UPDATE',
            operator: 'alice',
            reason: '绑定日历并调整模式',
            createdAt: 1700000002000,
            diff: [
              { field: 'executionMode', before: 'CLUSTER', after: 'BROADCAST' },
              { field: 'calendarKey', before: undefined, after: 'cn-2026' },
              { field: 'description', before: '旧说明', after: undefined },
            ],
          },
          {
            id: 'r1',
            revisionNo: 1,
            action: 'CREATE',
            operator: 'bob',
            createdAt: 1700000001000,
            diff: [],
          },
        ],
      };
    });

    renderWithProviders([JOB_PERMISSIONS.READ, JOB_PERMISSIONS.DEFINITION_WRITE]);

    expect(await screen.findByTestId('revision-diff-2-executionMode')).toHaveTextContent('BROADCAST');
    expect(screen.getByTestId('revision-diff-2-calendarKey')).toHaveTextContent('新增');
    expect(screen.getByTestId('revision-diff-2-description')).toHaveTextContent('清空');
    // 最新版本 #2 标为「当前版本」且仅 #1 有回滚按钮
    expect(screen.getByTestId('revision-item-2')).toHaveTextContent('当前版本');
    expect(screen.queryByRole('button', { name: '回滚至版本 #2' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: '回滚至版本 #1' })).toBeInTheDocument();

    // 切换动作筛选为 UPDATE：#2 依然识别为最新版本，绝不误露出回滚按钮
    await user.selectOptions(screen.getByLabelText('变更动作'), 'UPDATE');
    await waitFor(() => {
      expect(screen.queryByTestId('revision-item-1')).not.toBeInTheDocument();
    });
    expect(screen.getByTestId('revision-item-2')).toHaveTextContent('当前版本');
    expect(screen.queryByRole('button', { name: '回滚至版本 #2' })).not.toBeInTheDocument();
  });

  it('只读主体隐藏全部回滚按钮，遇 409 版本冲突给出清晰中文告警', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getDefinition').mockResolvedValue(SAMPLE_DEF);
    vi.spyOn(adminApi, 'listDefinitionRevisions').mockResolvedValue({
      page: 1,
      size: 20,
      total: 2,
      items: [
        { id: 'r2', revisionNo: 2, action: 'UPDATE', operator: 'alice', createdAt: 1700000002000, diff: [] },
        { id: 'r1', revisionNo: 1, action: 'CREATE', operator: 'bob', createdAt: 1700000001000, diff: [] },
      ],
    });

    const { unmount } = renderWithProviders([JOB_PERMISSIONS.READ]);
    await screen.findByTestId('revision-item-1');
    expect(screen.queryByRole('button', { name: /回滚至版本/ })).not.toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('ateng-job:definition:write');
    unmount();

    vi.spyOn(adminApi, 'rollbackDefinition').mockRejectedValue(
      new AdminApiError(409, 'version mismatch', {
        code: 'OPTIMISTIC_LOCK_CONFLICT',
        status: 409,
        detail: 'version mismatch',
      }),
    );
    renderWithProviders([JOB_PERMISSIONS.READ, JOB_PERMISSIONS.DEFINITION_WRITE]);
    await user.click(await screen.findByRole('button', { name: '回滚至版本 #1' }));
    await user.click(screen.getByRole('button', { name: '确认回滚' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('乐观锁版本冲突');
  });
});
