/**
 * ShardingShardsPanel 组件单测：验证百分比进度条、状态筛选与分页、单分片钻取回调、
 * 权限受控的「续跑失败分片」按钮显隐以及派发续跑回调。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../../api/client';
import { JOB_PERMISSIONS } from '../../api/types';
import { ConsoleProvider } from '../../context/ConsoleContext';
import { ShardingShardsPanel } from './ShardingShardsPanel';

function renderPanel(props: {
  parentStatus?: 'RUNNING' | 'FAILED' | 'SUCCEEDED' | 'CANCELLED';
  canTrigger?: boolean;
  canReadLog?: boolean;
  onSelectExecution?: (id: string, tab: 'context' | 'logs') => void;
  onResumedParent?: (id: string) => void;
}) {
  vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
    apiPrefix: '/ateng-job/api/v1',
    principal: { id: 'u1', displayName: '测试用户', permissions: Object.values(JOB_PERMISSIONS) },
    roles: { console: true, scheduler: true, worker: true },
    tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
  });

  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });

  return render(
    <QueryClientProvider client={qc}>
      <ConsoleProvider>
        <ShardingShardsPanel
          parentExecutionId="shard-parent-1"
          parentStatus={props.parentStatus ?? 'FAILED'}
          canTrigger={props.canTrigger ?? true}
          canReadLog={props.canReadLog ?? true}
          onSelectExecution={props.onSelectExecution ?? vi.fn()}
          onResumedParent={props.onResumedParent ?? vi.fn()}
        />
      </ConsoleProvider>
    </QueryClientProvider>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('ShardingShardsPanel 动态切片分片监控与续跑闭环', () => {
  it('展示实时百分比进度条、按状态筛选并支持分片钻取与一键续跑失败分片', async () => {
    const user = userEvent.setup();
    const onSelectExecution = vi.fn();
    const onResumedParent = vi.fn();

    const listSpy = vi.spyOn(adminApi, 'listExecutionShards').mockImplementation(async (_id, params) => {
      if (params?.status === 'FAILED') {
        return {
          parentExecutionId: 'shard-parent-1',
          parentStatus: 'FAILED',
          parentExecutionKind: 'SHARD_PARENT',
          totalShards: 4,
          succeeded: 3,
          failed: 1,
          running: 0,
          pending: 0,
          cancelled: 0,
          discarded: 0,
          completed: 4,
          progressPercent: 100,
          page: 1,
          size: 10,
          total: 1,
          items: [
            {
              id: 'shard-task-2',
              executionKind: 'SHARD_TASK',
              shardIndex: 2,
              shardTotal: 4,
              status: 'FAILED',
              errorCode: 'SHARD_IO',
              errorMessage: '分片 #2 下游超时',
            },
          ],
        };
      }
      return {
        parentExecutionId: 'shard-parent-1',
        parentStatus: 'FAILED',
        parentExecutionKind: 'SHARD_PARENT',
        totalShards: 4,
        succeeded: 3,
        failed: 1,
        running: 0,
        pending: 0,
        cancelled: 0,
        discarded: 0,
        completed: 4,
        progressPercent: 100,
        page: 1,
        size: 10,
        total: 4,
        items: [
          {
            id: 'shard-task-0',
            executionKind: 'SHARD_TASK',
            shardIndex: 0,
            shardTotal: 4,
            status: 'SUCCEEDED',
            outputJson: '{"processed":120}',
          },
          {
            id: 'shard-task-2',
            executionKind: 'SHARD_TASK',
            shardIndex: 2,
            shardTotal: 4,
            status: 'FAILED',
            errorCode: 'SHARD_IO',
            errorMessage: '分片 #2 下游超时',
          },
        ],
      };
    });

    const resumeSpy = vi.spyOn(adminApi, 'resumeFailedShards').mockResolvedValue({
      sourceExecutionId: 'shard-parent-1',
      execution: {
        id: 'shard-parent-2',
        executionKind: 'SHARD_PARENT',
        status: 'PENDING',
        resumedFromExecutionId: 'shard-parent-1',
      },
    });

    renderPanel({ parentStatus: 'FAILED', canTrigger: true, onSelectExecution, onResumedParent });

    expect(await screen.findByTestId('sharding-progress')).toHaveTextContent('已完成 4 / 4 分片');
    expect(screen.getByTestId('sharding-progress-percent')).toHaveTextContent('100%');
    // 分段堆叠进度条同时渲染成功（绿）与失败（红）比例分段
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '100');
    expect(screen.getByTestId('sharding-seg-succeeded')).toHaveStyle({ width: '75%' });
    expect(screen.getByTestId('sharding-seg-failed')).toHaveStyle({ width: '25%' });
    // 索引展示清晰区分 0-based 索引与总片数，支持内联展开 output_json 预览
    expect(screen.getByTestId('shard-row-0')).toHaveTextContent('索引 0 / 共 4 片');
    expect(screen.getByTestId('shard-row-0')).toHaveTextContent('output_json');
    await user.click(screen.getByRole('button', { name: '展开 output_json 预览' }));
    expect(screen.getByTestId('shard-row-0')).toHaveTextContent('"processed": 120');

    // 点击分片日志与详情钻取
    await user.click(screen.getByRole('button', { name: '查看分片 #0 实时日志' }));
    expect(onSelectExecution).toHaveBeenCalledWith('shard-task-0', 'logs');

    // 按 FAILED 状态筛选
    await user.selectOptions(screen.getByLabelText('分片状态'), 'FAILED');
    await waitFor(() => {
      expect(listSpy).toHaveBeenCalledWith('shard-parent-1', { status: 'FAILED', page: 1, size: 10 });
    });
    expect(screen.queryByTestId('shard-row-0')).not.toBeInTheDocument();
    expect(screen.getByTestId('shard-row-2')).toHaveTextContent('分片 #2 下游超时');

    // 一键续跑失败分片
    await user.click(screen.getByTestId('resume-failed-shards-btn'));
    await waitFor(() => {
      expect(resumeSpy).toHaveBeenCalledWith('shard-parent-1', {});
      expect(onResumedParent).toHaveBeenCalledWith('shard-parent-2');
    });
  });

  it('缺少 execution:trigger 权限或非失败/取消终态时隐藏续跑失败分片按钮', async () => {
    vi.spyOn(adminApi, 'listExecutionShards').mockResolvedValue({
      parentExecutionId: 'shard-parent-1',
      parentStatus: 'FAILED',
      parentExecutionKind: 'SHARD_PARENT',
      totalShards: 2,
      succeeded: 1,
      failed: 1,
      completed: 2,
      progressPercent: 100,
      page: 1,
      size: 10,
      total: 2,
      items: [],
    });

    const { unmount } = renderPanel({ parentStatus: 'FAILED', canTrigger: false });
    await screen.findByTestId('sharding-progress');
    expect(screen.queryByTestId('resume-failed-shards-btn')).not.toBeInTheDocument();
    unmount();

    renderPanel({ parentStatus: 'SUCCEEDED', canTrigger: true });
    await screen.findByTestId('sharding-progress');
    expect(screen.queryByTestId('resume-failed-shards-btn')).not.toBeInTheDocument();
  });

  it('父实例由 RUNNING 收敛至 SUCCEEDED 时自动补拉最终分片快照', async () => {
    vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
      apiPrefix: '/ateng-job/api/v1',
      principal: { id: 'u1', displayName: '测试用户', permissions: Object.values(JOB_PERMISSIONS) },
      roles: { console: true, scheduler: true, worker: true },
      tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
    });

    const listSpy = vi
      .spyOn(adminApi, 'listExecutionShards')
      .mockResolvedValueOnce({
        parentExecutionId: 'shard-parent-live',
        parentStatus: 'RUNNING',
        parentExecutionKind: 'SHARD_PARENT',
        totalShards: 2,
        succeeded: 1,
        running: 1,
        completed: 1,
        progressPercent: 50,
        page: 1,
        size: 10,
        total: 2,
        items: [],
      })
      .mockResolvedValueOnce({
        parentExecutionId: 'shard-parent-live',
        parentStatus: 'SUCCEEDED',
        parentExecutionKind: 'SHARD_PARENT',
        totalShards: 2,
        succeeded: 2,
        running: 0,
        completed: 2,
        progressPercent: 100,
        page: 1,
        size: 10,
        total: 2,
        items: [],
      });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const { rerender } = render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <ShardingShardsPanel
            parentExecutionId="shard-parent-live"
            parentStatus="RUNNING"
            canTrigger
            canReadLog
            onSelectExecution={vi.fn()}
            onResumedParent={vi.fn()}
          />
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    expect(await screen.findByTestId('sharding-progress-percent')).toHaveTextContent('50%');

    rerender(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <ShardingShardsPanel
            parentExecutionId="shard-parent-live"
            parentStatus="SUCCEEDED"
            canTrigger
            canReadLog
            onSelectExecution={vi.fn()}
            onResumedParent={vi.fn()}
          />
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    await waitFor(() => {
      expect(listSpy).toHaveBeenCalledTimes(2);
      expect(screen.getByTestId('sharding-progress-percent')).toHaveTextContent('100%');
    });
  });

  it('区分复用快照分片（复用快照徽标并直达原分片日志）与真实补跑分片（补跑徽标）', async () => {
    const user = userEvent.setup();
    const onSelectExecution = vi.fn();
    vi.spyOn(adminApi, 'listExecutionShards').mockResolvedValue({
      parentExecutionId: 'shard-parent-resumed',
      parentStatus: 'SUCCEEDED',
      parentExecutionKind: 'SHARD_PARENT',
      resumedFromExecutionId: 'shard-parent-orig',
      totalShards: 2,
      succeeded: 2,
      failed: 0,
      running: 0,
      pending: 0,
      cancelled: 0,
      discarded: 0,
      completed: 2,
      progressPercent: 100,
      page: 1,
      size: 10,
      total: 2,
      items: [
        {
          id: 'shard-reused-0',
          executionKind: 'SHARD_TASK',
          shardIndex: 0,
          shardTotal: 2,
          status: 'SUCCEEDED',
          resumedFromExecutionId: 'shard-orig-0',
          reusedSnapshot: true,
          outputJson: '{"reused":true}',
        },
        {
          id: 'shard-retried-1',
          executionKind: 'SHARD_TASK',
          shardIndex: 1,
          shardTotal: 2,
          status: 'SUCCEEDED',
          resumedFromExecutionId: 'shard-orig-1',
          reusedSnapshot: false,
          outputJson: '{"retried":true}',
        },
      ],
    });

    renderPanel({ parentStatus: 'SUCCEEDED', canTrigger: true, onSelectExecution });

    expect(await screen.findByTestId('shard-row-0')).toHaveTextContent('复用快照');
    expect(screen.getByTestId('shard-row-1')).toHaveTextContent('补跑');
    // 面板头部不再重复渲染「续跑自」按钮（由详情抽屉顶部统一提供「溯源原父实例」）
    expect(screen.queryByText(/续跑自/)).not.toBeInTheDocument();

    // 点击复用快照分片的日志按钮直达来源原分片日志
    await user.click(screen.getByRole('button', { name: '查看分片 #0 实时日志' }));
    expect(onSelectExecution).toHaveBeenCalledWith('shard-orig-0', 'logs');

    // 点击补跑分片的日志按钮查看当前新分片日志
    await user.click(screen.getByRole('button', { name: '查看分片 #1 实时日志' }));
    expect(onSelectExecution).toHaveBeenCalledWith('shard-retried-1', 'logs');
  });
});
