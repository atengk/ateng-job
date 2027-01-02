/**
 * 任务定义只读详情与原地排障抽屉：聚合「配置概览 / 最近执行 / 配置修订」三个标签页，
 * 让用户在任务定义列表原地完成定义核对、触发后追踪历史、日志排障与修订回滚，同时支持一键跳转全屏执行历史页。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { useEffect, useId, useState } from 'react';
import { useNavigate } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import {
  AlertTriangle,
  ArrowUpRight,
  CalendarOff,
  Check,
  Copy,
  CopyPlus,
  ExternalLink,
  Eye,
  Globe,
  History,
  LayoutGrid,
  Pencil,
  Play,
  Radio,
  RefreshCw,
  Terminal,
} from 'lucide-react';
import { adminApi } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type JobDefinitionResponse,
  type JobExecutionStatus,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import {
  formatDurationMs,
  formatEpochMs,
  formatExecutionDuration,
  formatFutureCountdown,
  formatRelativeAge,
  formatShortId,
  formatTriggerSummary,
  prettyPrintJson,
} from '../../utils/format';
import { useServerNowTick } from '../../utils/serverClock';
import { HTTP_JOB_HANDLER_NAME } from '../../utils/httpJobParams';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { cn } from '../ui/cn';
import { Dialog } from '../ui/Dialog';
import { DrawerSkeleton, QueryErrorBanner } from '../ui/TableStates';
import { EXECUTION_STATUS_META } from '../executions/executionStatusMeta';
import { DefinitionRevisionsContent } from './DefinitionRevisionsDrawer';

export type DefinitionDetailTab = 'overview' | 'executions' | 'revisions';

export interface DefinitionDetailDrawerProps {
  definitionKey: string | null;
  initialDefinition?: JobDefinitionResponse | null;
  initialTab?: DefinitionDetailTab;
  onOpenChange: (open: boolean) => void;
  onTrigger?: (def: JobDefinitionResponse) => void;
  onEdit?: (def: JobDefinitionResponse) => void;
  onClone?: (def: JobDefinitionResponse) => void;
  onInspectExecution?: (executionId: string, tab: 'context' | 'logs') => void;
  onRolledBack?: (updatedDefinition: JobDefinitionResponse, fromRevisionNo: number) => void;
}

export function DefinitionDetailDrawer({
  definitionKey,
  initialDefinition = null,
  initialTab = 'overview',
  onOpenChange,
  onTrigger,
  onEdit,
  onClone,
  onInspectExecution,
  onRolledBack,
}: DefinitionDetailDrawerProps) {
  const navigate = useNavigate();
  const { hasPermission, notify } = useConsole();
  const tabIdPrefix = useId();
  const open = Boolean(definitionKey);

  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);
  const canTrigger = hasPermission(JOB_PERMISSIONS.EXECUTION_TRIGGER);
  const canReadLog = hasPermission(JOB_PERMISSIONS.LOG_READ);

  const [activeTab, setActiveTab] = useState<DefinitionDetailTab>(initialTab);
  const [execStatusFilter, setExecStatusFilter] = useState<JobExecutionStatus | ''>('');
  const [autoRefreshExecs, setAutoRefreshExecs] = useState(true);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setActiveTab(initialTab);
      setExecStatusFilter('');
    }
  }, [open, definitionKey, initialTab]);

  const detailQuery = useQuery({
    queryKey: ['definition-detail', definitionKey],
    queryFn: () => adminApi.getDefinition(definitionKey!),
    enabled: open && Boolean(definitionKey),
    initialData:
      initialDefinition && initialDefinition.definitionKey === definitionKey
        ? initialDefinition
        : undefined,
    staleTime: 10_000,
  });

  const def = detailQuery.data ?? initialDefinition;

  const recentExecsQuery = useQuery({
    queryKey: ['definition-recent-executions', definitionKey, execStatusFilter],
    queryFn: () =>
      adminApi.listExecutions({
        definitionKey: definitionKey!,
        status: execStatusFilter || undefined,
        topLevelOnly: true,
        page: 1,
        size: 15,
      }),
    enabled: open && Boolean(definitionKey) && activeTab === 'executions',
    refetchInterval: open && activeTab === 'executions' && autoRefreshExecs ? 5000 : false,
  });

  const liveNowMs = useServerNowTick(open && activeTab === 'executions' ? 1000 : 15_000);

  const handleCopy = async (tag: string, text: string) => {
    if (!navigator.clipboard?.writeText) {
      notify('error', '当前环境不支持自动写入剪贴板');
      return;
    }
    try {
      await navigator.clipboard.writeText(text);
      setCopiedKey(tag);
      window.setTimeout(() => setCopiedKey((prev) => (prev === tag ? null : prev)), 1500);
    } catch {
      notify('error', '剪贴板写入失败');
    }
  };

  const openFullExecutionsPage = () => {
    if (!definitionKey) return;
    onOpenChange(false);
    navigate(`/executions?definitionKey=${encodeURIComponent(definitionKey)}`);
  };

  const handleOpenExecution = (execId: string, tab: 'context' | 'logs') => {
    if (onInspectExecution) {
      onInspectExecution(execId, tab);
    } else {
      onOpenChange(false);
      navigate(`/executions?executionId=${encodeURIComponent(execId)}&tab=${tab}`);
    }
  };

  const tabs: Array<{ id: DefinitionDetailTab; label: string }> = [
    { id: 'overview', label: '配置概览' },
    { id: 'executions', label: '最近执行' },
    { id: 'revisions', label: '配置修订' },
  ];

  const groupOffline = def ? !def.handlerRegistered && def.groupOnlineWorkerCount === 0 : false;
  const isOrphan = def ? !def.handlerRegistered && !groupOffline : false;
  const noOnlineWorker = def ? Boolean(def.handlerRegistered) && (def.onlineWorkerCount ?? 0) === 0 : false;

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      maxWidthClass="max-w-4xl"
      title={def?.displayName?.trim() || definitionKey || '任务定义详情'}
      description={
        definitionKey
          ? `定义键 ${definitionKey} · 工作组 ${def?.workerGroup ?? 'default'} · 乐观锁 v${def?.version ?? 0}`
          : undefined
      }
      headerActions={
        def ? (
          <div className="flex items-center gap-1.5">
            {canTrigger && onTrigger && (
              <Button type="button" size="sm" variant="primary" onClick={() => onTrigger(def)}>
                <Play className="size-3.5" aria-hidden="true" />
                触发
              </Button>
            )}
            {canWrite && onEdit && (
              <Button
                type="button"
                size="sm"
                variant="secondary"
                onClick={() => {
                  onOpenChange(false);
                  onEdit(def);
                }}
              >
                <Pencil className="size-3.5" aria-hidden="true" />
                编辑
              </Button>
            )}
            {canWrite && onClone && (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                title="克隆为新任务定义"
                onClick={() => {
                  onOpenChange(false);
                  onClone(def);
                }}
              >
                <CopyPlus className="size-3.5" aria-hidden="true" />
                克隆
              </Button>
            )}
          </div>
        ) : undefined
      }
    >
      {detailQuery.isLoading && !def ? (
        <DrawerSkeleton label="正在加载任务定义详情..." />
      ) : !def ? (
        <QueryErrorBanner
          title="加载任务定义失败"
          error={detailQuery.error ?? new Error('未找到对应定义')}
          retrying={detailQuery.isFetching}
          onRetry={() => void detailQuery.refetch()}
        />
      ) : (
        <div className="space-y-4">
          {/* 顶部状态徽章与跨页快捷入口 */}
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2.5">
            <div className="flex flex-wrap items-center gap-1.5">
              <Badge tone={def.enabled ? 'ok' : 'neutral'}>{def.enabled ? '已启用' : '已停用'}</Badge>
              <Badge tone="info">{def.triggerType ?? 'MANUAL'}</Badge>
              {def.executionMode === 'BROADCAST' && (
                <Badge tone="info">
                  <Radio className="size-3" aria-hidden="true" />
                  BROADCAST
                </Badge>
              )}
              {def.executionMode === 'SHARDING' && (
                <Badge tone="info">
                  <LayoutGrid className="size-3" aria-hidden="true" />
                  SHARDING
                </Badge>
              )}
              {def.handlerName === HTTP_JOB_HANDLER_NAME && (
                <Badge tone="neutral">
                  <Globe className="size-3" aria-hidden="true" />
                  HttpJob
                </Badge>
              )}
              {(def.consecutiveFailures ?? 0) > 0 && (
                <Badge tone="danger">连续失败 {def.consecutiveFailures} 次</Badge>
              )}
              {isOrphan && (
                <Badge tone="danger">
                  <AlertTriangle className="size-3" aria-hidden="true" />
                  处理器未注册
                </Badge>
              )}
              {(groupOffline || noOnlineWorker) && (
                <Badge tone="warn">
                  <AlertTriangle className="size-3" aria-hidden="true" />
                  无在线执行节点
                </Badge>
              )}
            </div>

            <Button type="button" size="sm" variant="ghost" onClick={openFullExecutionsPage}>
              在执行历史页查看全部
              <ArrowUpRight className="size-3.5" aria-hidden="true" />
            </Button>
          </div>

          {/* 3 标签页切换栏 */}
          <div
            role="tablist"
            aria-label="任务定义详情面板"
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
                  {tab.id === 'revisions' && <History className="size-3.5" aria-hidden="true" />}
                  {tab.label}
                </button>
              );
            })}
          </div>

          {/* Tab 1: 配置概览 */}
          {activeTab === 'overview' && (
            <div
              id={`${tabIdPrefix}-panel-overview`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-overview`}
              className="console-reveal-in space-y-4"
            >
              {def.description && (
                <p className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2.5 text-xs leading-relaxed text-[var(--text-secondary)]">
                  {def.description}
                </p>
              )}

              <dl className="grid grid-cols-1 gap-x-4 gap-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-4 text-xs sm:grid-cols-2">
                <OverviewMetaRow
                  label="定义键 (definitionKey)"
                  value={def.definitionKey ?? '—'}
                  mono
                  onCopy={def.definitionKey ? () => void handleCopy('key', def.definitionKey!) : undefined}
                  copied={copiedKey === 'key'}
                />
                <OverviewMetaRow label="处理器 (JobHandler)" value={def.handlerName ?? '—'} mono />
                <OverviewMetaRow
                  label="工作组 (WorkerGroup)"
                  value={def.workerGroup ?? 'default'}
                  mono
                  onLink={() => {
                    onOpenChange(false);
                    navigate(`/nodes?workerGroup=${encodeURIComponent(def.workerGroup ?? 'default')}`);
                  }}
                />
                <OverviewMetaRow
                  label="在线节点数（处理器 / 工作组）"
                  value={`${def.onlineWorkerCount ?? 0} / ${def.groupOnlineWorkerCount ?? 0}`}
                  mono
                />
                <OverviewMetaRow label="触发计划" value={formatTriggerSummary(def)} mono />
                <OverviewMetaRow
                  label="绑定排除日历"
                  value={def.calendarKey ?? '（未绑定）'}
                  mono={Boolean(def.calendarKey)}
                  icon={def.calendarKey ? <CalendarOff className="size-3 text-amber-500" aria-hidden="true" /> : undefined}
                />
                <OverviewMetaRow
                  label="下次触发时刻"
                  value={
                    def.nextFireAt
                      ? `${formatEpochMs(def.nextFireAt)}（${formatFutureCountdown(def.nextFireAt, liveNowMs) || '即将触发'}）`
                      : '—'
                  }
                  mono
                />
                <OverviewMetaRow
                  label="上次触发时刻"
                  value={
                    def.lastFireAt
                      ? `${formatEpochMs(def.lastFireAt)}（${formatRelativeAge(def.lastFireAt, liveNowMs)}）`
                      : '尚未触发'
                  }
                  mono
                />
                <OverviewMetaRow
                  label="当前运行中 / 连续失败"
                  value={`${def.runningCount ?? 0} 个运行中 · 连续失败 ${def.consecutiveFailures ?? 0} 次`}
                  mono
                />
                <OverviewMetaRow
                  label="重叠 / 漏跑策略"
                  value={`${def.overlappingPolicy ?? 'SKIP'} / ${def.misfirePolicy ?? 'IGNORE'}`}
                  mono
                />
                <OverviewMetaRow
                  label="并发上限 / 重试 / 硬超时"
                  value={`并发 ${def.maxConcurrency ? def.maxConcurrency : '不限'} · 重试 ${def.maxRetries ?? 0} 次 · 超时 ${def.timeoutMs ? formatDurationMs(def.timeoutMs) : '不限'}`}
                  mono
                />
                <OverviewMetaRow
                  label="高级韧性与告警阈值"
                  value={`退避 ${formatDurationMs(def.retryBackoffMs ?? 0)} · 转移上限 ${def.failoverMaxRetries ?? 0} · 连败告警 ${def.alertFailureThreshold ?? 0}`}
                  mono
                />
                {def.executionMode === 'SHARDING' && (
                  <OverviewMetaRow
                    label="动态切片策略 (DynamicSharding)"
                    value={`并发 ≤ ${def.shardMaxConcurrency || '不限'} · FailFast=${def.shardFailFast ? '开' : '关'} · 部分失败Reduce=${def.shardReduceOnPartialFailure ? '开' : '关'}`}
                    mono
                  />
                )}
                <OverviewMetaRow
                  label="最后更新时间"
                  value={formatEpochMs(def.updatedAt)}
                  mono
                />
              </dl>

              <section className="space-y-1.5">
                <div className="flex items-center justify-between">
                  <h3 className="text-xs font-semibold text-[var(--text-primary)]">默认参数 (defaultParams)</h3>
                  {def.defaultParams && (
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() => void handleCopy('params', prettyPrintJson(def.defaultParams))}
                    >
                      {copiedKey === 'params' ? (
                        <Check className="size-3.5 text-emerald-500" aria-hidden="true" />
                      ) : (
                        <Copy className="size-3.5" aria-hidden="true" />
                      )}
                      {copiedKey === 'params' ? '已复制' : '复制'}
                    </Button>
                  )}
                </div>
                <pre className="max-h-56 overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3 font-mono-tabular text-xs text-[var(--text-primary)]">
                  {prettyPrintJson(def.defaultParams) || '（未配置默认参数）'}
                </pre>
              </section>

              {def.paramsSchema && (
                <details className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2.5">
                  <summary className="cursor-pointer text-xs font-medium text-[var(--text-secondary)]">
                    查看参数 JSON Schema 契约
                  </summary>
                  <pre className="mt-2 max-h-56 overflow-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 font-mono-tabular text-[11px] text-[var(--text-secondary)]">
                    {prettyPrintJson(def.paramsSchema)}
                  </pre>
                </details>
              )}
            </div>
          )}

          {/* Tab 2: 最近执行（免切菜单直查与原地看日志闭环） */}
          {activeTab === 'executions' && (
            <div
              id={`${tabIdPrefix}-panel-executions`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-executions`}
              className="console-reveal-in space-y-3"
            >
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2">
                <div className="flex flex-wrap items-center gap-1.5">
                  {(
                    [
                      { value: '', label: '全部' },
                      { value: 'RUNNING', label: '运行中' },
                      { value: 'FAILED', label: '失败' },
                      { value: 'SUCCEEDED', label: '成功' },
                    ] as Array<{ value: JobExecutionStatus | ''; label: string }>
                  ).map((opt) => (
                    <button
                      key={opt.value || 'ALL'}
                      type="button"
                      onClick={() => setExecStatusFilter(opt.value)}
                      className={cn(
                        'rounded-md px-2 py-1 text-xs font-medium transition-colors cursor-pointer',
                        execStatusFilter === opt.value
                          ? 'bg-[var(--brand-soft)] text-[var(--brand)] ring-1 ring-[var(--brand)]/35'
                          : 'text-[var(--text-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--text-primary)]',
                      )}
                    >
                      {opt.label}
                    </button>
                  ))}
                </div>

                <div className="flex items-center gap-2">
                  <label className="inline-flex cursor-pointer items-center gap-1.5 text-xs text-[var(--text-secondary)]">
                    <input
                      type="checkbox"
                      checked={autoRefreshExecs}
                      onChange={(e) => setAutoRefreshExecs(e.target.checked)}
                      className="accent-[var(--brand)]"
                    />
                    5s 自动刷新
                  </label>
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    onClick={() => void recentExecsQuery.refetch()}
                    disabled={recentExecsQuery.isFetching}
                  >
                    <RefreshCw
                      className={cn('size-3.5', recentExecsQuery.isFetching && 'animate-spin')}
                      aria-hidden="true"
                    />
                    刷新
                  </Button>
                </div>
              </div>

              {recentExecsQuery.isLoading ? (
                <p className="py-12 text-center text-xs text-[var(--text-muted)]">正在加载最近执行记录...</p>
              ) : recentExecsQuery.isError ? (
                <div
                  role="alert"
                  className="rounded-xl border border-rose-500/35 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300"
                >
                  加载执行记录失败：{recentExecsQuery.error instanceof Error ? recentExecsQuery.error.message : '未知错误'}
                </div>
              ) : (recentExecsQuery.data?.items ?? []).length === 0 ? (
                <div className="flex flex-col items-center justify-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] py-12 text-xs text-[var(--text-muted)]">
                  <p>暂无匹配的执行记录</p>
                  {canTrigger && onTrigger && (
                    <Button type="button" size="sm" variant="primary" onClick={() => onTrigger(def)}>
                      <Play className="size-3.5" aria-hidden="true" />
                      立即手动触发一次
                    </Button>
                  )}
                </div>
              ) : (
                <div className="overflow-auto rounded-xl border border-[var(--border-subtle)]">
                  <table className="w-full border-separate border-spacing-0 text-left text-xs">
                    <thead className="bg-[var(--surface-elevated)] text-[11px] font-semibold text-[var(--text-muted)]">
                      <tr>
                        <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">执行 ID</th>
                        <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">状态</th>
                        <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">来源 / 节点</th>
                        <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">计划触发</th>
                        <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2">耗时</th>
                        <th scope="col" className="border-b border-[var(--border-subtle)] px-3 py-2 text-right">操作</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-[var(--border-subtle)] bg-[var(--surface-panel)]">
                      {(recentExecsQuery.data?.items ?? []).map((exec) => {
                        const meta = exec.status ? EXECUTION_STATUS_META[exec.status] : undefined;
                        return (
                          <tr
                            key={exec.id}
                            onClick={() => exec.id && handleOpenExecution(exec.id, 'context')}
                            className="cursor-pointer transition-colors hover:bg-[var(--surface-hover)]/45"
                          >
                            <td className="px-3 py-2.5 font-mono-tabular">
                              <span title={exec.id} className="font-medium text-[var(--text-primary)]">
                                {formatShortId(exec.id)}
                              </span>
                              {exec.bizKey && (
                                <p className="mt-0.5 max-w-28 truncate text-[10px] text-[var(--text-muted)]" title={exec.bizKey}>
                                  {exec.bizKey}
                                </p>
                              )}
                            </td>
                            <td className="px-3 py-2.5 whitespace-nowrap">
                              <Badge tone={meta?.tone ?? 'neutral'}>{exec.status ?? '—'}</Badge>
                              {(exec.attempt ?? 1) > 1 && (
                                <span className="ml-1 font-mono-tabular text-[10px] text-amber-600 dark:text-amber-400">
                                  #{exec.attempt}
                                </span>
                              )}
                            </td>
                            <td className="px-3 py-2.5">
                              <p className="font-mono-tabular text-[11px] text-[var(--text-secondary)]">
                                {exec.triggerSource ?? '—'}
                              </p>
                              {exec.leaseOwner && (
                                <p className="max-w-36 truncate font-mono-tabular text-[10px] text-[var(--text-muted)]" title={exec.leaseOwner}>
                                  {exec.leaseOwner}
                                </p>
                              )}
                            </td>
                            <td className="px-3 py-2.5 whitespace-nowrap font-mono-tabular text-[11px] text-[var(--text-secondary)]">
                              {formatEpochMs(exec.scheduledAt)}
                            </td>
                            <td className="px-3 py-2.5 whitespace-nowrap font-mono-tabular font-medium text-[var(--text-primary)]">
                              {formatExecutionDuration(exec.startedAt, exec.finishedAt, liveNowMs)}
                            </td>
                            <td
                              className="px-3 py-2.5 text-right whitespace-nowrap"
                              onClick={(e) => e.stopPropagation()}
                            >
                              <div className="inline-flex items-center gap-1">
                                {canReadLog && exec.id && (
                                  <Button
                                    type="button"
                                    size="sm"
                                    variant="ghost"
                                    className="px-2"
                                    onClick={() => handleOpenExecution(exec.id!, 'logs')}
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
                                    onClick={() => handleOpenExecution(exec.id!, 'context')}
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
              )}

              {(recentExecsQuery.data?.total ?? 0) > 15 && (
                <div className="flex items-center justify-between text-xs text-[var(--text-muted)]">
                  <span>仅展示最新 15 条，共 {recentExecsQuery.data?.total ?? 0} 条记录</span>
                  <button
                    type="button"
                    onClick={openFullExecutionsPage}
                    className="inline-flex items-center gap-1 font-medium text-[var(--brand)] hover:underline cursor-pointer"
                  >
                    前往执行历史页按时间/状态深度检索
                    <ExternalLink className="size-3" aria-hidden="true" />
                  </button>
                </div>
              )}
            </div>
          )}

          {/* Tab 3: 配置修订（复用 DefinitionRevisionsContent 零重复） */}
          {activeTab === 'revisions' && (
            <div
              id={`${tabIdPrefix}-panel-revisions`}
              role="tabpanel"
              aria-labelledby={`${tabIdPrefix}-tab-revisions`}
              className="console-reveal-in"
            >
              <DefinitionRevisionsContent
                target={def}
                active={open && activeTab === 'revisions'}
                onRolledBack={(updated, fromRevisionNo) => {
                  onRolledBack?.(updated, fromRevisionNo);
                }}
              />
            </div>
          )}
        </div>
      )}
    </Dialog>
  );
}

function OverviewMetaRow({
  label,
  value,
  mono = false,
  icon,
  onCopy,
  copied = false,
  onLink,
}: {
  label: string;
  value: string;
  mono?: boolean;
  icon?: React.ReactNode;
  onCopy?: () => void;
  copied?: boolean;
  onLink?: () => void;
}) {
  return (
    <div className="min-w-0">
      <dt className="text-[11px] text-[var(--text-muted)]">{label}</dt>
      <dd className="mt-0.5 flex items-center gap-1.5 min-w-0">
        {icon}
        {onLink ? (
          <button
            type="button"
            onClick={onLink}
            className={cn(
              'truncate text-left text-[var(--brand)] hover:underline cursor-pointer',
              mono && 'font-mono-tabular',
            )}
          >
            {value}
          </button>
        ) : (
          <span title={value} className={cn('truncate text-[var(--text-primary)]', mono && 'font-mono-tabular')}>
            {value}
          </span>
        )}
        {onCopy && (
          <button
            type="button"
            aria-label={`复制 ${label}`}
            onClick={onCopy}
            className="shrink-0 text-[var(--text-muted)] hover:text-[var(--text-primary)] cursor-pointer"
          >
            {copied ? (
              <Check className="size-3.5 text-emerald-500" aria-hidden="true" />
            ) : (
              <Copy className="size-3.5" aria-hidden="true" />
            )}
          </button>
        )}
      </dd>
    </div>
  );
}
