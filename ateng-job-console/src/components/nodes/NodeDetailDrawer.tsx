/**
 * WorkerNode 节点详细信息与在途/近期执行排障抽屉：
 * 展示完整可复制节点标识、离线原因（优雅停机 / 心跳超时）、运行环境元数据（应用名/版本/端口/PID/JDK/虚拟线程）、
 * 服务端时钟校准心跳与槽位占用，以及可检索的全量已注册 JobHandler、当前在途任务与近期执行记录。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { useEffect, useId, useMemo, useState } from 'react';
import { useNavigate } from 'react-router';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  ArrowUpRight,
  Check,
  Copy,
  Cpu,
  Database,
  Eye,
  Globe,
  RefreshCw,
  Search,
  Server,
  Terminal,
  Trash2,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type WorkerNodeOfflineReason,
  type WorkerNodeResponse,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import {
  formatEpochMs,
  formatExecutionDuration,
  formatRelativeAge,
  formatShortId,
  parseNodeRuntimeMetadata,
} from '../../utils/format';
import { useServerNowTick } from '../../utils/serverClock';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { Dialog } from '../ui/Dialog';
import { DrawerSkeleton, QueryErrorBanner } from '../ui/TableStates';
import { EXECUTION_STATUS_META } from '../executions/executionStatusMeta';

export type NodeDetailTab = 'handlers' | 'active' | 'recent';

export interface NodeDetailDrawerProps {
  nodeId: string | null;
  initialNode?: WorkerNodeResponse | null;
  initialTab?: NodeDetailTab;
  onOpenChange: (open: boolean) => void;
  onDeleted?: (nodeId: string) => void;
  onInspectExecution?: (executionId: string, tab: 'context' | 'logs') => void;
}

export function formatOfflineReasonLabel(reason?: WorkerNodeOfflineReason | string | null): string | null {
  if (reason === 'GRACEFUL_SHUTDOWN') return '优雅停机';
  if (reason === 'HEARTBEAT_TIMEOUT') return '心跳超时';
  return null;
}

export function NodeDetailDrawer({
  nodeId,
  initialNode = null,
  initialTab = 'handlers',
  onOpenChange,
  onDeleted,
  onInspectExecution,
}: NodeDetailDrawerProps) {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { hasPermission, notify } = useConsole();
  const tabIdPrefix = useId();
  const open = Boolean(nodeId);

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canReadLog = hasPermission(JOB_PERMISSIONS.LOG_READ);

  const [activeTab, setActiveTab] = useState<NodeDetailTab>(initialTab);
  const [handlerKeyword, setHandlerKeyword] = useState('');
  const [confirmingDelete, setConfirmingDelete] = useState(false);
  const [copiedTag, setCopiedTag] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setActiveTab(initialTab);
      setHandlerKeyword('');
      setConfirmingDelete(false);
    }
  }, [open, nodeId, initialTab]);

  const detailQuery = useQuery({
    queryKey: ['node-detail', nodeId],
    queryFn: () => adminApi.getNodeDetail(nodeId!),
    enabled: open && Boolean(nodeId),
    refetchInterval: open ? 5000 : false,
  });

  const liveNowMs = useServerNowTick(open ? 2000 : 30_000);

  const deleteMutation = useMutation({
    mutationFn: (id: string) => adminApi.deleteOfflineNode(id),
    onSuccess: (_res, id) => {
      void queryClient.invalidateQueries({ queryKey: ['nodes'] });
      void queryClient.invalidateQueries({ queryKey: ['overview-metrics'] });
      notify('success', `已删除离线节点 ${id}`);
      setConfirmingDelete(false);
      onOpenChange(false);
      onDeleted?.(id);
    },
    onError: (err) => {
      notify('error', err instanceof AdminApiError ? err.message : '删除离线节点失败');
    },
  });

  const detail = detailQuery.data;
  const node = detail?.node ?? (initialNode?.nodeId === nodeId ? initialNode : null);
  const activeExecutions = detail?.activeExecutions ?? [];
  const recentExecutions = detail?.recentExecutions ?? [];

  const allHandlers = useMemo(() => node?.registeredHandlers ?? [], [node?.registeredHandlers]);
  const filteredHandlers = useMemo(() => {
    const kw = handlerKeyword.trim().toLowerCase();
    if (!kw) return allHandlers;
    return allHandlers.filter((h) => h.toLowerCase().includes(kw));
  }, [allHandlers, handlerKeyword]);

  const runtimeMeta = useMemo(
    () => parseNodeRuntimeMetadata(node?.runtimeMetadata),
    [node?.runtimeMetadata],
  );

  const handleCopy = async (tag: string, text: string) => {
    if (!navigator.clipboard?.writeText) return;
    try {
      await navigator.clipboard.writeText(text);
      setCopiedTag(tag);
      window.setTimeout(() => setCopiedTag((prev) => (prev === tag ? null : prev)), 1500);
    } catch {
      // 忽略剪贴板受限环境
    }
  };

  const handleOpenExec = (execId: string, tab: 'context' | 'logs') => {
    if (onInspectExecution) {
      onInspectExecution(execId, tab);
    } else {
      onOpenChange(false);
      navigate(`/executions?executionId=${encodeURIComponent(execId)}&tab=${tab}`);
    }
  };

  const isOnline = node?.status === 'ONLINE';
  const offlineReasonLabel = !isOnline ? formatOfflineReasonLabel(node?.offlineReason) : null;
  const isWorker = (node?.roles ?? []).includes('WORKER');
  const activeCount = node?.activeCount ?? 0;
  const maxConcurrency = node?.maxConcurrency ?? 0;
  const loadPct = maxConcurrency > 0 ? Math.min(100, Math.round((activeCount / maxConcurrency) * 100)) : 0;

  const tabs: Array<{ id: NodeDetailTab; label: string; count: number }> = [
    { id: 'handlers', label: '已注册 JobHandler', count: allHandlers.length },
    { id: 'active', label: '当前在途任务', count: activeExecutions.length },
    { id: 'recent', label: '近期执行记录', count: recentExecutions.length },
  ];

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      maxWidthClass="max-w-4xl"
      title={nodeId ? `节点详情：${nodeId}` : '节点详情'}
      description={
        node
          ? `${node.hostName ?? '未知主机'} (${node.ipAddress ?? '—'}) · 工作组 ${node.workerGroup ?? 'default'}`
          : undefined
      }
      headerActions={
        nodeId ? (
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() => void handleCopy('nodeId', nodeId)}
              title="复制完整 nodeId"
            >
              {copiedTag === 'nodeId' ? (
                <Check className="size-3.5 text-emerald-500" aria-hidden="true" />
              ) : (
                <Copy className="size-3.5" aria-hidden="true" />
              )}
              {copiedTag === 'nodeId' ? '已复制' : '复制 ID'}
            </Button>
            <Button
              type="button"
              size="sm"
              variant="secondary"
              disabled={detailQuery.isFetching}
              onClick={() => void detailQuery.refetch()}
            >
              <RefreshCw
                className={cn('size-3.5', detailQuery.isFetching && 'animate-spin')}
                aria-hidden="true"
              />
              刷新
            </Button>
          </div>
        ) : undefined
      }
    >
      {detailQuery.isLoading && !node ? (
        <DrawerSkeleton label="正在加载节点详细信息..." />
      ) : !node ? (
        <QueryErrorBanner
          title="加载节点详情失败"
          error={detailQuery.error ?? new Error('节点记录已不存在')}
          retrying={detailQuery.isFetching}
          onRetry={() => void detailQuery.refetch()}
        />
      ) : (
        <div className="space-y-4">
          {/* 顶部状态与离线治理条 */}
          <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5">
            <div className="flex flex-wrap items-center gap-1.5">
              <Badge tone={isOnline ? 'ok' : 'danger'}>
                <span
                  className={cn(
                    'size-1.5 rounded-full',
                    isOnline ? 'bg-emerald-500 animate-pulse' : 'bg-rose-500',
                  )}
                  aria-hidden="true"
                />
                {node.status ?? 'UNKNOWN'}
              </Badge>
              {offlineReasonLabel && (
                <Badge tone={node.offlineReason === 'GRACEFUL_SHUTDOWN' ? 'neutral' : 'warn'}>
                  {offlineReasonLabel}
                </Badge>
              )}
              <Badge tone={node.transportMode === 'HTTP_PULL' ? 'info' : 'neutral'} className="font-mono-tabular">
                {node.transportMode === 'HTTP_PULL' ? (
                  <>
                    <Globe className="size-3" aria-hidden="true" />
                    HTTP_PULL
                  </>
                ) : (
                  <>
                    <Database className="size-3" aria-hidden="true" />
                    DIRECT_JDBC
                  </>
                )}
              </Badge>
              {(node.roles ?? []).map((role) => (
                <Badge key={role} tone={role === 'WORKER' ? 'ok' : role === 'SCHEDULER' ? 'info' : 'neutral'}>
                  {role}
                </Badge>
              ))}
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={() => {
                  onOpenChange(false);
                  navigate(`/executions?leaseOwner=${encodeURIComponent(node.nodeId ?? '')}`);
                }}
              >
                查看该节点全部执行
                <ArrowUpRight className="size-3.5" aria-hidden="true" />
              </Button>

              {canWrite && !isOnline && !confirmingDelete && (
                <Button
                  type="button"
                  size="sm"
                  variant="danger"
                  onClick={() => setConfirmingDelete(true)}
                >
                  <Trash2 className="size-3.5" aria-hidden="true" />
                  删除离线节点
                </Button>
              )}
              {canWrite && !isOnline && confirmingDelete && (
                <div className="flex items-center gap-1.5">
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    onClick={() => setConfirmingDelete(false)}
                    disabled={deleteMutation.isPending}
                  >
                    取消
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="danger"
                    disabled={deleteMutation.isPending}
                    onClick={() => node.nodeId && deleteMutation.mutate(node.nodeId)}
                  >
                    {deleteMutation.isPending ? '删除中...' : '确认删除'}
                  </Button>
                </div>
              )}
            </div>
          </div>

          {!isOnline && (
            <div
              role="note"
              className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200"
            >
              该节点当前处于离线状态（{offlineReasonLabel ?? '已停止上报心跳'}）。若该节点已不再恢复，可点击右上角「删除离线节点」立即清理，或等待保留策略（默认 1 小时）自动回收。
            </div>
          )}

          {/* 基础拓扑与槽位卡片 */}
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <dl className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5 text-xs">
              <div className="flex items-center justify-between gap-2">
                <dt className="text-[var(--text-muted)]">工作组 (WorkerGroup)</dt>
                <dd>
                  <button
                    type="button"
                    onClick={() => {
                      onOpenChange(false);
                      navigate(`/definitions?workerGroup=${encodeURIComponent(node.workerGroup ?? 'default')}`);
                    }}
                    className="font-mono-tabular font-semibold text-[var(--brand)] hover:underline cursor-pointer"
                  >
                    {node.workerGroup ?? 'default'}
                  </button>
                </dd>
              </div>
              <div className="flex items-center justify-between gap-2">
                <dt className="text-[var(--text-muted)]">主机名 / IP</dt>
                <dd className="font-mono-tabular text-[var(--text-primary)]">
                  {node.hostName ?? '—'} · {node.ipAddress ?? '—'}
                </dd>
              </div>
              <div className="flex items-center justify-between gap-2">
                <dt className="text-[var(--text-muted)]">最近心跳</dt>
                <dd className="font-mono-tabular text-[var(--text-primary)]" title={formatEpochMs(node.lastHeartbeatAt)}>
                  {formatRelativeAge(node.lastHeartbeatAt, liveNowMs)} ({formatEpochMs(node.lastHeartbeatAt)})
                </dd>
              </div>
              <div className="flex items-center justify-between gap-2">
                <dt className="text-[var(--text-muted)]">进程启动时间</dt>
                <dd className="font-mono-tabular text-[var(--text-primary)]">
                  {formatEpochMs(node.startedAt)}
                </dd>
              </div>
            </dl>

            <div className="flex flex-col justify-between space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5 text-xs">
              <div className="flex items-center justify-between">
                <span className="inline-flex items-center gap-1.5 font-medium text-[var(--text-secondary)]">
                  <Cpu className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                  执行并发槽位负载
                </span>
                <span className="font-mono-tabular font-semibold text-[var(--text-primary)]">
                  {isWorker ? `${activeCount} / ${maxConcurrency} (${loadPct}%)` : '非执行节点'}
                </span>
              </div>
              {isWorker && (
                <div className="h-2 w-full overflow-hidden rounded-full bg-[var(--surface-elevated)]">
                  <div
                    className={cn(
                      'h-full rounded-full transition-all duration-300',
                      loadPct >= 85 ? 'bg-rose-500' : loadPct >= 60 ? 'bg-amber-500' : 'bg-[var(--brand)]',
                    )}
                    style={{ width: `${loadPct}%` }}
                  />
                </div>
              )}

              {/* 运行环境元数据（runtimeMetadata） */}
              {runtimeMeta ? (
                <div className="grid grid-cols-2 gap-x-3 gap-y-1 border-t border-[var(--border-subtle)] pt-2 font-mono-tabular text-[11px]">
                  {runtimeMeta.appName && (
                    <span className="truncate text-[var(--text-secondary)]" title={runtimeMeta.appName}>
                      应用：{runtimeMeta.appName}
                      {runtimeMeta.appVersion ? ` ${runtimeMeta.appVersion}` : ''}
                    </span>
                  )}
                  {runtimeMeta.sdkVersion && (
                    <span className="truncate text-[var(--text-secondary)]">SDK：{runtimeMeta.sdkVersion}</span>
                  )}
                  {runtimeMeta.port !== undefined && (
                    <span className="truncate text-[var(--text-secondary)]">端口：{runtimeMeta.port}</span>
                  )}
                  {runtimeMeta.pid !== undefined && (
                    <span className="truncate text-[var(--text-secondary)]">PID：{runtimeMeta.pid}</span>
                  )}
                  {runtimeMeta.javaVersion && (
                    <span className="truncate text-[var(--text-secondary)]">Java：{runtimeMeta.javaVersion}</span>
                  )}
                  {runtimeMeta.osName && (
                    <span className="truncate text-[var(--text-secondary)]" title={`${runtimeMeta.osName} ${runtimeMeta.osArch ?? ''}`}>
                      系统：{runtimeMeta.osName} {runtimeMeta.osArch ?? ''}
                    </span>
                  )}
                  {runtimeMeta.virtualThreadsActive !== undefined && (
                    <span className="col-span-2 text-[var(--text-secondary)]">
                      执行器线程模型：
                      <strong className="font-semibold text-[var(--text-primary)]">
                        {runtimeMeta.virtualThreadsActive ? 'JDK 虚拟线程' : '平台线程池'}
                      </strong>
                    </span>
                  )}
                </div>
              ) : (
                <p className="border-t border-[var(--border-subtle)] pt-2 text-[11px] text-[var(--text-muted)]">
                  运行环境元数据暂未上报（兼容旧版本 Worker 节点）
                </p>
              )}
            </div>
          </div>

          {/* 3 标签页切换（支持键盘左右方向键漫游） */}
          <div
            role="tablist"
            aria-label="节点详细信息面板"
            className="flex items-center gap-5 border-b border-[var(--border-subtle)]"
            onKeyDown={(e) => {
              if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
                e.preventDefault();
                const idx = tabs.findIndex((t) => t.id === activeTab);
                const nextIdx = (idx + (e.key === 'ArrowRight' ? 1 : -1) + tabs.length) % tabs.length;
                const nextTab = tabs[nextIdx].id;
                setActiveTab(nextTab);
                document.getElementById(`${tabIdPrefix}-tab-${nextTab}`)?.focus();
              }
            }}
          >
            {tabs.map((tab) => {
              const selected = activeTab === tab.id;
              return (
                <button
                  key={tab.id}
                  id={`${tabIdPrefix}-tab-${tab.id}`}
                  type="button"
                  role="tab"
                  aria-selected={selected}
                  aria-controls={`${tabIdPrefix}-panel-${tab.id}`}
                  tabIndex={selected ? 0 : -1}
                  onClick={() => setActiveTab(tab.id)}
                  className={cn(
                    'relative inline-flex items-center gap-1.5 pb-2.5 text-xs font-medium transition-colors cursor-pointer',
                    selected
                      ? 'text-[var(--brand)] after:absolute after:inset-x-0 after:bottom-0 after:border-b-2 after:border-[var(--brand)]'
                      : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                  )}
                >
                  <span>{tab.label}</span>
                  <span className="rounded-full bg-[var(--surface-elevated)] px-1.5 py-0.5 font-mono-tabular text-[10px] text-[var(--text-muted)]">
                    {tab.count}
                  </span>
                </button>
              );
            })}
          </div>

          {/* Tab 1: 全量可检索 JobHandler */}
          {activeTab === 'handlers' && (
            <div
              id={`${tabIdPrefix}-panel-handlers`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-handlers`}
              className="console-reveal-in space-y-3"
            >
              {allHandlers.length > 0 && (
                <div className="relative">
                  <Search
                    className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
                    aria-hidden="true"
                  />
                  <input
                    type="search"
                    aria-label="检索已注册 JobHandler"
                    value={handlerKeyword}
                    onChange={(e) => setHandlerKeyword(e.target.value)}
                    placeholder={`在 ${allHandlers.length} 个已注册 JobHandler 中快速过滤...`}
                    className="console-field-input h-8 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] pl-8 pr-3 font-mono-tabular text-xs text-[var(--text-primary)]"
                  />
                </div>
              )}

              {filteredHandlers.length === 0 ? (
                <div className="flex flex-col items-center justify-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] py-10 text-xs text-[var(--text-muted)]">
                  <Server className="size-6 opacity-40" aria-hidden="true" />
                  <p>{allHandlers.length === 0 ? '该节点未注册任何 JobHandler（纯控制面或尚未上报）' : '无匹配的处理器名称'}</p>
                </div>
              ) : (
                <ul className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  {filteredHandlers.map((handler) => (
                    <li
                      key={handler}
                      className="flex items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 text-xs"
                    >
                      <button
                        type="button"
                        onClick={() => {
                          onOpenChange(false);
                          navigate(
                            `/definitions?keyword=${encodeURIComponent(handler)}&workerGroup=${encodeURIComponent(node.workerGroup ?? 'default')}`,
                          );
                        }}
                        title={`点击查看关联 ${handler} 的任务定义`}
                        className="min-w-0 flex-1 truncate text-left font-mono-tabular font-medium text-[var(--text-primary)] hover:text-[var(--brand)] hover:underline cursor-pointer"
                      >
                        {handler}
                      </button>
                      <button
                        type="button"
                        aria-label={`复制处理器名 ${handler}`}
                        onClick={() => void handleCopy(`h:${handler}`, handler)}
                        className="shrink-0 rounded p-1 text-[var(--text-muted)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)] cursor-pointer"
                      >
                        {copiedTag === `h:${handler}` ? (
                          <Check className="size-3 text-emerald-500" aria-hidden="true" />
                        ) : (
                          <Copy className="size-3" aria-hidden="true" />
                        )}
                      </button>
                    </li>
                  ))}
                </ul>
              )}
            </div>
          )}

          {/* Tab 2: 当前在途任务 */}
          {activeTab === 'active' && (
            <div
              id={`${tabIdPrefix}-panel-active`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-active`}
              className="console-reveal-in space-y-2.5"
            >
              {activeExecutions.length === 0 ? (
                <div className="flex flex-col items-center justify-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] py-10 text-xs text-[var(--text-muted)]">
                  <Activity className="size-6 opacity-40" aria-hidden="true" />
                  <p>当前节点无正在执行的任务实例</p>
                </div>
              ) : (
                <NodeExecutionTable
                  executions={activeExecutions}
                  canReadLog={canReadLog}
                  liveNowMs={liveNowMs}
                  onOpenExec={handleOpenExec}
                />
              )}
            </div>
          )}

          {/* Tab 3: 近期执行记录 */}
          {activeTab === 'recent' && (
            <div
              id={`${tabIdPrefix}-panel-recent`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-recent`}
              className="console-reveal-in space-y-2.5"
            >
              {recentExecutions.length === 0 ? (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] py-10 text-center text-xs text-[var(--text-muted)]">
                  该节点暂无近期执行记录
                </div>
              ) : (
                <NodeExecutionTable
                  executions={recentExecutions}
                  canReadLog={canReadLog}
                  liveNowMs={liveNowMs}
                  onOpenExec={handleOpenExec}
                />
              )}
            </div>
          )}
        </div>
      )}
    </Dialog>
  );
}

function NodeExecutionTable({
  executions,
  canReadLog,
  liveNowMs,
  onOpenExec,
}: {
  executions: NonNullable<import('../../api/types').WorkerNodeDetailResponse['recentExecutions']>;
  canReadLog: boolean;
  liveNowMs: number;
  onOpenExec: (id: string, tab: 'context' | 'logs') => void;
}) {
  return (
    <div className="overflow-auto rounded-xl border border-[var(--border-subtle)]">
      <table className="w-full border-separate border-spacing-0 text-left text-xs">
        <thead className="bg-[var(--surface-elevated)] text-[11px] font-semibold text-[var(--text-muted)]">
          <tr>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">执行 ID</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">任务定义</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">状态</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">开始时间</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">耗时</th>
            <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2 text-right">操作</th>
          </tr>
        </thead>
        <tbody className="divide-y divide-[var(--border-subtle)] bg-[var(--surface-panel)]">
          {executions.map((exec) => {
            const meta = exec.status ? EXECUTION_STATUS_META[exec.status] : undefined;
            return (
              <tr
                key={exec.id}
                onClick={() => exec.id && onOpenExec(exec.id, 'context')}
                className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/45"
              >
                <td className="px-3 py-2 font-mono-tabular font-medium text-[var(--text-primary)]" title={exec.id}>
                  {formatShortId(exec.id)}
                </td>
                <td className="px-3 py-2 font-mono-tabular text-[var(--text-primary)]">
                  {exec.definitionKey ?? '—'}
                </td>
                <td className="px-3 py-2 whitespace-nowrap">
                  <Badge tone={meta?.tone ?? 'neutral'}>{exec.status ?? '—'}</Badge>
                </td>
                <td className="px-3 py-2 whitespace-nowrap font-mono-tabular text-[11px] text-[var(--text-secondary)]">
                  {formatEpochMs(exec.startedAt ?? exec.scheduledAt)}
                </td>
                <td className="px-3 py-2 whitespace-nowrap font-mono-tabular font-medium text-[var(--text-primary)]">
                  {formatExecutionDuration(exec.startedAt, exec.finishedAt, liveNowMs)}
                </td>
                <td
                  className="px-3 py-2 text-right whitespace-nowrap"
                  onClick={(e) => e.stopPropagation()}
                >
                  <div className="inline-flex items-center gap-1">
                    {canReadLog && exec.id && (
                      <Button
                        type="button"
                        size="sm"
                        variant="ghost"
                        className="px-2"
                        onClick={() => onOpenExec(exec.id!, 'logs')}
                      >
                        <Terminal className="size-3.5 text-[var(--brand)]" aria-hidden="true" />
                        日志
                      </Button>
                    )}
                    {exec.id && (
                      <Button
                        type="button"
                        size="sm"
                        variant="ghost"
                        className="px-2"
                        onClick={() => onOpenExec(exec.id!, 'context')}
                      >
                        <Eye className="size-3.5" aria-hidden="true" />
                        详情
                      </Button>
                    )}
                  </div>
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
