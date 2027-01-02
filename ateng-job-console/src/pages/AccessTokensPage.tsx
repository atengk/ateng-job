/**
 * 独立服务端托管 AccessToken 管理主页面（ADR-0014：仅 ateng-job-server ACCESS_TOKEN 非嵌入态且具备管理权可见）。
 *
 * <p>包含：顶部只读环境变量引导根令牌保护卡、状态筛选（全部/有效/已过期/已吊销）与关键词搜索、
 * 响应式托管令牌明细表、新建/在线编辑抽屉、一次性明文复制弹窗与二次确认永久吊销弹窗。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { useEffect, useMemo, useState } from 'react';
import { useSearchParams } from 'react-router';
import { keepPreviousData, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Clock,
  Eye,
  KeyRound,
  Lock,
  Pencil,
  Plus,
  RefreshCw,
  Search,
  ShieldCheck,
  ShieldOff,
} from 'lucide-react';
import { adminApi } from '../api/client';
import {
  isReadOnlyPermissions,
  type AccessTokenItemResponse,
  type AccessTokenStatus,
  type CreateAccessTokenResponse,
} from '../api/types';
import { useConsole } from '../context/ConsoleContext';
import { useDebouncedValue } from '../hooks/useDebouncedValue';
import { formatEpochMs } from '../utils/format';
import { Badge } from '../components/ui/Badge';
import { Button } from '../components/ui/Button';
import { PaginationBar } from '../components/ui/PaginationBar';
import {
  QueryErrorBanner,
  TableFetchingBar,
  TableSkeletonRows,
} from '../components/ui/TableStates';
import { cn } from '../components/ui/cn';
import { AccessTokenFormDrawer } from '../components/tokens/AccessTokenFormDrawer';
import { TokenPlaintextRevealDialog } from '../components/tokens/TokenPlaintextRevealDialog';
import { RevokeTokenDialog } from '../components/tokens/RevokeTokenDialog';
import {
  ALL_JOB_PERMISSION_COUNT,
  getPermissionShortLabel,
  sortPermissionsForDisplay,
} from '../components/tokens/permissionMeta';

const STATUS_TABS: Array<{ value: AccessTokenStatus | ''; label: string }> = [
  { value: '', label: '全部' },
  { value: 'ACTIVE', label: '有效' },
  { value: 'EXPIRED', label: '已过期' },
  { value: 'REVOKED', label: '已吊销' },
];

function renderStatusBadge(status: AccessTokenStatus) {
  switch (status) {
    case 'ACTIVE':
      return <Badge tone="ok">有效</Badge>;
    case 'EXPIRED':
      return <Badge tone="warn">已过期</Badge>;
    case 'REVOKED':
      return <Badge tone="danger">已吊销</Badge>;
  }
}

export function AccessTokensPage() {
  const { notify, refetchBootstrap } = useConsole();
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();

  const [statusFilter, setStatusFilter] = useState<AccessTokenStatus | ''>(() => {
    const raw = searchParams.get('status');
    return raw === 'ACTIVE' || raw === 'EXPIRED' || raw === 'REVOKED' ? raw : '';
  });
  const [keyword, setKeyword] = useState(() => searchParams.get('keyword') ?? '');
  const debouncedKeyword = useDebouncedValue(keyword, 250);
  const [page, setPage] = useState(() => {
    const n = Number(searchParams.get('page'));
    return Number.isInteger(n) && n > 0 ? n : 1;
  });
  const [size, setSize] = useState(() => {
    const n = Number(searchParams.get('size'));
    return Number.isInteger(n) && n > 0 ? n : 20;
  });

  // 同步筛选与分页至 URL，刷新或分享链接可保持视图状态
  useEffect(() => {
    const next = new URLSearchParams();
    if (statusFilter) next.set('status', statusFilter);
    if (debouncedKeyword.trim()) next.set('keyword', debouncedKeyword.trim());
    if (page > 1) next.set('page', String(page));
    if (size !== 20) next.set('size', String(size));
    if (next.toString() !== searchParams.toString()) {
      setSearchParams(next, { replace: true });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [statusFilter, debouncedKeyword, page, size]);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [drawerReadOnly, setDrawerReadOnly] = useState(false);
  const [editing, setEditing] = useState<AccessTokenItemResponse | null>(null);
  const [revealed, setRevealed] = useState<CreateAccessTokenResponse | null>(null);
  const [revokeTarget, setRevokeTarget] = useState<AccessTokenItemResponse | null>(null);

  const listQuery = useQuery({
    queryKey: ['access-tokens', statusFilter, debouncedKeyword.trim(), page, size],
    queryFn: () =>
      adminApi.listAccessTokens({
        status: statusFilter,
        keyword: debouncedKeyword.trim() || undefined,
        page,
        size,
      }),
    placeholderData: keepPreviousData,
  });

  const data = listQuery.data;
  const items = data?.items ?? [];
  const total = data?.total ?? 0;
  const totalPages = Math.max(1, Math.ceil(total / size));

  // 当翻页后筛选或吊销导致总页数缩小时，自动校正页码避免停留空页
  useEffect(() => {
    if (!listQuery.isLoading && data && page > totalPages) {
      setPage(totalPages);
    }
  }, [data, listQuery.isLoading, page, totalPages]);
  const currentTokenId = data?.currentTokenId ?? null;
  const currentIsBootstrapRoot = Boolean(data?.currentIsBootstrapRoot);
  const bootstrapRoot = data?.bootstrapRoot;

  const editingIsSelf = useMemo(
    () => Boolean(editing && !currentIsBootstrapRoot && currentTokenId && editing.id === currentTokenId),
    [currentIsBootstrapRoot, currentTokenId, editing],
  );

  const invalidateList = () => {
    void queryClient.invalidateQueries({ queryKey: ['access-tokens'] });
  };

  return (
    <div className="space-y-4">
      {/* 1. 环境变量引导根令牌只读提示卡 */}
      <section
        aria-label="环境变量引导根令牌状态"
        className="console-card rounded-2xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-4"
      >
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="flex items-start gap-3">
            <div className="flex size-9 shrink-0 items-center justify-center rounded-xl bg-[var(--brand-soft)] text-[var(--brand)]">
              <Lock className="size-4" aria-hidden="true" />
            </div>
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <h2 className="text-sm font-semibold text-[var(--text-primary)]">
                  引导根令牌（受系统保护，不可在界面编辑或吊销）
                </h2>
                <Badge tone="ok">生效中</Badge>
                {currentIsBootstrapRoot && <Badge tone="info">当前会话</Badge>}
              </div>
              <p className="text-xs leading-relaxed text-[var(--text-secondary)]">
                由环境变量{' '}
                <code className="rounded bg-[var(--surface-canvas)] px-1.5 py-0.5 font-mono-tabular text-[11px] text-[var(--text-primary)]">
                  {bootstrapRoot?.envVarName ?? 'ATENG_JOB_SERVER_STATIC_TOKEN'}
                </code>{' '}
                注入，主体标识{' '}
                <code className="font-mono-tabular text-[var(--text-primary)]">
                  {bootstrapRoot?.principalId ?? 'server-admin'}
                </code>
                （{bootstrapRoot?.displayName ?? 'Server Admin'}），恒持有全部 6 项权限与令牌管理权，保障集群永不锁死。
              </p>
            </div>
          </div>

          <Button
            type="button"
            variant="primary"
            size="sm"
            onClick={() => {
              setEditing(null);
              setDrawerReadOnly(false);
              setDrawerOpen(true);
            }}
          >
            <Plus className="size-3.5" aria-hidden="true" />
            签发访问令牌
          </Button>
        </div>
      </section>

      {/* 2. 筛选工具栏 */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div
          role="tablist"
          aria-label="按令牌状态筛选"
          className="inline-flex items-center rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-1"
        >
          {STATUS_TABS.map((tab) => {
            const active = statusFilter === tab.value;
            return (
              <button
                key={tab.label}
                type="button"
                role="tab"
                aria-selected={active}
                onClick={() => {
                  setStatusFilter(tab.value);
                  setPage(1);
                }}
                className={cn(
                  'rounded-lg px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer',
                  active
                    ? 'bg-[var(--brand)] text-[var(--brand-foreground)] shadow-2xs'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]',
                )}
              >
                {tab.label}
              </button>
            );
          })}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <div className="relative">
            <Search
              className="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-[var(--text-muted)]"
              aria-hidden="true"
            />
            <input
              type="search"
              value={keyword}
              onChange={(e) => {
                setKeyword(e.target.value);
                setPage(1);
              }}
              aria-label="搜索访问令牌"
              placeholder="搜索 principalId / 名称 / 前缀 / 备注"
              className="console-field-input h-8 w-64 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] pl-8 pr-3 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
            />
          </div>
          <Button
            type="button"
            variant="secondary"
            size="sm"
            onClick={() => void listQuery.refetch()}
            disabled={listQuery.isFetching}
          >
            <RefreshCw className={cn('size-3.5', listQuery.isFetching && 'animate-spin')} aria-hidden="true" />
            刷新
          </Button>
        </div>
      </div>

      {/* 3. 托管访问令牌响应式明细表 */}
      <section className="console-card overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--surface-panel)]">
        <TableFetchingBar active={listQuery.isFetching && !listQuery.isLoading} />
        <div
          tabIndex={0}
          role="region"
          aria-label="托管访问令牌列表"
          className="console-table-scroll overflow-x-auto focus-visible:outline-2 focus-visible:outline-[var(--brand)]"
        >
          <table className="w-full min-w-[880px] border-collapse text-left text-xs">
            <thead className="sticky top-0 z-10 border-b border-[var(--border-subtle)] bg-[var(--surface-canvas)]/95 text-[11px] font-semibold text-[var(--text-muted)] backdrop-blur-xs">
              <tr>
                <th scope="col" className="px-2.5 py-3 pl-4 whitespace-nowrap">主体标识 / 展示名称</th>
                <th scope="col" className="px-2.5 py-3 whitespace-nowrap">凭据前缀</th>
                <th scope="col" className="px-2.5 py-3 whitespace-nowrap">状态</th>
                <th scope="col" className="px-2.5 py-3 whitespace-nowrap">权限与工作组数据域</th>
                <th scope="col" className="px-2.5 py-3 whitespace-nowrap">有效期 / 最近活跃</th>
                <th scope="col" className="px-2.5 py-3 whitespace-nowrap">审计归因</th>
                <th scope="col" className="px-2.5 py-3 pr-4 text-right whitespace-nowrap">操作</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[var(--border-subtle)]">
              {listQuery.isLoading ? (
                <TableSkeletonRows columns={7} rows={5} label="正在加载托管访问令牌..." />
              ) : listQuery.isError ? (
                <tr>
                  <td colSpan={7} className="p-4">
                    <QueryErrorBanner
                      title="加载访问令牌列表失败"
                      error={listQuery.error}
                      retrying={listQuery.isFetching}
                      onRetry={() => void listQuery.refetch()}
                    />
                  </td>
                </tr>
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={7} className="px-4 py-12 text-center">
                    <div className="mx-auto flex max-w-sm flex-col items-center gap-2">
                      <KeyRound className="size-7 text-[var(--text-muted)]/60" aria-hidden="true" />
                      <p className="text-xs font-medium text-[var(--text-secondary)]">暂无符合条件的托管访问令牌</p>
                      <p className="text-[11px] text-[var(--text-muted)]">
                        可点击右上角「签发访问令牌」创建只读体验、值班触发或平台运维凭据。
                      </p>
                    </div>
                  </td>
                </tr>
              ) : (
                items.map((item) => {
                  const isSelf = !currentIsBootstrapRoot && currentTokenId === item.id;
                  const isRevoked = item.status === 'REVOKED';
                  const readOnly = isReadOnlyPermissions(item.permissions);
                  const orderedPermissions = sortPermissionsForDisplay(item.permissions);
                  return (
                    <tr
                      key={item.id}
                      className="transition-colors hover:bg-[var(--surface-hover)]/50"
                    >
                      <td className="px-2.5 py-3 pl-4 align-top">
                        <div className="max-w-[13.5rem] space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="truncate font-mono-tabular text-[13px] font-semibold text-[var(--text-primary)]">
                              {item.principalId}
                            </span>
                            {isSelf && <Badge tone="info">当前会话</Badge>}
                            {item.canManageTokens && (
                              <Badge tone="info">
                                <ShieldCheck className="size-3" aria-hidden="true" />
                                令牌管理员
                              </Badge>
                            )}
                          </div>
                          <p className="truncate text-xs text-[var(--text-secondary)]">
                            {item.displayName}
                          </p>
                          {item.description && (
                            <p
                              title={item.description}
                              className="truncate text-[11px] text-[var(--text-muted)]"
                            >
                              {item.description}
                            </p>
                          )}
                        </div>
                      </td>

                      <td className="px-2.5 py-3 align-top whitespace-nowrap">
                        <code className="rounded bg-[var(--surface-canvas)] px-2 py-1 font-mono-tabular text-[11px] text-[var(--text-primary)]">
                          {item.tokenPrefix}••••••••
                        </code>
                      </td>

                      <td className="px-2.5 py-3 align-top whitespace-nowrap">
                        {renderStatusBadge(item.status)}
                      </td>

                      <td className="px-2.5 py-3 align-top">
                        <div className="max-w-[15rem] space-y-1.5">
                          <div
                            className="flex flex-wrap items-center gap-1"
                            title={orderedPermissions.map((p) => `${getPermissionShortLabel(p)} (${p})`).join('、')}
                          >
                            {readOnly && (
                              <Badge tone="warn">
                                <Eye className="size-3" aria-hidden="true" />
                                只读
                              </Badge>
                            )}
                            {item.permissions.length === ALL_JOB_PERMISSION_COUNT ? (
                              <Badge tone="info">全权 ({ALL_JOB_PERMISSION_COUNT})</Badge>
                            ) : (
                              <>
                                {orderedPermissions.slice(0, 3).map((perm) => (
                                  <Badge key={perm} tone="neutral" className="font-mono-tabular">
                                    {getPermissionShortLabel(perm)}
                                  </Badge>
                                ))}
                                {orderedPermissions.length > 3 && (
                                  <span className="rounded bg-[var(--surface-canvas)] px-1.5 py-0.5 font-mono-tabular text-[10px] text-[var(--text-muted)]">
                                    +{orderedPermissions.length - 3}
                                  </span>
                                )}
                              </>
                            )}
                          </div>
                          <div className="flex flex-wrap items-center gap-1">
                            {item.allowedWorkerGroups.length === 0 ? (
                              <span className="text-[11px] text-[var(--text-muted)]">全部工作组</span>
                            ) : (
                              item.allowedWorkerGroups.map((group) => (
                                <Badge key={group} tone="neutral" className="font-mono-tabular">
                                  {group}
                                </Badge>
                              ))
                            )}
                          </div>
                        </div>
                      </td>

                      <td className="px-2.5 py-3 align-top whitespace-nowrap">
                        <div className="space-y-1 font-mono-tabular text-[11px]">
                          <p className="flex items-center gap-1 text-[var(--text-primary)]">
                            <Clock className="size-3 text-[var(--text-muted)]" aria-hidden="true" />
                            {item.expiresAt ? formatEpochMs(item.expiresAt) : '永不过期'}
                          </p>
                          <p className="text-[var(--text-muted)]">
                            活跃：{item.lastUsedAt ? formatEpochMs(item.lastUsedAt) : '尚未使用'}
                          </p>
                        </div>
                      </td>

                      <td className="px-2.5 py-3 align-top whitespace-nowrap">
                        <div className="space-y-1 text-[11px] text-[var(--text-muted)]">
                          <p>
                            签发：<span className="font-mono-tabular text-[var(--text-secondary)]">{item.createdBy}</span>
                          </p>
                          <p className="font-mono-tabular">{formatEpochMs(item.createdAt)}</p>
                          {item.revokedAt && (
                            <div className="pt-0.5 text-rose-600 dark:text-rose-400">
                              <p>
                                吊销：<span className="font-mono-tabular">{item.revokedBy ?? '—'}</span>
                              </p>
                              <p className="font-mono-tabular">{formatEpochMs(item.revokedAt)}</p>
                            </div>
                          )}
                        </div>
                      </td>

                      <td className="px-2.5 py-3 pr-4 align-top text-right whitespace-nowrap">
                        <div className="inline-flex items-center gap-1.5">
                          {isRevoked ? (
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              title="查看已吊销令牌的只读审计配置"
                              onClick={() => {
                                setEditing(item);
                                setDrawerReadOnly(true);
                                setDrawerOpen(true);
                              }}
                            >
                              <Eye className="size-3" aria-hidden="true" />
                              详情
                            </Button>
                          ) : (
                            <Button
                              type="button"
                              variant="secondary"
                              size="sm"
                              title="编辑名称、权限、工作组或过期时间"
                              onClick={() => {
                                setEditing(item);
                                setDrawerReadOnly(false);
                                setDrawerOpen(true);
                              }}
                            >
                              <Pencil className="size-3" aria-hidden="true" />
                              编辑
                            </Button>
                          )}
                          <Button
                            type="button"
                            variant="danger"
                            size="sm"
                            disabled={isRevoked || isSelf}
                            title={
                              isSelf
                                ? '禁止吊销当前会话正在使用的令牌，请切换至引导根令牌或其他管理员令牌'
                                : isRevoked
                                  ? '令牌已永久吊销'
                                  : '永久吊销此访问令牌'
                            }
                            onClick={() => setRevokeTarget(item)}
                          >
                            <ShieldOff className="size-3" aria-hidden="true" />
                            吊销
                          </Button>
                        </div>
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        {/* 统一分页条 */}
        <PaginationBar
          embedded
          page={page}
          size={size}
          total={total}
          onPageChange={setPage}
          onSizeChange={(nextSize) => {
            setSize(nextSize);
            setPage(1);
          }}
        />
      </section>

      {/* 新建 / 编辑抽屉 */}
      <AccessTokenFormDrawer
        open={drawerOpen}
        editing={editing}
        isSelfToken={editingIsSelf}
        readOnly={drawerReadOnly}
        onOpenChange={setDrawerOpen}
        onCreated={(created) => {
          setRevealed(created);
          invalidateList();
          notify('success', `已签发访问令牌 ${created.token.principalId}，请立即复制明文保存`);
        }}
        onUpdated={(updated) => {
          invalidateList();
          // 若修改了当前会话自身令牌（如展示名），同步刷新 /bootstrap 以即时更新顶栏主体展示
          if (!currentIsBootstrapRoot && currentTokenId && updated.id === currentTokenId) {
            refetchBootstrap();
          }
          notify('success', `已更新访问令牌 ${updated.principalId}`);
        }}
      />

      {/* 一次性明文展示与复制弹窗 */}
      <TokenPlaintextRevealDialog
        created={revealed}
        onClose={() => setRevealed(null)}
      />

      {/* 永久吊销二次确认弹窗 */}
      <RevokeTokenDialog
        target={revokeTarget}
        onOpenChange={(open) => {
          if (!open) setRevokeTarget(null);
        }}
        onRevoked={(revoked) => {
          invalidateList();
          notify('info', `已永久吊销访问令牌 ${revoked.principalId}（${revoked.tokenPrefix}）`);
        }}
      />
    </div>
  );
}
