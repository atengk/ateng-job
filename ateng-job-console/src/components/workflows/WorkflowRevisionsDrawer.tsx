/**
 * WorkflowDefinition 修订历史（WorkflowRevision）与一键追加式回滚右侧抽屉。
 *
 * <p>主流程概览：1) 按动作筛选分页展示 WorkflowRevision 时间轴，并独立查询锁定最新修订号；
 * 2) 同时呈现受管属性字段级 Diff 与结构化 DAG 增删改节点/连线摘要（dagDiff）；
 * 3) 对具备 ateng-job:definition:write 权限的操作员提供历史版本一键追加式回滚与 409 乐观锁刷新。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { useEffect, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  History,
  Lock,
  RotateCcw,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type WorkflowDefinitionResponse,
  type WorkflowRevisionAction,
  type WorkflowRevisionSummaryResponse,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { formatEpochMs } from '../../utils/format';
import { REVISION_ACTION_META, formatRevisionDiffRows } from '../../utils/revisionDiff';
import { Badge } from '../ui/Badge';
import { Button } from '../ui/Button';
import { Dialog } from '../ui/Dialog';

export interface WorkflowRevisionsDrawerProps {
  target: WorkflowDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onRolledBack: (updatedWorkflow: WorkflowDefinitionResponse, fromRevisionNo: number) => void;
}

const ACTION_OPTIONS: WorkflowRevisionAction[] = [
  'CREATE',
  'UPDATE',
  'ENABLE',
  'DISABLE',
  'ROLLBACK',
];

export function WorkflowRevisionsDrawer({
  target,
  onOpenChange,
  onRolledBack,
}: WorkflowRevisionsDrawerProps) {
  const { hasPermission } = useConsole();
  const queryClient = useQueryClient();
  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);

  const open = target !== null;
  const workflowKey = target?.workflowKey ?? '';

  const [actionFilter, setActionFilter] = useState<WorkflowRevisionAction | ''>('');
  const [page, setPage] = useState(1);
  const size = 20;

  const [expandedSnapshotRev, setExpandedSnapshotRev] = useState<number | null>(null);
  const [rollbackTargetRev, setRollbackTargetRev] = useState<number | null>(null);
  const [rollbackReason, setRollbackReason] = useState('');
  const [actionError, setActionError] = useState<string | null>(null);
  const activeKeyRef = useRef(workflowKey);

  useEffect(() => {
    activeKeyRef.current = open ? workflowKey : '';
    if (open) {
      setActionFilter('');
      setPage(1);
      setExpandedSnapshotRev(null);
      setRollbackTargetRev(null);
      setRollbackReason('');
      setActionError(null);
    }
  }, [open, workflowKey]);

  // ===== 修订查询与乐观锁回滚变更 =====

  const latestWfQuery = useQuery({
    queryKey: ['workflow-detail-for-revisions', workflowKey],
    queryFn: () => adminApi.getWorkflow(workflowKey),
    enabled: open && workflowKey.length > 0,
  });

  const latestRevQuery = useQuery({
    queryKey: ['workflow-revisions-latest', workflowKey],
    queryFn: () => adminApi.listWorkflowRevisions(workflowKey, { page: 1, size: 1 }),
    enabled: open && workflowKey.length > 0,
  });

  const revisionsQuery = useQuery({
    queryKey: ['workflow-revisions', workflowKey, actionFilter, page, size],
    queryFn: () =>
      adminApi.listWorkflowRevisions(workflowKey, {
        action: actionFilter,
        page,
        size,
      }),
    enabled: open && workflowKey.length > 0,
  });

  const snapshotQuery = useQuery({
    queryKey: ['workflow-revision-detail', workflowKey, expandedSnapshotRev],
    queryFn: () => adminApi.getWorkflowRevision(workflowKey, expandedSnapshotRev!),
    enabled: open && workflowKey.length > 0 && expandedSnapshotRev !== null,
  });

  const currentWorkflow = latestWfQuery.data ?? target;

  const rollbackMutation = useMutation({
    mutationFn: ({
      key,
      revisionNo,
      version,
      reason,
    }: {
      key: string;
      revisionNo: number;
      version?: number;
      reason?: string;
    }) =>
      adminApi.rollbackWorkflow(key, revisionNo, {
        version,
        reason: reason?.trim() || undefined,
      }),
    onSuccess: (res, variables) => {
      if (res.workflow) {
        queryClient.setQueryData(['workflow-detail-for-revisions', variables.key], res.workflow);
      }
      void queryClient.invalidateQueries({ queryKey: ['workflows'] });
      void queryClient.invalidateQueries({ queryKey: ['workflow-revisions', variables.key] });
      void queryClient.invalidateQueries({ queryKey: ['workflow-revisions-latest', variables.key] });
      if (activeKeyRef.current !== variables.key) return;
      setRollbackTargetRev(null);
      setRollbackReason('');
      setActionError(null);
      if (res.workflow) {
        onRolledBack(res.workflow, variables.revisionNo);
      }
    },
    onError: (err, variables) => {
      if (activeKeyRef.current !== variables.key) return;
      if (err instanceof AdminApiError && err.status === 409) {
        void queryClient.invalidateQueries({ queryKey: ['workflow-detail-for-revisions', variables.key] });
        void queryClient.invalidateQueries({ queryKey: ['workflow-revisions', variables.key] });
        void queryClient.invalidateQueries({ queryKey: ['workflow-revisions-latest', variables.key] });
        setActionError(`发生乐观锁版本冲突（${err.message}），已自动刷新最新版本，请核对后重试。`);
      } else {
        setActionError(err instanceof AdminApiError ? err.message : '回滚工作流修订版本失败');
      }
    },
  });

  const items = revisionsQuery.data?.items ?? [];
  const total = revisionsQuery.data?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(total / size));
  const latestRevisionNo =
    latestRevQuery.data?.items?.[0]?.revisionNo ??
    (page === 1 && actionFilter === '' && items.length > 0 ? items[0].revisionNo : undefined);

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      maxWidthClass="max-w-3xl"
      title={`工作流变更历史：${workflowKey}`}
      description={
        currentWorkflow
          ? `当前乐观锁版本 v${currentWorkflow.version ?? 0} · Append-Only 修订审计，支持一键追加式回滚`
          : undefined
      }
    >
      <div className="space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2.5">
          <div className="flex items-center gap-2">
            <label htmlFor="wf-rev-action-filter" className="text-xs text-[var(--text-secondary)]">
              变更动作
            </label>
            <select
              id="wf-rev-action-filter"
              value={actionFilter}
              onChange={(e) => {
                setActionFilter(e.target.value as WorkflowRevisionAction | '');
                setPage(1);
              }}
              className="console-field-input h-8 min-w-36 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-2.5 text-xs text-[var(--text-primary)]"
            >
              <option value="">全部动作</option>
              {ACTION_OPTIONS.map((act) => (
                <option key={act} value={act}>
                  {REVISION_ACTION_META[act].label}
                </option>
              ))}
            </select>
          </div>
          <span className="font-mono-tabular text-xs text-[var(--text-muted)]">
            共 {total} 条修订记录
          </span>
        </div>

        {!canWrite && (
          <div
            role="status"
            className="flex items-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] px-3 py-2 text-xs text-[var(--text-secondary)]"
          >
            <Lock className="size-3.5 shrink-0 text-[var(--text-muted)]" aria-hidden="true" />
            <span>
              当前主体缺少 <code className="font-mono-tabular">ateng-job:definition:write</code> 权限，仅可查看修订历史，回滚入口已隐藏。
            </span>
          </div>
        )}

        {actionError && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{actionError}</span>
          </div>
        )}

        {revisionsQuery.isLoading ? (
          <p className="py-12 text-center text-sm text-[var(--text-muted)]">正在加载修订时间轴...</p>
        ) : revisionsQuery.isError ? (
          <div
            role="alert"
            className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3.5 text-xs text-rose-700 dark:text-rose-300"
          >
            加载工作流修订历史失败：{revisionsQuery.error instanceof Error ? revisionsQuery.error.message : '未知错误'}
          </div>
        ) : items.length === 0 ? (
          <div className="flex flex-col items-center justify-center gap-2 py-12 text-center text-sm text-[var(--text-muted)]">
            <History className="size-6 opacity-50" aria-hidden="true" />
            <p>暂无匹配的变更修订记录</p>
          </div>
        ) : (
          <ol data-testid="workflow-revision-timeline" className="space-y-3">
            {items.map((rev) => (
              <WorkflowRevisionCard
                key={rev.id ?? rev.revisionNo}
                rev={rev}
                isLatest={latestRevisionNo !== undefined && rev.revisionNo === latestRevisionNo}
                canWrite={canWrite}
                expandedSnapshot={expandedSnapshotRev === rev.revisionNo}
                snapshotLoading={expandedSnapshotRev === rev.revisionNo && snapshotQuery.isLoading}
                snapshotJson={
                  expandedSnapshotRev === rev.revisionNo && snapshotQuery.data?.snapshot
                    ? JSON.stringify(snapshotQuery.data.snapshot, null, 2)
                    : undefined
                }
                onToggleSnapshot={() =>
                  setExpandedSnapshotRev((prev) =>
                    prev === rev.revisionNo ? null : (rev.revisionNo ?? null),
                  )
                }
                confirmingRollback={rollbackTargetRev === rev.revisionNo}
                rollbackReason={rollbackReason}
                rollbackPending={rollbackMutation.isPending || latestWfQuery.isLoading}
                onStartRollback={() => {
                  setActionError(null);
                  setRollbackReason('');
                  setRollbackTargetRev(rev.revisionNo ?? null);
                }}
                onCancelRollback={() => {
                  setRollbackTargetRev(null);
                  setRollbackReason('');
                }}
                onChangeReason={setRollbackReason}
                onConfirmRollback={() => {
                  if (rev.revisionNo !== undefined && workflowKey) {
                    rollbackMutation.mutate({
                      key: workflowKey,
                      revisionNo: rev.revisionNo,
                      version: currentWorkflow?.version,
                      reason: rollbackReason,
                    });
                  }
                }}
              />
            ))}
          </ol>
        )}

        {totalPages > 1 && (
          <div className="flex items-center justify-between border-t border-[var(--border-subtle)] pt-3 text-xs text-[var(--text-muted)]">
            <span className="font-mono-tabular">
              第 {page} / {totalPages} 页
            </span>
            <div className="flex items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={page <= 1}
                onClick={() => setPage((p) => Math.max(1, p - 1))}
              >
                <ChevronLeft className="size-3.5" aria-hidden="true" />
                上一页
              </Button>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={page >= totalPages}
                onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
              >
                下一页
                <ChevronRight className="size-3.5" aria-hidden="true" />
              </Button>
            </div>
          </div>
        )}
      </div>
    </Dialog>
  );
}

// ===== 单条修订时间轴卡片与 DAG Diff 展示 =====

function WorkflowRevisionCard({
  rev,
  isLatest,
  canWrite,
  expandedSnapshot,
  snapshotLoading,
  snapshotJson,
  onToggleSnapshot,
  confirmingRollback,
  rollbackReason,
  rollbackPending,
  onStartRollback,
  onCancelRollback,
  onChangeReason,
  onConfirmRollback,
}: {
  rev: WorkflowRevisionSummaryResponse;
  isLatest: boolean;
  canWrite: boolean;
  expandedSnapshot: boolean;
  snapshotLoading: boolean;
  snapshotJson?: string;
  onToggleSnapshot: () => void;
  confirmingRollback: boolean;
  rollbackReason: string;
  rollbackPending: boolean;
  onStartRollback: () => void;
  onCancelRollback: () => void;
  onChangeReason: (next: string) => void;
  onConfirmRollback: () => void;
}) {
  const actionMeta = rev.action
    ? REVISION_ACTION_META[rev.action]
    : { label: '变更', tone: 'neutral' as const };
  const diffRows = formatRevisionDiffRows(rev.diff?.changes);
  const dagDiff = rev.diff?.dagDiff;
  const hasDagDiff =
    (dagDiff?.addedNodes?.length ?? 0) > 0 ||
    (dagDiff?.removedNodes?.length ?? 0) > 0 ||
    (dagDiff?.modifiedNodes?.length ?? 0) > 0 ||
    (dagDiff?.addedEdges?.length ?? 0) > 0 ||
    (dagDiff?.removedEdges?.length ?? 0) > 0;

  return (
    <li
      data-testid={`workflow-revision-item-${rev.revisionNo}`}
      className="space-y-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] p-3.5"
    >
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <Badge tone="neutral" className="font-mono-tabular font-semibold">
              #{rev.revisionNo}
            </Badge>
            <Badge tone={actionMeta.tone}>{actionMeta.label}</Badge>
            {isLatest && <Badge tone="info">当前版本</Badge>}
            {rev.rollbackFromRevision !== undefined && rev.rollbackFromRevision !== null && (
              <Badge tone="warn" className="font-mono-tabular">
                回滚自 #{rev.rollbackFromRevision}
              </Badge>
            )}
          </div>
          <p className="font-mono-tabular text-[11px] text-[var(--text-muted)]">
            操作人：{rev.operator ?? 'system'} · 时间：{formatEpochMs(rev.createdAt)}
          </p>
          {rev.reason && (
            <p className="text-xs text-[var(--text-secondary)]">变更原因：{rev.reason}</p>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <Button type="button" size="sm" variant="ghost" onClick={onToggleSnapshot}>
            {expandedSnapshot ? (
              <ChevronUp className="size-3.5" aria-hidden="true" />
            ) : (
              <ChevronDown className="size-3.5" aria-hidden="true" />
            )}
            快照
          </Button>
          {canWrite && !isLatest && !confirmingRollback && (
            <Button
              type="button"
              size="sm"
              variant="secondary"
              aria-label={`回滚工作流至版本 #${rev.revisionNo}`}
              onClick={onStartRollback}
            >
              <RotateCcw className="size-3.5" aria-hidden="true" />
              回滚至此版本
            </Button>
          )}
        </div>
      </div>

      {confirmingRollback && (
        <div className="console-reveal-in space-y-2.5 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-xs">
          <p className="font-semibold text-amber-800 dark:text-amber-200">
            确认追加式回滚至版本 #{rev.revisionNo}？将生成全新修订号并恢复该版本的 DAG 与配置。
          </p>
          <div className="space-y-1">
            <label htmlFor={`wf-rollback-reason-${rev.revisionNo}`} className="block text-[11px] text-[var(--text-secondary)]">
              回滚原因（可选）
            </label>
            <input
              id={`wf-rollback-reason-${rev.revisionNo}`}
              type="text"
              value={rollbackReason}
              onChange={(e) => onChangeReason(e.target.value)}
              placeholder={`恢复至历史版本 #${rev.revisionNo}`}
              className="console-field-input h-8 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-panel)] px-2.5 text-xs text-[var(--text-primary)]"
            />
          </div>
          <div className="flex items-center justify-end gap-2">
            <Button type="button" size="sm" variant="secondary" onClick={onCancelRollback} disabled={rollbackPending}>
              取消
            </Button>
            <Button type="button" size="sm" variant="primary" onClick={onConfirmRollback} disabled={rollbackPending}>
              {rollbackPending ? '回滚中...' : '确认回滚'}
            </Button>
          </div>
        </div>
      )}

      {hasDagDiff && dagDiff && (
        <div className="flex flex-wrap items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 text-[11px] font-mono-tabular">
          <span className="font-sans font-semibold text-[var(--text-primary)]">DAG 拓扑变更：</span>
          {dagDiff.addedNodes?.map((n) => (
            <Badge key={`an-${n}`} tone="ok">
              +节点 {n}
            </Badge>
          ))}
          {dagDiff.modifiedNodes?.map((n) => (
            <Badge key={`mn-${n}`} tone="info">
              ~节点 {n}
            </Badge>
          ))}
          {dagDiff.removedNodes?.map((n) => (
            <Badge key={`rn-${n}`} tone="danger">
              -节点 {n}
            </Badge>
          ))}
          {dagDiff.addedEdges?.map((e) => (
            <Badge key={`ae-${e}`} tone="ok">
              +边 {e}
            </Badge>
          ))}
          {dagDiff.removedEdges?.map((e) => (
            <Badge key={`re-${e}`} tone="danger">
              -边 {e}
            </Badge>
          ))}
        </div>
      )}

      {diffRows.length > 0 && (
        <div className="space-y-1.5">
          {diffRows.map((row) => (
            <div
              key={row.field}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 text-xs"
            >
              <div className="mb-1 flex items-center justify-between gap-2">
                <span className="font-mono-tabular font-semibold text-[var(--text-primary)]">
                  {row.label}
                </span>
                <Badge tone={row.changeType === 'added' ? 'ok' : row.changeType === 'removed' ? 'danger' : 'info'}>
                  {row.changeType === 'added' ? '新增' : row.changeType === 'removed' ? '清空' : '修改'}
                </Badge>
              </div>
              <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                <pre className="overflow-x-auto whitespace-pre-wrap break-all rounded-md border border-rose-500/25 bg-rose-500/[0.06] px-2 py-1 font-mono-tabular text-[11px] text-rose-800 dark:text-rose-200">
                  {row.beforeDisplay}
                </pre>
                <pre className="overflow-x-auto whitespace-pre-wrap break-all rounded-md border border-emerald-500/25 bg-emerald-500/[0.06] px-2 py-1 font-mono-tabular text-[11px] text-emerald-800 dark:text-emerald-200">
                  {row.afterDisplay}
                </pre>
              </div>
            </div>
          ))}
        </div>
      )}

      {expandedSnapshot && (
        <div className="console-reveal-in space-y-1">
          <p className="text-[11px] font-medium text-[var(--text-secondary)]">
            版本 #{rev.revisionNo} 完整快照
          </p>
          {snapshotLoading ? (
            <p className="text-xs text-[var(--text-muted)]">正在加载快照...</p>
          ) : (
            <pre className="max-h-60 overflow-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 font-mono-tabular text-[11px] text-[var(--text-primary)]">
              {snapshotJson ?? '（无快照数据）'}
            </pre>
          )}
        </div>
      )}
    </li>
  );
}
