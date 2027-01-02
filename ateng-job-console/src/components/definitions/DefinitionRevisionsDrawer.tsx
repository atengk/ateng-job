/**
 * JobDefinition 变更修订历史与一键追加式回滚右侧抽屉（展示 DefinitionRevision 时间轴、字段级 Diff 高亮与完整快照）。
 *
 * @author Ateng
 * @since 2026-12-30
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
  type DefinitionRevisionAction,
  type DefinitionRevisionSummaryResponse,
  type JobDefinitionResponse,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { formatEpochMs } from '../../utils/format';
import {
  REVISION_ACTION_META,
  formatRevisionDiffRows,
} from '../../utils/revisionDiff';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Badge';

export interface DefinitionRevisionsDrawerProps {
  target: JobDefinitionResponse | null;
  onOpenChange: (open: boolean) => void;
  onRolledBack: (updatedDefinition: JobDefinitionResponse, fromRevisionNo: number) => void;
}

export interface DefinitionRevisionsContentProps {
  target: JobDefinitionResponse | null;
  active: boolean;
  onRolledBack: (updatedDefinition: JobDefinitionResponse, fromRevisionNo: number) => void;
}

const ACTION_OPTIONS: DefinitionRevisionAction[] = [
  'CREATE',
  'UPDATE',
  'ENABLE',
  'DISABLE',
  'ROLLBACK',
];

export function DefinitionRevisionsDrawer({
  target,
  onOpenChange,
  onRolledBack,
}: DefinitionRevisionsDrawerProps) {
  const open = target !== null;
  const definitionKey = target?.definitionKey ?? '';

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      maxWidthClass="max-w-3xl"
      title={`配置修订历史：${definitionKey}`}
      description={
        target
          ? `当前乐观锁版本 v${target.version ?? 0} · 仅追加审计，回滚将生成全新修订号`
          : undefined
      }
    >
      <DefinitionRevisionsContent target={target} active={open} onRolledBack={onRolledBack} />
    </Dialog>
  );
}

/**
 * 可复用的 DefinitionRevision 修订时间轴内容体：供独立修订抽屉与任务详情抽屉「配置修订」标签页共享。
 */
export function DefinitionRevisionsContent({
  target,
  active,
  onRolledBack,
}: DefinitionRevisionsContentProps) {
  const { hasPermission } = useConsole();
  const queryClient = useQueryClient();
  const canWrite = hasPermission(JOB_PERMISSIONS.DEFINITION_WRITE);

  const open = active && target !== null;
  const definitionKey = target?.definitionKey ?? '';

  const [actionFilter, setActionFilter] = useState<DefinitionRevisionAction | ''>('');
  const [page, setPage] = useState(1);
  const size = 20;

  const [expandedSnapshotRev, setExpandedSnapshotRev] = useState<number | null>(null);
  const [rollbackTargetRev, setRollbackTargetRev] = useState<number | null>(null);
  const [rollbackReason, setRollbackReason] = useState('');
  const [actionError, setActionError] = useState<string | null>(null);
  const activeDefKeyRef = useRef<string>(definitionKey);

  useEffect(() => {
    activeDefKeyRef.current = open ? definitionKey : '';
    if (open) {
      setActionFilter('');
      setPage(1);
      setExpandedSnapshotRev(null);
      setRollbackTargetRev(null);
      setRollbackReason('');
      setActionError(null);
    }
  }, [open, definitionKey]);

  const latestDefQuery = useQuery({
    queryKey: ['definition-detail-for-revisions', definitionKey],
    queryFn: () => adminApi.getDefinition(definitionKey),
    enabled: open && definitionKey.length > 0,
  });

  // 独立无筛选轻量查询锁定真实最新修订号，确保按动作筛选或翻页时不会对当前版本误展示回滚按钮
  const latestRevisionQuery = useQuery({
    queryKey: ['definition-revisions-latest', definitionKey],
    queryFn: () => adminApi.listDefinitionRevisions(definitionKey, { page: 1, size: 1 }),
    enabled: open && definitionKey.length > 0,
  });

  const revisionsQuery = useQuery({
    queryKey: ['definition-revisions', definitionKey, actionFilter, page, size],
    queryFn: () =>
      adminApi.listDefinitionRevisions(definitionKey, {
        action: actionFilter,
        page,
        size,
      }),
    enabled: open && definitionKey.length > 0,
  });

  const snapshotQuery = useQuery({
    queryKey: ['definition-revision-detail', definitionKey, expandedSnapshotRev],
    queryFn: () => adminApi.getDefinitionRevision(definitionKey, expandedSnapshotRev!),
    enabled: open && definitionKey.length > 0 && expandedSnapshotRev !== null,
  });

  const currentDefinition = latestDefQuery.data ?? target;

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
      adminApi.rollbackDefinition(key, revisionNo, {
        version,
        reason: reason?.trim() || undefined,
      }),
    onSuccess: (res, variables) => {
      if (res.definition) {
        // 立即同步乐观锁版本，防止连续回滚发送陈旧 version
        queryClient.setQueryData(['definition-detail-for-revisions', variables.key], res.definition);
      }
      void queryClient.invalidateQueries({ queryKey: ['definitions'] });
      void queryClient.invalidateQueries({ queryKey: ['definition-revisions', variables.key] });
      void queryClient.invalidateQueries({ queryKey: ['definition-revisions-latest', variables.key] });
      if (activeDefKeyRef.current !== variables.key) {
        return;
      }
      setRollbackTargetRev(null);
      setRollbackReason('');
      setActionError(null);
      if (res.definition) {
        onRolledBack(res.definition, variables.revisionNo);
      }
    },
    onError: (err, variables) => {
      if (activeDefKeyRef.current !== variables.key) {
        return;
      }
      if (err instanceof AdminApiError && err.status === 409) {
        void queryClient.invalidateQueries({ queryKey: ['definition-detail-for-revisions', variables.key] });
        void queryClient.invalidateQueries({ queryKey: ['definition-revisions', variables.key] });
        void queryClient.invalidateQueries({ queryKey: ['definition-revisions-latest', variables.key] });
        setActionError(`发生乐观锁版本冲突（${err.message}），已自动刷新最新版本，请核对后重试。`);
      } else {
        setActionError(err instanceof AdminApiError ? err.message : '回滚历史版本失败');
      }
    },
  });

  const items = revisionsQuery.data?.items ?? [];
  const total = revisionsQuery.data?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(total / size));
  const latestRevisionNo =
    latestRevisionQuery.data?.items?.[0]?.revisionNo ??
    (page === 1 && actionFilter === '' && items.length > 0 ? items[0].revisionNo : undefined);

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3.5 py-2.5">
          <div className="flex items-center gap-2">
            <label htmlFor="rev-action-filter" className="text-xs text-[var(--text-secondary)]">
              变更动作
            </label>
            <select
              id="rev-action-filter"
              value={actionFilter}
              onChange={(e) => {
                setActionFilter(e.target.value as DefinitionRevisionAction | '');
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
              当前主体缺少 <code className="font-mono-tabular">ateng-job:definition:write</code> 权限，仅可查看修订审计记录，回滚操作已隐藏。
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
            加载修订历史失败：{revisionsQuery.error instanceof Error ? revisionsQuery.error.message : '未知错误'}
          </div>
        ) : items.length === 0 ? (
          <div className="flex flex-col items-center justify-center gap-2 py-12 text-center text-sm text-[var(--text-muted)]">
            <History className="size-6 opacity-50" aria-hidden="true" />
            <p>暂无匹配的变更修订记录</p>
          </div>
        ) : (
          <ol data-testid="revision-timeline" className="space-y-3">
            {items.map((rev) => (
              <RevisionTimelineCard
                key={rev.id ?? rev.revisionNo}
                rev={rev}
                isLatest={latestRevisionNo !== undefined && rev.revisionNo === latestRevisionNo}
                canWrite={canWrite}
                expandedSnapshot={expandedSnapshotRev === rev.revisionNo}
                snapshotLoading={
                  expandedSnapshotRev === rev.revisionNo && snapshotQuery.isLoading
                }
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
                rollbackPending={rollbackMutation.isPending || latestDefQuery.isLoading}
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
                  if (rev.revisionNo !== undefined && definitionKey) {
                    rollbackMutation.mutate({
                      key: definitionKey,
                      revisionNo: rev.revisionNo,
                      version: currentDefinition?.version,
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
  );
}

interface RevisionTimelineCardProps {
  rev: DefinitionRevisionSummaryResponse;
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
}

function RevisionTimelineCard({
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
}: RevisionTimelineCardProps) {
  const actionMeta = rev.action ? REVISION_ACTION_META[rev.action] : { label: '变更', tone: 'neutral' as const };
  const diffRows = formatRevisionDiffRows(rev.diff);

  return (
    <li
      data-testid={`revision-item-${rev.revisionNo}`}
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
              aria-label={`回滚至版本 #${rev.revisionNo}`}
              onClick={onStartRollback}
            >
              <RotateCcw className="size-3.5" aria-hidden="true" />
              回滚至此版本
            </Button>
          )}
        </div>
      </div>

      {/* 回滚二次确认内联表单 */}
      {confirmingRollback && (
        <div className="console-reveal-in space-y-2.5 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-xs">
          <p className="font-semibold text-amber-800 dark:text-amber-200">
            确认追加式回滚至版本 #{rev.revisionNo}？将生成全新修订号并覆盖当前定义配置。
          </p>
          <div className="space-y-1">
            <label htmlFor={`rollback-reason-${rev.revisionNo}`} className="block text-[11px] text-[var(--text-secondary)]">
              回滚原因（可选，记入审计日志）
            </label>
            <input
              id={`rollback-reason-${rev.revisionNo}`}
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

      {/* 字段级 Diff 高亮明细 */}
      {diffRows.length === 0 ? (
        <p className="text-[11px] text-[var(--text-muted)]">无受管配置字段变更明细</p>
      ) : (
        <div className="space-y-1.5">
          {diffRows.map((row) => (
            <div
              key={row.field}
              data-testid={`revision-diff-${rev.revisionNo}-${row.field}`}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 text-xs"
            >
              <div className="mb-1.5 flex items-center justify-between gap-2">
                <span className="font-mono-tabular font-semibold text-[var(--text-primary)]">
                  {row.label}
                </span>
                <Badge
                  tone={
                    row.changeType === 'added'
                      ? 'ok'
                      : row.changeType === 'removed'
                        ? 'danger'
                        : 'info'
                  }
                >
                  {row.changeType === 'added'
                    ? '新增'
                    : row.changeType === 'removed'
                      ? '清空'
                      : '修改'}
                </Badge>
              </div>
              <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                <div className="rounded-md border border-rose-500/25 bg-rose-500/[0.06] px-2.5 py-1.5">
                  <span className="mb-0.5 block text-[10px] font-semibold text-rose-700 dark:text-rose-300">
                    变更前
                  </span>
                  <pre className="overflow-x-auto whitespace-pre-wrap break-all font-mono-tabular text-[11px] text-rose-800 dark:text-rose-200">
                    {row.beforeDisplay}
                  </pre>
                </div>
                <div className="rounded-md border border-emerald-500/25 bg-emerald-500/[0.06] px-2.5 py-1.5">
                  <span className="mb-0.5 block text-[10px] font-semibold text-emerald-700 dark:text-emerald-300">
                    变更后
                  </span>
                  <pre className="overflow-x-auto whitespace-pre-wrap break-all font-mono-tabular text-[11px] text-emerald-800 dark:text-emerald-200">
                    {row.afterDisplay}
                  </pre>
                </div>
              </div>
            </div>
          ))}
        </div>
      )}

      {expandedSnapshot && (
        <div className="console-reveal-in space-y-1">
          <p className="text-[11px] font-medium text-[var(--text-secondary)]">
            版本 #{rev.revisionNo} 完整受管配置快照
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
