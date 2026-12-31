/**
 * DefinitionRevision 变更历史动作元数据、字段级 Diff 展示格式化与双快照对比辅助工具。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import type { DefinitionRevisionAction, DefinitionRevisionDiffItem } from '../api/types';
import type { BadgeTone } from '../components/ui/Badge';
import { prettyPrintJson } from './format';

export const REVISION_ACTION_META: Record<
  DefinitionRevisionAction,
  { label: string; tone: BadgeTone }
> = {
  CREATE: { label: '新建 CREATE', tone: 'ok' },
  UPDATE: { label: '更新 UPDATE', tone: 'info' },
  ENABLE: { label: '启用 ENABLE', tone: 'ok' },
  DISABLE: { label: '停用 DISABLE', tone: 'warn' },
  ROLLBACK: { label: '回滚 ROLLBACK', tone: 'danger' },
};

export const REVISION_FIELD_LABELS: Record<string, string> = {
  displayName: '展示名称 (displayName)',
  description: '任务说明 (description)',
  workerGroup: '工作组 (workerGroup)',
  handlerName: '处理器 (handlerName)',
  executionMode: '执行模式 (executionMode)',
  shardMaxConcurrency: '分片并发上限 (shardMaxConcurrency)',
  shardFailFast: '分片失败快速止损 (shardFailFast)',
  shardReduceOnPartialFailure: '部分失败仍执行汇总 (shardReduceOnPartialFailure)',
  triggerType: '触发类型 (triggerType)',
  triggerConfig: '触发配置 (triggerConfig)',
  calendarKey: '排除日历 (calendarKey)',
  defaultParams: '默认入参 (defaultParams)',
  paramsSchema: '参数 Schema (paramsSchema)',
  overlappingPolicy: '重叠策略 (overlappingPolicy)',
  misfirePolicy: '漏跑策略 (misfirePolicy)',
  misfireThresholdMs: '漏跑阈值毫秒 (misfireThresholdMs)',
  maxConcurrency: '并发上限 (maxConcurrency)',
  maxQueueSize: '排队上限 (maxQueueSize)',
  maxRetries: '业务重试次数 (maxRetries)',
  retryBackoffMs: '重试退避毫秒 (retryBackoffMs)',
  failoverMaxRetries: '故障转移重试次数 (failoverMaxRetries)',
  timeoutMs: '硬超时毫秒 (timeoutMs)',
  failurePolicy: '失败收敛策略 (failurePolicy)',
  defaultInput: '默认全局入参 (defaultInput)',
  dagJson: 'DAG 编排快照 (dagJson)',
  enabled: '启用状态 (enabled)',
  alertFailureThreshold: '连续失败告警阈值 (alertFailureThreshold)',
  alertCooldownMs: '告警静默窗口毫秒 (alertCooldownMs)',
};

const JSON_HEAVY_FIELDS = new Set<string>([
  'triggerConfig',
  'defaultParams',
  'paramsSchema',
  'defaultInput',
  'dagJson',
]);

export type DiffChangeType = 'added' | 'removed' | 'modified';

export interface FormattedDiffRow {
  field: string;
  label: string;
  beforeDisplay: string;
  afterDisplay: string;
  changeType: DiffChangeType;
  isMultiline: boolean;
}

function normalizeDisplayValue(field: string, raw?: string | null): { text: string; isEmpty: boolean } {
  if (raw === undefined || raw === null || raw === '') {
    return { text: '（空）', isEmpty: true };
  }
  if (JSON_HEAVY_FIELDS.has(field)) {
    const pretty = prettyPrintJson(raw);
    return { text: pretty || raw, isEmpty: false };
  }
  return { text: raw, isEmpty: false };
}

/**
 * 将后端返回的字段级 Diff 列表转换为结构化展示行（自动美化 JSON 字段并标记增/删/改类型）。
 */
export function formatRevisionDiffRows(
  diff?: DefinitionRevisionDiffItem[] | null,
): FormattedDiffRow[] {
  if (!diff || diff.length === 0) {
    return [];
  }
  return diff
    .filter((item): item is DefinitionRevisionDiffItem & { field: string } => Boolean(item.field))
    .map((item) => {
      const before = normalizeDisplayValue(item.field, item.before);
      const after = normalizeDisplayValue(item.field, item.after);
      const changeType: DiffChangeType = before.isEmpty && !after.isEmpty
        ? 'added'
        : !before.isEmpty && after.isEmpty
          ? 'removed'
          : 'modified';
      const isMultiline =
        before.text.includes('\n') ||
        after.text.includes('\n') ||
        before.text.length > 80 ||
        after.text.length > 80;
      return {
        field: item.field,
        label: REVISION_FIELD_LABELS[item.field] ?? item.field,
        beforeDisplay: before.text,
        afterDisplay: after.text,
        changeType,
        isMultiline,
      };
    });
}

function stringifySnapshotField(value: unknown): string | undefined {
  if (value === undefined || value === null || value === '') {
    return undefined;
  }
  if (typeof value === 'string') {
    return value;
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  try {
    return JSON.stringify(value);
  } catch {
    return String(value);
  }
}

/**
 * 对两份受管配置快照计算字段级 Diff（用于历史版本与当前状态或任意两版本对比）。
 */
export function computeSnapshotDiff(
  beforeSnapshot?: Record<string, unknown> | null,
  afterSnapshot?: Record<string, unknown> | null,
): DefinitionRevisionDiffItem[] {
  const beforeObj = beforeSnapshot ?? {};
  const afterObj = afterSnapshot ?? {};
  const keys = Array.from(new Set([...Object.keys(beforeObj), ...Object.keys(afterObj)]));
  const diff: DefinitionRevisionDiffItem[] = [];
  for (const field of keys) {
    const before = stringifySnapshotField(beforeObj[field]);
    const after = stringifySnapshotField(afterObj[field]);
    if (before !== after) {
      diff.push({ field, before, after });
    }
  }
  return diff;
}
