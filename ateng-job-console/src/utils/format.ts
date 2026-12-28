/**
 * 基于浏览器原生 Intl.DateTimeFormat 的时间与触发摘要格式化工具（零日期库依赖）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { JobDefinitionResponse, TriggerConfigPayload } from '../api/types';

const DATE_TIME_FORMATTER = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});

export function formatEpochMs(epochMs?: number | null): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '—';
  }
  return DATE_TIME_FORMATTER.format(new Date(epochMs));
}

export function formatDurationMs(durationMs?: number | null): string {
  if (durationMs === undefined || durationMs === null || !Number.isFinite(durationMs)) {
    return '—';
  }
  if (durationMs < 1000) {
    return `${durationMs} ms`;
  }
  if (durationMs % 3_600_000 === 0) {
    return `${durationMs / 3_600_000} h`;
  }
  if (durationMs % 60_000 === 0) {
    return `${durationMs / 60_000} min`;
  }
  if (durationMs % 1000 === 0) {
    return `${durationMs / 1000} s`;
  }
  return `${(durationMs / 1000).toFixed(2)} s`;
}

export function parseTriggerConfig(raw?: string | null): TriggerConfigPayload {
  if (!raw || raw.trim().length === 0) {
    return {};
  }
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as TriggerConfigPayload;
    }
  } catch {
    // 非法 JSON 回退空对象，交由表单校验提示
  }
  return {};
}

export function formatTriggerSummary(def: JobDefinitionResponse): string {
  const cfg = parseTriggerConfig(def.triggerConfig);
  switch (def.triggerType) {
    case 'CRON':
      return `${cfg.cron ?? '—'} (${cfg.zoneId ?? 'UTC'})`;
    case 'FIXED_RATE':
      return `每 ${formatDurationMs(cfg.intervalMs)}`;
    case 'FIXED_DELAY':
      return `延迟 ${formatDurationMs(cfg.delayMs)}`;
    case 'ONE_SHOT':
      return '一次性 / 延迟入队';
    case 'MANUAL':
    default:
      return '仅手动触发';
  }
}
