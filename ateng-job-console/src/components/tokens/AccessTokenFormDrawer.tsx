/**
 * 新建与在线编辑托管 AccessToken 表单抽屉（支持权限快捷预设、6 项权限勾选、工作组数据域、管理权铁律守卫与过期时间选择）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import { AlertCircle, ShieldAlert, ShieldCheck, Sparkles } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  JOB_PERMISSIONS,
  type AccessTokenItemResponse,
  type CreateAccessTokenResponse,
  type JobPermissionCode,
} from '../../api/types';
import { useConsole } from '../../context/ConsoleContext';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { Switch } from '../ui/Switch';
import { DateTimePickerField } from '../ui/DateTimePickerField';
import {
  ACCESS_TOKEN_PERMISSION_ITEMS,
  ACCESS_TOKEN_PERMISSION_PRESETS,
  ALL_JOB_PERMISSION_COUNT,
} from './permissionMeta';

export interface AccessTokenFormDrawerProps {
  open: boolean;
  editing: AccessTokenItemResponse | null;
  isSelfToken: boolean;
  readOnly?: boolean;
  onOpenChange: (open: boolean) => void;
  onCreated: (created: CreateAccessTokenResponse) => void;
  onUpdated: (updated: AccessTokenItemResponse) => void;
}

const EXPIRY_PRESETS: Array<{ label: string; deltaMs: number | null }> = [
  { label: '永不过期', deltaMs: null },
  { label: '24 小时', deltaMs: 24 * 60 * 60 * 1000 },
  { label: '7 天', deltaMs: 7 * 24 * 60 * 60 * 1000 },
  { label: '30 天', deltaMs: 30 * 24 * 60 * 60 * 1000 },
  { label: '90 天', deltaMs: 90 * 24 * 60 * 60 * 1000 },
];

function parseWorkerGroupsInput(raw: string): { groups: string[]; hasEmptySegment: boolean } {
  const trimmed = raw.trim().replace(/^[,，\s]+|[,，\s]+$/g, '');
  if (trimmed.length === 0) {
    return { groups: [], hasEmptySegment: false };
  }
  const segments = trimmed.split(/[,，\n]/);
  const groups: string[] = [];
  const seen = new Set<string>();
  for (const seg of segments) {
    const clean = seg.trim();
    if (clean.length === 0) {
      continue;
    }
    if (!seen.has(clean)) {
      seen.add(clean);
      groups.push(clean);
    }
  }
  return { groups, hasEmptySegment: false };
}

export function AccessTokenFormDrawer({
  open,
  editing,
  isSelfToken,
  readOnly = false,
  onOpenChange,
  onCreated,
  onUpdated,
}: AccessTokenFormDrawerProps) {
  const { availableWorkerGroups } = useConsole();
  const isEdit = editing !== null;
  const initialSnapshotRef = useRef('');

  const [principalId, setPrincipalId] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [permissions, setPermissions] = useState<JobPermissionCode[]>([
    JOB_PERMISSIONS.READ,
    JOB_PERMISSIONS.LOG_READ,
  ]);
  const [workerGroupsText, setWorkerGroupsText] = useState('');
  const [canManageTokens, setCanManageTokens] = useState(false);
  const [expiresAt, setExpiresAt] = useState<number | undefined>(undefined);
  const [expiresRawError, setExpiresRawError] = useState(false);
  const [description, setDescription] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setErrorMessage(null);
    setExpiresRawError(false);
    setSubmitting(false);
    if (editing) {
      const perms = editing.permissions.filter((p): p is JobPermissionCode =>
        ACCESS_TOKEN_PERMISSION_ITEMS.some((item) => item.code === p),
      );
      setPrincipalId(editing.principalId);
      setDisplayName(editing.displayName);
      setPermissions(perms);
      setWorkerGroupsText(editing.allowedWorkerGroups.join(', '));
      setCanManageTokens(editing.canManageTokens);
      setExpiresAt(editing.expiresAt ?? undefined);
      setDescription(editing.description ?? '');
      initialSnapshotRef.current = JSON.stringify({
        principalId: editing.principalId,
        displayName: editing.displayName,
        permissions: perms,
        workerGroupsText: editing.allowedWorkerGroups.join(', '),
        canManageTokens: editing.canManageTokens,
        expiresAt: editing.expiresAt ?? undefined,
        description: editing.description ?? '',
      });
    } else {
      const defaultPerms: JobPermissionCode[] = [JOB_PERMISSIONS.READ, JOB_PERMISSIONS.LOG_READ];
      setPrincipalId('');
      setDisplayName('');
      setPermissions(defaultPerms);
      setWorkerGroupsText('');
      setCanManageTokens(false);
      setExpiresAt(undefined);
      setDescription('');
      initialSnapshotRef.current = JSON.stringify({
        principalId: '',
        displayName: '',
        permissions: defaultPerms,
        workerGroupsText: '',
        canManageTokens: false,
        expiresAt: undefined,
        description: '',
      });
    }
  }, [editing, open]);

  const currentSnapshot = JSON.stringify({
    principalId,
    displayName,
    permissions,
    workerGroupsText,
    canManageTokens,
    expiresAt,
    description,
  });
  const isDirty = open && !readOnly && initialSnapshotRef.current !== '' && currentSnapshot !== initialSnapshotRef.current;

  const toggleWorkerGroupChip = (group: string) => {
    if (readOnly || (isSelfToken && canManageTokens)) return;
    const current = parseWorkerGroupsInput(workerGroupsText).groups;
    const next = current.includes(group)
      ? current.filter((g) => g !== group)
      : [...current, group];
    setWorkerGroupsText(next.join(', '));
  };

  const parsedGroups = useMemo(() => parseWorkerGroupsInput(workerGroupsText), [workerGroupsText]);
  const hasAllSixPermissions = permissions.length === ALL_JOB_PERMISSION_COUNT;
  const eligibleForTokenManagement = hasAllSixPermissions && parsedGroups.groups.length === 0;

  // 若权限或工作组不再满足全局运维管理员约束，自动复位管理权开关（非自身会话）
  useEffect(() => {
    if (!eligibleForTokenManagement && canManageTokens && !isSelfToken) {
      setCanManageTokens(false);
    }
  }, [canManageTokens, eligibleForTokenManagement, isSelfToken]);

  const togglePermission = (code: JobPermissionCode) => {
    if (isSelfToken && canManageTokens) {
      return;
    }
    setPermissions((prev) =>
      prev.includes(code) ? prev.filter((item) => item !== code) : [...prev, code],
    );
  };

  const applyPreset = (presetPerms: JobPermissionCode[]) => {
    if (isSelfToken && canManageTokens) {
      return;
    }
    setPermissions([...presetPerms]);
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setErrorMessage(null);

    const trimmedPrincipal = principalId.trim();
    if (!isEdit && trimmedPrincipal.length === 0) {
      setErrorMessage('请填写主体标识（principalId），例如 demo-viewer 或 ops-alice');
      return;
    }
    if (permissions.length === 0) {
      setErrorMessage('请至少勾选 1 项权限原子');
      return;
    }
    if (parsedGroups.hasEmptySegment) {
      setErrorMessage('工作组白名单中存在多余分隔符或空白项，请清理后再提交');
      return;
    }
    if (expiresRawError || (expiresAt !== undefined && Number.isNaN(expiresAt))) {
      setErrorMessage('过期时间格式非法，请使用 YYYY/MM/DD HH:mm:ss 或通过日历选择');
      return;
    }
    if (canManageTokens && !eligibleForTokenManagement) {
      setErrorMessage('仅允许向拥有全部 6 项权限且不限工作组的全局运维令牌授予访问令牌管理权');
      return;
    }

    setSubmitting(true);
    try {
      if (isEdit && editing) {
        const updated = await adminApi.updateAccessToken(editing.id, {
          displayName: displayName.trim() || editing.principalId,
          permissions,
          allowedWorkerGroups: parsedGroups.groups,
          canManageTokens,
          description: description.trim() || null,
          expiresAt: expiresAt ?? null,
        });
        onUpdated(updated);
        onOpenChange(false);
      } else {
        const created = await adminApi.createAccessToken({
          principalId: trimmedPrincipal,
          displayName: displayName.trim() || trimmedPrincipal,
          permissions,
          allowedWorkerGroups: parsedGroups.groups,
          canManageTokens,
          description: description.trim() || null,
          expiresAt: expiresAt ?? null,
        });
        onCreated(created);
        onOpenChange(false);
      }
    } catch (err) {
      setErrorMessage(err instanceof AdminApiError ? err.message : '保存访问令牌失败，请稍后重试');
    } finally {
      setSubmitting(false);
    }
  };

  const formId = 'access-token-form';

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      dirty={isDirty && !submitting}
      maxWidthClass="max-w-xl"
      title={
        readOnly && editing
          ? `查看访问令牌详情（已吊销）：${editing.principalId}`
          : isEdit
            ? '编辑访问令牌元数据'
            : '签发新访问令牌'
      }
      description={
        isEdit && editing
          ? `公开前缀：${editing.tokenPrefix} · ${readOnly ? '只读审计详情' : '在线调整不改变原密钥值'}`
          : '签发后仅展示一次 ajk_ 明文令牌，服务端数据库仅持久化 SHA-256 哈希'
      }
      footer={
        readOnly ? (
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
            关闭
          </Button>
        ) : (
          <>
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
              取消
            </Button>
            <Button type="submit" form={formId} variant="primary" disabled={submitting}>
              {submitting ? '提交中...' : isEdit ? '保存更改' : '立即签发令牌'}
            </Button>
          </>
        )
      }
    >
      <form id={formId} onSubmit={handleSubmit} className="space-y-5" noValidate>
        <fieldset disabled={readOnly} className="space-y-5">
        {errorMessage && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-xl border border-rose-500/40 bg-rose-500/10 px-3 py-2.5 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{errorMessage}</span>
          </div>
        )}

        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <label
              htmlFor="token-principal-id"
              className="block text-xs font-medium text-[var(--text-primary)]"
            >
              主体标识（principalId） <span className="text-[var(--status-danger)]">*</span>
            </label>
            <input
              id="token-principal-id"
              type="text"
              value={principalId}
              disabled={isEdit}
              onChange={(e) => setPrincipalId(e.target.value)}
              placeholder="如 demo-viewer / ops-alice"
              maxLength={128}
              className="console-field-input h-9 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 font-mono-tabular text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] disabled:cursor-not-allowed disabled:opacity-60"
            />
            <p className="text-[11px] text-[var(--text-muted)]">
              {isEdit
                ? '创建后永久不可变，以保障操作审计归因连续。'
                : '写入 updated_by / triggered_by；同一主体可签发多条令牌实现无停机轮换。'}
            </p>
          </div>

          <div className="space-y-1.5">
            <label
              htmlFor="token-display-name"
              className="block text-xs font-medium text-[var(--text-primary)]"
            >
              展示名称
            </label>
            <input
              id="token-display-name"
              type="text"
              value={displayName}
              onChange={(e) => setDisplayName(e.target.value)}
              placeholder="缺省同 principalId"
              maxLength={255}
              className="console-field-input h-9 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
            />
            <p className="text-[11px] text-[var(--text-muted)]">
              控制台顶栏与审计明细展示的可读名称。
            </p>
          </div>
        </div>

        {/* 权限快捷预设 + 6 项权限原子勾选 */}
        <div className="space-y-2.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-xs font-medium text-[var(--text-primary)]">
              授权权限原子（6 项） <span className="text-[var(--status-danger)]">*</span>
            </span>
            <div className="flex flex-wrap items-center gap-1.5">
              <span className="inline-flex items-center gap-1 text-[11px] text-[var(--text-muted)]">
                <Sparkles className="size-3" aria-hidden="true" />
                快捷预设：
              </span>
              {ACCESS_TOKEN_PERMISSION_PRESETS.map((preset) => (
                <button
                  key={preset.id}
                  type="button"
                  disabled={isSelfToken && canManageTokens}
                  onClick={() => applyPreset(preset.permissions)}
                  className="rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 py-0.5 text-[11px] font-medium text-[var(--text-secondary)] transition-colors hover:border-[var(--brand)] hover:text-[var(--brand)] cursor-pointer disabled:cursor-not-allowed disabled:opacity-50"
                >
                  {preset.label}
                </button>
              ))}
            </div>
          </div>

          <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
            {ACCESS_TOKEN_PERMISSION_ITEMS.map((item) => {
              const checked = permissions.includes(item.code);
              const locked = isSelfToken && canManageTokens;
              return (
                <label
                  key={item.code}
                  className={`flex items-start gap-2.5 rounded-xl border px-3 py-2.5 transition-colors ${
                    checked
                      ? 'border-[var(--brand)]/50 bg-[var(--brand-soft)]/50'
                      : 'border-[var(--border-subtle)] bg-[var(--surface-canvas)]/50 hover:bg-[var(--surface-hover)]/50'
                  } ${locked ? 'cursor-not-allowed opacity-70' : 'cursor-pointer'}`}
                >
                  <input
                    type="checkbox"
                    checked={checked}
                    disabled={locked}
                    onChange={() => togglePermission(item.code)}
                    className="mt-0.5 size-4 shrink-0 accent-[var(--brand)]"
                  />
                  <div className="min-w-0 space-y-0.5">
                    <div className="flex items-center gap-1.5">
                      <span className="text-xs font-medium text-[var(--text-primary)]">{item.label}</span>
                    </div>
                    <p className="font-mono-tabular text-[10px] text-[var(--brand)]">{item.code}</p>
                    <p className="text-[11px] leading-snug text-[var(--text-muted)]">{item.desc}</p>
                  </div>
                </label>
              );
            })}
          </div>
        </div>

        {/* 工作组数据域白名单 */}
        <div className="space-y-1.5">
          <label
            htmlFor="token-worker-groups"
            className="block text-xs font-medium text-[var(--text-primary)]"
          >
            受限工作组数据域（allowedWorkerGroups）
          </label>
          <input
            id="token-worker-groups"
            type="text"
            value={workerGroupsText}
            disabled={readOnly || (isSelfToken && canManageTokens)}
            onChange={(e) => setWorkerGroupsText(e.target.value)}
            placeholder="留空表示不限制工作组；多个组以英文逗号分隔，例如 demo, orders"
            className="console-field-input h-9 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 font-mono-tabular text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)] disabled:cursor-not-allowed disabled:opacity-60"
          />
          {!readOnly && availableWorkerGroups.length > 0 && !(isSelfToken && canManageTokens) && (
            <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
              <span className="text-[11px] text-[var(--text-muted)]">已有工作组快选：</span>
              {availableWorkerGroups.map((group) => {
                const selected = parsedGroups.groups.includes(group);
                return (
                  <button
                    key={group}
                    type="button"
                    onClick={() => toggleWorkerGroupChip(group)}
                    className={`rounded-md border px-2 py-0.5 font-mono-tabular text-[11px] transition-colors cursor-pointer ${
                      selected
                        ? 'border-[var(--brand)] bg-[var(--brand-soft)] font-semibold text-[var(--brand)]'
                        : 'border-[var(--border-subtle)] bg-[var(--surface-canvas)] text-[var(--text-secondary)] hover:border-[var(--brand)]/50 hover:text-[var(--text-primary)]'
                    }`}
                  >
                    {group}
                  </button>
                );
              })}
            </div>
          )}
          <p className="text-[11px] text-[var(--text-muted)]">
            填写后，该令牌在任务定义、执行历史、工作流与 SSE 日志流中仅可访问指定工作组内的资源。
          </p>
        </div>

        {/* 访问令牌管理权开关（严守 ADR-0014 全局全权铁律） */}
        <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--surface-canvas)]/60 p-3.5 space-y-2">
          <div className="flex items-center justify-between gap-3">
            <div className="flex items-center gap-2">
              {canManageTokens ? (
                <ShieldCheck className="size-4 shrink-0 text-[var(--brand)]" aria-hidden="true" />
              ) : (
                <ShieldAlert className="size-4 shrink-0 text-[var(--text-muted)]" aria-hidden="true" />
              )}
              <div>
                <p className="text-xs font-semibold text-[var(--text-primary)]">授予访问令牌管理权（canManageTokens）</p>
                <p className="text-[11px] text-[var(--text-muted)]">
                  允许登录独立控制台后签发、编辑与吊销其他托管访问令牌。
                </p>
              </div>
            </div>
            <Switch
              checked={canManageTokens}
              disabled={!eligibleForTokenManagement || (isSelfToken && canManageTokens)}
              onCheckedChange={setCanManageTokens}
              ariaLabel="授予访问令牌管理权"
            />
          </div>
          {!eligibleForTokenManagement && (
            <p className="text-[11px] text-amber-700 dark:text-amber-300">
              防越权约束：仅当同时勾选全部 6 项权限且未限制工作组时，才允许开启令牌管理权。
            </p>
          )}
          {isSelfToken && canManageTokens && (
            <p className="text-[11px] text-amber-700 dark:text-amber-300">
              当前会话正在使用此令牌，已锁定权限与管理权以防锁死自身访问；如需降权请切换至引导根令牌或其他管理员令牌。
            </p>
          )}
        </div>

        {/* 有效期 */}
        <div className="space-y-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <label htmlFor="token-expires-at" className="text-xs font-medium text-[var(--text-primary)]">
              过期时间（可选，留空表示永不过期）
            </label>
            <div className="flex flex-wrap items-center gap-1">
              {EXPIRY_PRESETS.map((preset) => (
                <button
                  key={preset.label}
                  type="button"
                  onClick={() => {
                    setExpiresRawError(false);
                    if (preset.deltaMs === null) {
                      setExpiresAt(undefined);
                    } else {
                      const next = Math.ceil((Date.now() + preset.deltaMs) / 1000) * 1000;
                      setExpiresAt(next);
                    }
                  }}
                  className="rounded-md border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-2 py-0.5 text-[11px] text-[var(--text-secondary)] transition-colors hover:border-[var(--brand)] hover:text-[var(--brand)] cursor-pointer"
                >
                  {preset.label}
                </button>
              ))}
            </div>
          </div>
          <DateTimePickerField
            id="token-expires-at"
            label="访问令牌过期时间"
            epochMs={expiresAt}
            invalid={expiresRawError}
            placeholder="留空表示永不过期"
            onCommit={(nextMs, rawText) => {
              if (Number.isNaN(nextMs)) {
                setExpiresRawError(true);
                return;
              }
              setExpiresRawError(rawText.trim().length > 0 && nextMs === undefined);
              setExpiresAt(nextMs);
            }}
          />
        </div>

        {/* 备注 */}
        <div className="space-y-1.5">
          <label
            htmlFor="token-description"
            className="block text-xs font-medium text-[var(--text-primary)]"
          >
            用途备注（可选）
          </label>
          <textarea
            id="token-description"
            rows={2}
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            maxLength={1024}
            placeholder="记录凭据分发对象、使用场景或预期轮换周期"
            className="console-field-input w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-canvas)] px-3 py-2 text-xs text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
          />
        </div>
        </fieldset>
      </form>
    </Dialog>
  );
}
