/**
 * 执行历史轻量列表页（后续切片将补齐精确到秒时间窗、抽屉详情与原生 SSE 虚拟日志终端）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useQuery } from '@tanstack/react-query';
import { adminApi } from '../api/client';
import { Badge } from '../components/ui/Badge';
import { formatEpochMs } from '../utils/format';

export function ExecutionsPage() {
  const execQuery = useQuery({
    queryKey: ['executions', 1, 20],
    queryFn: () => adminApi.listExecutions(1, 20),
  });

  if (execQuery.isLoading) {
    return <p className="text-sm text-[var(--text-secondary)]">正在加载执行历史...</p>;
  }
  if (execQuery.isError) {
    return (
      <div role="alert" className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300">
        加载执行历史失败：{execQuery.error instanceof Error ? execQuery.error.message : '未知错误'}
      </div>
    );
  }

  const items = execQuery.data?.items ?? [];
  return (
    <div
      tabIndex={0}
      role="region"
      aria-label="执行历史列表"
      className="overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]"
    >
      <table className="w-full border-separate border-spacing-0 text-left text-sm">
        <thead className="sticky top-0 bg-[var(--surface-elevated)] text-xs text-[var(--text-secondary)]">
          <tr>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">执行 ID</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">定义键</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">状态</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">来源</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">计划触发</th>
          </tr>
        </thead>
        <tbody>
          {items.length === 0 ? (
            <tr>
              <td colSpan={5} className="px-4 py-12 text-center text-sm text-[var(--text-muted)]">
                暂无执行记录
              </td>
            </tr>
          ) : (
            items.map((exec) => (
              <tr key={exec.id} className="hover:bg-[var(--surface-hover)]/45">
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs">{exec.id}</td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs">{exec.definitionKey}</td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3">
                  <Badge tone={exec.status === 'SUCCEEDED' ? 'ok' : exec.status === 'FAILED' ? 'danger' : 'info'}>
                    {exec.status}
                  </Badge>
                </td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 text-xs text-[var(--text-secondary)]">{exec.triggerSource}</td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs text-[var(--text-secondary)]">
                  {formatEpochMs(exec.scheduledAt)}
                </td>
              </tr>
            ))
          )}
        </tbody>
      </table>
    </div>
  );
}
