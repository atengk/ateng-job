/**
 * 新建与编辑 JobDefinition 右侧抽屉（含处理器选择、6 位 Cron 实时预览与乐观锁 version 透传）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { AlertCircle } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  CreateDefinitionRequest,
  ExecutionMode,
  JobDefinitionResponse,
  MisfirePolicy,
  OverlappingPolicy,
  TriggerConfigPayload,
  TriggerType,
  UpdateDefinitionRequest,
} from '../../api/types';
import { parseTriggerConfig } from '../../utils/format';
import {
  HTTP_JOB_HANDLER_NAME,
  parseHttpJobParamsJson,
  serializeHttpJobDraft,
} from '../../utils/httpJobParams';
import { Dialog } from '../ui/Dialog';
import { Button } from '../ui/Button';
import { CronPreviewPanel } from './CronPreviewPanel';
import { HttpJobParamsEditor } from './HttpJobParamsEditor';

export interface DefinitionFormDrawerProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  editing: JobDefinitionResponse | null;
  onSaved: (saved: JobDefinitionResponse, isNew: boolean) => void;
}

const INPUT_CLASS =
  'console-field-input w-full rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-3 py-2 text-sm text-[var(--text-primary)] placeholder:text-[var(--text-muted)]';

const COMMON_ZONES = ['Asia/Shanghai', 'UTC', 'Asia/Tokyo', 'America/New_York', 'Europe/London'];

export function DefinitionFormDrawer({
  open,
  onOpenChange,
  editing,
  onSaved,
}: DefinitionFormDrawerProps) {
  const isNew = editing === null;

  const handlersQuery = useQuery({
    queryKey: ['handlers'],
    queryFn: () => adminApi.listHandlers(),
    enabled: open && isNew,
  });

  const calendarsQuery = useQuery({
    queryKey: ['calendars', 'picker'],
    queryFn: () => adminApi.listCalendars({ includeGlobal: true, page: 1, size: 100 }),
    enabled: open,
  });

  // 同名 calendarKey 按 TenantScope 租户优先于 global 归并，避免下拉框出现重复 value
  const resolvedCalendarOptions = useMemo(() => {
    const map = new Map<string, { calendarKey: string; displayName: string; isGlobal: boolean; overridesGlobal: boolean }>();
    for (const cal of calendarsQuery.data?.items ?? []) {
      if (!cal.calendarKey) continue;
      const existing = map.get(cal.calendarKey);
      const isGlobal = cal.tenantId === 'global';
      if (!existing) {
        map.set(cal.calendarKey, {
          calendarKey: cal.calendarKey,
          displayName: cal.displayName ?? cal.calendarKey,
          isGlobal,
          overridesGlobal: false,
        });
      } else if (existing.isGlobal && !isGlobal) {
        map.set(cal.calendarKey, {
          calendarKey: cal.calendarKey,
          displayName: cal.displayName ?? cal.calendarKey,
          isGlobal: false,
          overridesGlobal: true,
        });
      } else if (!existing.isGlobal && isGlobal) {
        existing.overridesGlobal = true;
      }
    }
    return Array.from(map.values()).sort((a, b) => a.calendarKey.localeCompare(b.calendarKey));
  }, [calendarsQuery.data]);

  const [definitionKey, setDefinitionKey] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [description, setDescription] = useState('');
  const [workerGroup, setWorkerGroup] = useState('default');
  const [handlerName, setHandlerName] = useState('');
  const [executionMode, setExecutionMode] = useState<ExecutionMode>('CLUSTER');
  const [shardMaxConcurrency, setShardMaxConcurrency] = useState(0);
  const [shardFailFast, setShardFailFast] = useState(false);
  const [shardReduceOnPartialFailure, setShardReduceOnPartialFailure] = useState(false);
  const [triggerType, setTriggerType] = useState<TriggerType>('CRON');
  const [cronExpr, setCronExpr] = useState('0 */10 * * * *');
  const [zoneId, setZoneId] = useState('Asia/Shanghai');
  const [calendarKey, setCalendarKey] = useState('');
  const [intervalMs, setIntervalMs] = useState(60_000);
  const [delayMs, setDelayMs] = useState(60_000);
  const [overlappingPolicy, setOverlappingPolicy] = useState<OverlappingPolicy>('SKIP');
  const [misfirePolicy, setMisfirePolicy] = useState<MisfirePolicy>('IGNORE');
  const [maxConcurrency, setMaxConcurrency] = useState(0);
  const [maxRetries, setMaxRetries] = useState(0);
  const [timeoutMs, setTimeoutMs] = useState(0);
  const [defaultParams, setDefaultParams] = useState('');
  const [reason, setReason] = useState('');
  const [enabled, setEnabled] = useState(true);
  const [formError, setFormError] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!open) {
      return;
    }
    setFormError(null);
    setFieldErrors({});
    if (editing) {
      const cfg = parseTriggerConfig(editing.triggerConfig);
      setDefinitionKey(editing.definitionKey ?? '');
      setDisplayName(editing.displayName ?? '');
      setDescription(editing.description ?? '');
      setWorkerGroup(editing.workerGroup ?? 'default');
      setHandlerName(editing.handlerName ?? '');
      setExecutionMode(editing.executionMode ?? 'CLUSTER');
      setShardMaxConcurrency(editing.shardMaxConcurrency ?? 0);
      setShardFailFast(Boolean(editing.shardFailFast));
      setShardReduceOnPartialFailure(Boolean(editing.shardReduceOnPartialFailure));
      setTriggerType(editing.triggerType ?? 'MANUAL');
      setCronExpr(cfg.cron ?? '0 */10 * * * *');
      setZoneId(cfg.zoneId ?? 'UTC');
      setCalendarKey(editing.calendarKey ?? '');
      setIntervalMs(cfg.intervalMs ?? 60_000);
      setDelayMs(cfg.delayMs ?? 60_000);
      setOverlappingPolicy(editing.overlappingPolicy ?? 'SKIP');
      setMisfirePolicy(editing.misfirePolicy ?? 'IGNORE');
      setMaxConcurrency(editing.maxConcurrency ?? 0);
      setMaxRetries(editing.maxRetries ?? 0);
      setTimeoutMs(editing.timeoutMs ?? 0);
      setDefaultParams(editing.defaultParams ?? '');
      setReason('');
      setEnabled(Boolean(editing.enabled));
    } else {
      setDefinitionKey('');
      setDisplayName('');
      setDescription('');
      setWorkerGroup('default');
      setHandlerName('');
      setExecutionMode('CLUSTER');
      setShardMaxConcurrency(0);
      setShardFailFast(false);
      setShardReduceOnPartialFailure(false);
      setTriggerType('CRON');
      setCronExpr('0 */10 * * * *');
      setZoneId('Asia/Shanghai');
      setCalendarKey('');
      setIntervalMs(60_000);
      setDelayMs(60_000);
      setOverlappingPolicy('SKIP');
      setMisfirePolicy('IGNORE');
      setMaxConcurrency(0);
      setMaxRetries(0);
      setTimeoutMs(0);
      setDefaultParams('');
      setReason('');
      setEnabled(true);
    }
  }, [open, editing]);

  const handleSelectHandler = (combinedKey: string) => {
    if (!combinedKey) {
      return;
    }
    const found = handlersQuery.data?.find(
      (h) => `${h.workerGroup}::${h.handlerName}` === combinedKey,
    );
    if (!found) {
      return;
    }
    setHandlerName(found.handlerName ?? '');
    setWorkerGroup(found.workerGroup ?? 'default');
    if (!definitionKey) setDefinitionKey(found.handlerName ?? '');
    if (!displayName) setDisplayName(found.displayName ?? found.handlerName ?? '');
    if (!description && found.description) setDescription(found.description);
  };

  const buildTriggerConfig = (): string | undefined => {
    let payload: TriggerConfigPayload;
    switch (triggerType) {
      case 'CRON':
        payload = { cron: cronExpr.trim(), zoneId: zoneId.trim() || 'UTC' };
        return JSON.stringify(payload);
      case 'FIXED_RATE':
        payload = { intervalMs: Number(intervalMs) };
        return JSON.stringify(payload);
      case 'FIXED_DELAY':
        payload = { delayMs: Number(delayMs) };
        return JSON.stringify(payload);
      case 'MANUAL':
      case 'ONE_SHOT':
      default:
        return JSON.stringify({});
    }
  };

  const clearFieldError = (field: string) => {
    setFieldErrors((prev) => {
      if (!(field in prev)) return prev;
      const next = { ...prev };
      delete next[field];
      return next;
    });
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setFormError(null);
    const nextErrors: Record<string, string> = {};

    if (isNew && definitionKey.trim().length === 0) {
      nextErrors.definitionKey = 'definitionKey 不能为空';
    }
    if (handlerName.trim().length === 0) {
      nextErrors.handlerName = 'handlerName 不能为空';
    }
    if (triggerType === 'CRON' && cronExpr.trim().length === 0) {
      nextErrors.cronExpr = 'CRON 类型必须填写 6 位 Cron 表达式';
    }
    if (triggerType === 'FIXED_RATE' && (!Number.isInteger(intervalMs) || intervalMs <= 0)) {
      nextErrors.intervalMs = 'FIXED_RATE 间隔毫秒数必须为正整数';
    }
    if (triggerType === 'FIXED_DELAY' && (!Number.isInteger(delayMs) || delayMs <= 0)) {
      nextErrors.delayMs = 'FIXED_DELAY 延迟毫秒数必须为正整数';
    }
    if (!Number.isInteger(maxConcurrency) || maxConcurrency < 0) {
      nextErrors.maxConcurrency = '并发上限必须为非负整数';
    }
    if (!Number.isInteger(maxRetries) || maxRetries < 0) {
      nextErrors.maxRetries = '重试次数必须为非负整数';
    }
    if (!Number.isInteger(timeoutMs) || timeoutMs < 0) {
      nextErrors.timeoutMs = '硬超时毫秒数必须为非负整数';
    }
    if (
      executionMode === 'SHARDING' &&
      (!Number.isInteger(shardMaxConcurrency) || shardMaxConcurrency < 0)
    ) {
      nextErrors.shardMaxConcurrency = '分片并发上限必须为非负整数';
    }
    const trimmedParams = defaultParams.trim();
    const isHttpJob = handlerName.trim() === HTTP_JOB_HANDLER_NAME;
    let normalizedParamsToSave = trimmedParams;
    if (isHttpJob) {
      const parsedHttp = parseHttpJobParamsJson(trimmedParams);
      if (!parsedHttp.ok) {
        nextErrors.defaultParams = parsedHttp.error;
      } else {
        const serializedHttp = serializeHttpJobDraft(parsedHttp.draft);
        if (!serializedHttp.ok) {
          nextErrors.defaultParams = Object.values(serializedHttp.fieldErrors)[0];
        } else {
          normalizedParamsToSave = serializedHttp.json;
        }
      }
    } else if (trimmedParams.length > 0) {
      try {
        JSON.parse(trimmedParams);
      } catch (err) {
        nextErrors.defaultParams = `默认参数 JSON 格式非法：${err instanceof Error ? err.message : String(err)}`;
      }
    }

    setFieldErrors(nextErrors);
    const firstKey = Object.keys(nextErrors)[0];
    if (firstKey) {
      setFormError(nextErrors[firstKey]);
      return;
    }

    setSubmitting(true);
    const shardingFields =
      executionMode === 'SHARDING'
        ? {
            shardMaxConcurrency: Number(shardMaxConcurrency),
            shardFailFast,
            shardReduceOnPartialFailure,
          }
        : {};
    try {
      if (isNew) {
        const body: CreateDefinitionRequest = {
          definitionKey: definitionKey.trim(),
          displayName: displayName.trim() || definitionKey.trim(),
          description: description.trim() || undefined,
          workerGroup: workerGroup.trim() || 'default',
          handlerName: handlerName.trim(),
          executionMode,
          ...shardingFields,
          triggerType,
          triggerConfig: buildTriggerConfig(),
          calendarKey: calendarKey.trim() || undefined,
          defaultParams: normalizedParamsToSave || undefined,
          overlappingPolicy,
          misfirePolicy,
          maxConcurrency: Number(maxConcurrency),
          maxRetries: Number(maxRetries),
          timeoutMs: Number(timeoutMs),
          reason: reason.trim() || undefined,
          enabled,
        };
        const created = await adminApi.createDefinition(body);
        onSaved(created, true);
        onOpenChange(false);
      } else {
        const body: UpdateDefinitionRequest = {
          displayName: displayName.trim() || editing.definitionKey,
          description: description.trim(),
          workerGroup: workerGroup.trim() || 'default',
          handlerName: handlerName.trim(),
          executionMode,
          ...shardingFields,
          triggerType,
          triggerConfig: buildTriggerConfig(),
          calendarKey: calendarKey.trim(),
          defaultParams: normalizedParamsToSave,
          overlappingPolicy,
          misfirePolicy,
          maxConcurrency: Number(maxConcurrency),
          maxRetries: Number(maxRetries),
          timeoutMs: Number(timeoutMs),
          reason: reason.trim() || undefined,
          enabled,
          version: editing.version,
        };
        const updated = await adminApi.updateDefinition(editing.definitionKey ?? '', body);
        onSaved(updated, false);
        onOpenChange(false);
      }
    } catch (err) {
      if (err instanceof AdminApiError && err.status === 409) {
        setFormError(`发生版本冲突（${err.message}），请关闭抽屉刷新列表后重试。`);
      } else if (err instanceof AdminApiError) {
        setFormError(err.message);
      } else {
        setFormError('保存 JobDefinition 失败，请稍后重试');
      }
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      variant="drawer"
      title={isNew ? '新建任务定义' : `编辑任务定义：${editing.definitionKey}`}
      description={
        isNew
          ? '绑定 JobHandler 并配置触发计划与并发治理策略'
          : `当前乐观锁版本 v${editing.version ?? 0}，保存遵循 DB-Wins 运行态真源`
      }
      footer={
        <>
          <Button type="button" variant="secondary" onClick={() => onOpenChange(false)} disabled={submitting}>
            取消
          </Button>
          <Button type="submit" form="ateng-definition-form" variant="primary" disabled={submitting}>
            {submitting ? '保存中...' : isNew ? '创建定义' : '保存变更'}
          </Button>
        </>
      }
    >
      <form id="ateng-definition-form" onSubmit={handleSubmit} noValidate className="space-y-4">
        {formError && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300"
          >
            <AlertCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>{formError}</span>
          </div>
        )}

        {isNew && handlersQuery.data && handlersQuery.data.length > 0 && (
          <div className="space-y-1">
            <label htmlFor="def-handler-pick" className="block text-xs font-medium text-[var(--text-secondary)]">
              快速选择已注册 JobHandler
            </label>
            <select
              id="def-handler-pick"
              defaultValue=""
              onChange={(e) => handleSelectHandler(e.target.value)}
              className={INPUT_CLASS}
            >
              <option value="">选择处理器自动填充...</option>
              {handlersQuery.data.map((h) => {
                const key = `${h.workerGroup}::${h.handlerName}`;
                return (
                  <option key={key} value={key}>
                    {h.handlerName}（{h.workerGroup}）{h.registeredLocally ? '· 本地' : ''}
                  </option>
                );
              })}
            </select>
          </div>
        )}

        <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor="def-key" className="block text-xs font-medium text-[var(--text-primary)]">
              定义键 (definitionKey) <span className="text-[var(--status-danger)]">*</span>
            </label>
            <input
              id="def-key"
              type="text"
              value={definitionKey}
              disabled={!isNew}
              aria-invalid={fieldErrors.definitionKey ? 'true' : 'false'}
              aria-describedby={fieldErrors.definitionKey ? 'def-key-err' : undefined}
              onChange={(e) => {
                setDefinitionKey(e.target.value);
                clearFieldError('definitionKey');
              }}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              className={`${INPUT_CLASS} font-mono-tabular disabled:opacity-60`}
              placeholder="order-timeout"
            />
            {fieldErrors.definitionKey && (
              <p id="def-key-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.definitionKey}</p>
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor="def-display-name" className="block text-xs font-medium text-[var(--text-primary)]">
              展示名称
            </label>
            <input
              id="def-display-name"
              type="text"
              value={displayName}
              onChange={(e) => setDisplayName(e.target.value)}
              className={INPUT_CLASS}
              placeholder="订单超时关单"
            />
          </div>

          <div className="space-y-1">
            <label htmlFor="def-handler" className="block text-xs font-medium text-[var(--text-primary)]">
              处理器名称 (handlerName) <span className="text-[var(--status-danger)]">*</span>
            </label>
            <input
              id="def-handler"
              type="text"
              value={handlerName}
              aria-invalid={fieldErrors.handlerName ? 'true' : 'false'}
              aria-describedby={fieldErrors.handlerName ? 'def-handler-err' : undefined}
              onChange={(e) => {
                setHandlerName(e.target.value);
                clearFieldError('handlerName');
              }}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
            {fieldErrors.handlerName && (
              <p id="def-handler-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.handlerName}</p>
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor="def-group" className="block text-xs font-medium text-[var(--text-primary)]">
              工作组 (WorkerGroup)
            </label>
            <input
              id="def-group"
              type="text"
              value={workerGroup}
              onChange={(e) => setWorkerGroup(e.target.value)}
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
          </div>
        </div>

        <div className="space-y-3.5">
          <div className="space-y-1">
            <label htmlFor="def-execution-mode" className="block text-xs font-medium text-[var(--text-primary)]">
              执行模式 (ExecutionMode)
            </label>
            <select
              id="def-execution-mode"
              value={executionMode}
              onChange={(e) => setExecutionMode(e.target.value as ExecutionMode)}
              className={INPUT_CLASS}
            >
              <option value="CLUSTER">CLUSTER（集群抢占，仅单节点执行）</option>
              <option value="BROADCAST">BROADCAST（全节点广播，扇出至所有在线节点）</option>
              <option value="SHARDING">SHARDING（动态切片，Map → 分片并行 → 可选 Reduce）</option>
            </select>
          </div>

          <div className="space-y-1">
            <label htmlFor="def-description" className="block text-xs font-medium text-[var(--text-primary)]">
              任务说明
            </label>
            <textarea
              id="def-description"
              rows={2}
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="补充任务用途、上下游依赖或告警排障说明（可选）"
              className="console-field-input min-h-[60px] w-full resize-y rounded-lg border border-[var(--border-strong)] bg-[var(--surface-canvas)] px-2.5 py-2 text-xs leading-5 text-[var(--text-primary)] placeholder:text-[var(--text-muted)]"
            />
          </div>
        </div>

        {executionMode === 'SHARDING' && (
          <fieldset
            data-testid="sharding-config-fieldset"
            className="space-y-3 rounded-lg border border-sky-500/30 bg-sky-500/[0.04] p-3.5"
          >
            <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">
              动态切片治理参数 (DynamicSharding)
            </legend>
            <div className="space-y-1">
              <label
                htmlFor="def-shard-max-concurrency"
                className="block text-xs font-medium text-[var(--text-secondary)]"
              >
                单父作业并行分片上限 (shardMaxConcurrency，0 表示不限)
              </label>
              <input
                id="def-shard-max-concurrency"
                name="shardMaxConcurrency"
                type="number"
                min={0}
                step={1}
                value={shardMaxConcurrency}
                aria-invalid={fieldErrors.shardMaxConcurrency ? 'true' : 'false'}
                aria-describedby={
                  fieldErrors.shardMaxConcurrency ? 'def-shard-max-concurrency-err' : 'def-shard-max-concurrency-hint'
                }
                onChange={(e) => {
                  setShardMaxConcurrency(Number(e.target.value));
                  clearFieldError('shardMaxConcurrency');
                }}
                className={`${INPUT_CLASS} font-mono-tabular`}
              />
              <p id="def-shard-max-concurrency-hint" className="text-[11px] text-[var(--text-muted)]">
                限制同一父切片作业在整个工作组内同时处于运行态的 SHARD_TASK 数量，保护下游数据库或外部接口。
              </p>
              {fieldErrors.shardMaxConcurrency && (
                <p id="def-shard-max-concurrency-err" role="alert" className="text-xs text-[var(--status-danger)]">
                  {fieldErrors.shardMaxConcurrency}
                </p>
              )}
            </div>

            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
              <label
                htmlFor="def-shard-fail-fast"
                className="flex cursor-pointer items-start gap-2.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 text-xs"
              >
                <input
                  id="def-shard-fail-fast"
                  name="shardFailFast"
                  type="checkbox"
                  checked={shardFailFast}
                  onChange={(e) => setShardFailFast(e.target.checked)}
                  className="mt-0.5 size-4 shrink-0 accent-[var(--brand)]"
                />
                <span className="space-y-0.5">
                  <span className="block font-medium text-[var(--text-primary)]">
                    分片失败快速止损 (shardFailFast)
                  </span>
                  <span className="block text-[11px] text-[var(--text-muted)]">
                    任一分片终态失败后立即级联取消其余待执行分片
                  </span>
                </span>
              </label>

              <label
                htmlFor="def-shard-reduce-partial"
                className="flex cursor-pointer items-start gap-2.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-2.5 text-xs"
              >
                <input
                  id="def-shard-reduce-partial"
                  name="shardReduceOnPartialFailure"
                  type="checkbox"
                  checked={shardReduceOnPartialFailure}
                  onChange={(e) => setShardReduceOnPartialFailure(e.target.checked)}
                  className="mt-0.5 size-4 shrink-0 accent-[var(--brand)]"
                />
                <span className="space-y-0.5">
                  <span className="block font-medium text-[var(--text-primary)]">
                    部分失败仍执行汇总 (shardReduceOnPartialFailure)
                  </span>
                  <span className="block text-[11px] text-[var(--text-muted)]">
                    允许存在失败分片时仍派发 SHARD_REDUCE 容错收口
                  </span>
                </span>
              </label>
            </div>
          </fieldset>
        )}

        <fieldset className="space-y-3 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5">
          <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">触发计划配置</legend>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1">
              <label htmlFor="def-trigger-type" className="block text-xs font-medium text-[var(--text-secondary)]">
                触发类型
              </label>
              <select
                id="def-trigger-type"
                value={triggerType}
                onChange={(e) => setTriggerType(e.target.value as TriggerType)}
                className={INPUT_CLASS}
              >
                <option value="CRON">CRON（6 位 Cron 表达式）</option>
                <option value="FIXED_RATE">FIXED_RATE（固定频率）</option>
                <option value="FIXED_DELAY">FIXED_DELAY（固定延迟）</option>
                <option value="MANUAL">MANUAL（仅手动）</option>
                <option value="ONE_SHOT">ONE_SHOT（一次性 / 延迟入队）</option>
              </select>
            </div>

            {triggerType === 'CRON' && (
              <div className="space-y-1">
                <label htmlFor="def-zone-id" className="block text-xs font-medium text-[var(--text-secondary)]">
                  IANA 时区
                </label>
                <input
                  id="def-zone-id"
                  list="ateng-job-zones"
                  value={zoneId}
                  onChange={(e) => setZoneId(e.target.value)}
                  className={`${INPUT_CLASS} font-mono-tabular`}
                />
                <datalist id="ateng-job-zones">
                  {COMMON_ZONES.map((z) => (
                    <option key={z} value={z} />
                  ))}
                </datalist>
              </div>
            )}
          </div>

          {triggerType === 'CRON' && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="def-cron" className="block text-xs font-medium text-[var(--text-secondary)]">
                  6 位 Cron 表达式（秒 分 时 日 月 周）
                </label>
                <input
                  id="def-cron"
                  type="text"
                  value={cronExpr}
                  aria-invalid={fieldErrors.cronExpr ? 'true' : 'false'}
                  aria-describedby={fieldErrors.cronExpr ? 'def-cron-err' : undefined}
                  onChange={(e) => {
                    setCronExpr(e.target.value);
                    clearFieldError('cronExpr');
                  }}
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  className={`${INPUT_CLASS} font-mono-tabular`}
                  placeholder="0 */15 * * * *"
                />
                {fieldErrors.cronExpr && (
                  <p id="def-cron-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.cronExpr}</p>
                )}
              </div>
              <CronPreviewPanel
                expression={cronExpr}
                zoneId={zoneId}
                calendarKey={calendarKey}
                count={5}
              />
            </div>
          )}

          <div className="space-y-1">
            <label htmlFor="def-calendar-key" className="block text-xs font-medium text-[var(--text-secondary)]">
              绑定排除日历 (calendarKey，可选)
            </label>
            <select
              id="def-calendar-key"
              value={calendarKey}
              onChange={(e) => setCalendarKey(e.target.value)}
              className={`${INPUT_CLASS} font-mono-tabular`}
            >
              <option value="">（不绑定排除日历）</option>
              {calendarKey &&
                !resolvedCalendarOptions.some((c) => c.calendarKey === calendarKey) && (
                  <option value={calendarKey}>{calendarKey}（已绑定）</option>
                )}
              {resolvedCalendarOptions.map((cal) => (
                <option key={cal.calendarKey} value={cal.calendarKey}>
                  {cal.calendarKey} — {cal.displayName}
                  {cal.isGlobal ? ' [global]' : cal.overridesGlobal ? ' [租户覆写]' : ''}
                </option>
              ))}
            </select>
          </div>

          {triggerType === 'FIXED_RATE' && (
            <div className="space-y-1">
              <label htmlFor="def-interval-ms" className="block text-xs font-medium text-[var(--text-secondary)]">
                触发间隔（毫秒）
              </label>
              <input
                id="def-interval-ms"
                type="number"
                min={1}
                step={1}
                value={intervalMs}
                aria-invalid={fieldErrors.intervalMs ? 'true' : 'false'}
                aria-describedby={fieldErrors.intervalMs ? 'def-interval-ms-err' : undefined}
                onChange={(e) => {
                  setIntervalMs(Number(e.target.value));
                  clearFieldError('intervalMs');
                }}
                className={`${INPUT_CLASS} font-mono-tabular`}
              />
              {fieldErrors.intervalMs && (
                <p id="def-interval-ms-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.intervalMs}</p>
              )}
            </div>
          )}

          {triggerType === 'FIXED_DELAY' && (
            <div className="space-y-1">
              <label htmlFor="def-delay-ms" className="block text-xs font-medium text-[var(--text-secondary)]">
                执行结束后延迟（毫秒）
              </label>
              <input
                id="def-delay-ms"
                type="number"
                min={1}
                step={1}
                value={delayMs}
                aria-invalid={fieldErrors.delayMs ? 'true' : 'false'}
                aria-describedby={fieldErrors.delayMs ? 'def-delay-ms-err' : undefined}
                onChange={(e) => {
                  setDelayMs(Number(e.target.value));
                  clearFieldError('delayMs');
                }}
                className={`${INPUT_CLASS} font-mono-tabular`}
              />
              {fieldErrors.delayMs && (
                <p id="def-delay-ms-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.delayMs}</p>
              )}
            </div>
          )}
        </fieldset>

        <fieldset className="grid grid-cols-1 gap-3 rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-panel)] p-3.5 sm:grid-cols-2">
          <legend className="px-1 text-xs font-semibold text-[var(--text-primary)]">并发与韧性策略</legend>
          <div className="space-y-1">
            <label htmlFor="def-overlap" className="block text-xs text-[var(--text-secondary)]">
              重叠策略 (OverlappingPolicy)
            </label>
            <select
              id="def-overlap"
              value={overlappingPolicy}
              onChange={(e) => setOverlappingPolicy(e.target.value as OverlappingPolicy)}
              className={INPUT_CLASS}
            >
              <option value="SKIP">SKIP（跳过重叠触发）</option>
              <option value="QUEUE">QUEUE（排队执行）</option>
              <option value="CONCURRENT">CONCURRENT（允许并行）</option>
              <option value="CANCEL_PREVIOUS">CANCEL_PREVIOUS（取消前序）</option>
            </select>
          </div>

          <div className="space-y-1">
            <label htmlFor="def-misfire" className="block text-xs text-[var(--text-secondary)]">
              漏跑策略 (MisfirePolicy)
            </label>
            <select
              id="def-misfire"
              value={misfirePolicy}
              onChange={(e) => setMisfirePolicy(e.target.value as MisfirePolicy)}
              className={INPUT_CLASS}
            >
              <option value="IGNORE">IGNORE（忽略过期触发）</option>
              <option value="FIRE_ONCE">FIRE_ONCE（合并补发一次）</option>
            </select>
          </div>

          <div className="space-y-1">
            <label htmlFor="def-concurrency" className="block text-xs text-[var(--text-secondary)]">
              并发上限 (0 表示不限)
            </label>
            <input
              id="def-concurrency"
              type="number"
              min={0}
              step={1}
              value={maxConcurrency}
              aria-invalid={fieldErrors.maxConcurrency ? 'true' : 'false'}
              aria-describedby={fieldErrors.maxConcurrency ? 'def-concurrency-err' : undefined}
              onChange={(e) => {
                setMaxConcurrency(Number(e.target.value));
                clearFieldError('maxConcurrency');
              }}
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
            {fieldErrors.maxConcurrency && (
              <p id="def-concurrency-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.maxConcurrency}</p>
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor="def-retries" className="block text-xs text-[var(--text-secondary)]">
              业务异常最大重试次数
            </label>
            <input
              id="def-retries"
              type="number"
              min={0}
              step={1}
              value={maxRetries}
              aria-invalid={fieldErrors.maxRetries ? 'true' : 'false'}
              aria-describedby={fieldErrors.maxRetries ? 'def-retries-err' : undefined}
              onChange={(e) => {
                setMaxRetries(Number(e.target.value));
                clearFieldError('maxRetries');
              }}
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
            {fieldErrors.maxRetries && (
              <p id="def-retries-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.maxRetries}</p>
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor="def-timeout" className="block text-xs text-[var(--text-secondary)]">
              硬超时毫秒数 (0 表示不限)
            </label>
            <input
              id="def-timeout"
              type="number"
              min={0}
              step={1}
              value={timeoutMs}
              aria-invalid={fieldErrors.timeoutMs ? 'true' : 'false'}
              aria-describedby={fieldErrors.timeoutMs ? 'def-timeout-err' : undefined}
              onChange={(e) => {
                setTimeoutMs(Number(e.target.value));
                clearFieldError('timeoutMs');
              }}
              className={`${INPUT_CLASS} font-mono-tabular`}
            />
            {fieldErrors.timeoutMs && (
              <p id="def-timeout-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.timeoutMs}</p>
            )}
          </div>

          <div className="flex items-end pb-2">
            <label htmlFor="def-enabled" className="inline-flex items-center gap-2 text-sm cursor-pointer">
              <input
                id="def-enabled"
                type="checkbox"
                checked={enabled}
                onChange={(e) => setEnabled(e.target.checked)}
                className="size-4 accent-[var(--brand)]"
              />
              <span>保存后立即启用调度</span>
            </label>
          </div>
        </fieldset>

        {handlerName.trim() === HTTP_JOB_HANDLER_NAME ? (
          <HttpJobParamsEditor
            value={defaultParams}
            onChange={(nextJson) => {
              setDefaultParams(nextJson);
              clearFieldError('defaultParams');
            }}
            externalError={fieldErrors.defaultParams}
          />
        ) : (
          <div className="space-y-1">
            <label htmlFor="def-default-params" className="block text-xs font-medium text-[var(--text-secondary)]">
              默认入参 JSON（可选）
            </label>
            <textarea
              id="def-default-params"
              rows={4}
              spellCheck={false}
              value={defaultParams}
              aria-invalid={fieldErrors.defaultParams ? 'true' : 'false'}
              aria-describedby={fieldErrors.defaultParams ? 'def-default-params-err' : undefined}
              onChange={(e) => {
                setDefaultParams(e.target.value);
                clearFieldError('defaultParams');
              }}
              className={`${INPUT_CLASS} font-mono-tabular text-xs`}
              placeholder='{"orderNo": "ORD-0001"}'
            />
            {fieldErrors.defaultParams && (
              <p id="def-default-params-err" className="text-xs text-[var(--status-danger)]">{fieldErrors.defaultParams}</p>
            )}
          </div>
        )}

        <div className="space-y-1">
          <label htmlFor="def-change-reason" className="block text-xs font-medium text-[var(--text-secondary)]">
            变更原因（可选，记入 DefinitionRevision 审计历史）
          </label>
          <input
            id="def-change-reason"
            type="text"
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            placeholder={isNew ? '例如：初始化业务调度任务' : '例如：调整 Cron 频率并绑定节假日排除日历'}
            className={INPUT_CLASS}
          />
        </div>
      </form>
    </Dialog>
  );
}
