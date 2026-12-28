/**
 * 集群 WorkerNode 存活与负载轻量视图。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useQuery } from '@tanstack/react-query';
import { adminApi } from '../api/client';
import { Badge } from '../components/ui/Badge';
import { formatEpochMs } from '../utils/format';

export function NodesPage() {
  const nodesQuery = useQuery({
    queryKey: ['nodes'],
    queryFn: () => adminApi.listNodes(1, 50),
  });

  if (nodesQuery.isLoading) {
    return <p className="text-sm text-[var(--text-secondary)]">正在加载集群节点...</p>;
  }
  if (nodesQuery.isError) {
    return (
      <div role="alert" className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300">
        加载节点列表失败：{nodesQuery.error instanceof Error ? nodesQuery.error.message : '未知错误'}
      </div>
    );
  }

  const items = nodesQuery.data?.items ?? [];
  return (
    <div
      tabIndex={0}
      role="region"
      aria-label="集群节点列表"
      className="overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]"
    >
      <table className="w-full border-separate border-spacing-0 text-left text-sm">
        <thead className="sticky top-0 bg-[var(--surface-elevated)] text-xs text-[var(--text-secondary)]">
          <tr>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">节点 ID</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">工作组</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">状态</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">负载</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-4 py-3">最后心跳</th>
          </tr>
        </thead>
        <tbody>
          {items.length === 0 ? (
            <tr>
              <td colSpan={5} className="px-4 py-12 text-center text-sm text-[var(--text-muted)]">
                暂无在线节点
              </td>
            </tr>
          ) : (
            items.map((node) => (
              <tr key={node.nodeId} className="hover:bg-[var(--surface-hover)]/45">
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs">{node.nodeId}</td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs">{node.workerGroup}</td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3">
                  <Badge tone={node.status === 'ONLINE' ? 'ok' : 'danger'}>{node.status}</Badge>
                </td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs">
                  {node.activeCount ?? 0} / {node.maxConcurrency ?? 0}
                </td>
                <td className="border-b border-[var(--border-subtle)] px-4 py-3 font-mono-tabular text-xs text-[var(--text-secondary)]">
                  {formatEpochMs(node.lastHeartbeatAt)}
                </td>
              </tr>
            ))
          )}
        </tbody>
      </table>
    </div>
  );
}
