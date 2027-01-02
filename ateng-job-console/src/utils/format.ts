/**
 * 基于浏览器原生 Intl.DateTimeFormat 的时间与触发摘要格式化工具（零日期库依赖）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { JobDefinitionResponse, TriggerConfigPayload } from '../api/types';
import { getServerNowMs } from './serverClock';

const DATE_TIME_FORMATTER = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});

const SHORT_TIME_FORMATTER = new Intl.DateTimeFormat('zh-CN', {
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
});

const TIME_ONLY_MS_FORMATTER = new Intl.DateTimeFormat('zh-CN', {
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});

function pad2(num: number): string {
  return String(num).padStart(2, '0');
}

export function formatEpochMs(epochMs?: number | null): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '—';
  }
  return DATE_TIME_FORMATTER.format(new Date(epochMs));
}

export function formatShortBucketTime(epochMs?: number | null): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '—';
  }
  return SHORT_TIME_FORMATTER.format(new Date(epochMs));
}

export function formatLogTime(epochMs?: number | null): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '--:--:--.---';
  }
  const date = new Date(epochMs);
  const ms = String(date.getMilliseconds()).padStart(3, '0');
  return `${TIME_ONLY_MS_FORMATTER.format(date)}.${ms}`;
}

/**
 * 将 UTC 纪元毫秒数转为浏览器本地时区的 datetime-local 精确到秒字符串（YYYY-MM-DDTHH:mm:ss）。
 */
export function toDateTimeLocalSeconds(epochMs?: number | null): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '';
  }
  const d = new Date(epochMs);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}T${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

const LOCAL_DT_REGEX = /^(\d{4})[-/](\d{2})[-/](\d{2})[T\s](\d{2}):(\d{2})(?::(\d{2}))?$/;

/**
 * 严格解析本地时区 datetime-local 字符串为 UTC 纪元毫秒数；防止 2026-02-31 类日历溢出。
 */
export function parseDateTimeLocalSeconds(raw: string): number | null {
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    return null;
  }
  const match = LOCAL_DT_REGEX.exec(trimmed);
  if (!match) {
    return Number.NaN;
  }
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = match[6] ? Number(match[6]) : 0;

  if (month < 1 || month > 12 || day < 1 || day > 31 || hour > 23 || minute > 59 || second > 59) {
    return Number.NaN;
  }
  const d = new Date(year, month - 1, day, hour, minute, second, 0);
  if (
    d.getFullYear() !== year ||
    d.getMonth() !== month - 1 ||
    d.getDate() !== day ||
    d.getHours() !== hour ||
    d.getMinutes() !== minute ||
    d.getSeconds() !== second
  ) {
    return Number.NaN;
  }
  return d.getTime();
}

export function formatDurationMs(durationMs?: number | null): string {
  if (durationMs === undefined || durationMs === null || !Number.isFinite(durationMs)) {
    return '—';
  }
  if (durationMs < 0) {
    return '0 ms';
  }
  if (durationMs < 1000) {
    return `${Math.round(durationMs)} ms`;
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

export function formatExecutionDuration(
  startedAt?: number | null,
  finishedAt?: number | null,
  nowMs = getServerNowMs(),
): string {
  if (startedAt === undefined || startedAt === null || !Number.isFinite(startedAt)) {
    return '—';
  }
  const end = finishedAt !== undefined && finishedAt !== null && Number.isFinite(finishedAt)
    ? finishedAt
    : nowMs;
  const elapsed = Math.max(0, end - startedAt);
  return finishedAt ? formatDurationMs(elapsed) : `${formatDurationMs(elapsed)}（运行中）`;
}

export function formatRelativeAge(epochMs?: number | null, nowMs = getServerNowMs()): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '—';
  }
  const diffSec = Math.max(0, Math.floor((nowMs - epochMs) / 1000));
  if (diffSec < 5) {
    return '刚刚';
  }
  if (diffSec < 60) {
    return `${diffSec} 秒前`;
  }
  const diffMin = Math.floor(diffSec / 60);
  if (diffMin < 60) {
    return `${diffMin} 分钟前`;
  }
  const diffHour = Math.floor(diffMin / 60);
  if (diffHour < 24) {
    return `${diffHour} 小时前`;
  }
  return `${Math.floor(diffHour / 24)} 天前`;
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

export function prettyPrintJson(raw?: string | null): string {
  if (!raw || raw.trim().length === 0) {
    return '';
  }
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

/**
 * 将长 UUIDv7 执行 ID 折叠为高辨识度紧凑格式（如 019b2a4f…8c2e），保留头尾便于人工核对。
 */
export function formatShortId(id?: string | null): string {
  if (!id) {
    return '—';
  }
  if (id.length <= 16) {
    return id;
  }
  return `${id.slice(0, 8)}…${id.slice(-4)}`;
}

/**
 * 将未来触发时间戳格式化为直观中文倒计时（如「12 秒后」「5 分钟后」）。
 */
export function formatFutureCountdown(epochMs?: number | null, nowMs = getServerNowMs()): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '';
  }
  const diffSec = Math.round((epochMs - nowMs) / 1000);
  if (diffSec <= 0) {
    return '即将触发';
  }
  if (diffSec < 60) {
    return `${diffSec} 秒后`;
  }
  const diffMin = Math.round(diffSec / 60);
  if (diffMin < 60) {
    return `${diffMin} 分钟后`;
  }
  const diffHour = Math.round(diffMin / 60);
  if (diffHour < 24) {
    return `${diffHour} 小时后`;
  }
  return `${Math.round(diffHour / 24)} 天后`;
}

/**
 * 按指定时区格式化时间戳并附带中文星期几（用于 Cron 未来触发预演直观核对工作日/节假日排除）。
 */
export function formatEpochWithWeekday(epochMs?: number | null, zoneId?: string): string {
  if (epochMs === undefined || epochMs === null || !Number.isFinite(epochMs)) {
    return '—';
  }
  try {
    return new Intl.DateTimeFormat('zh-CN', {
      timeZone: zoneId && zoneId.trim().length > 0 ? zoneId.trim() : undefined,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      weekday: 'short',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    }).format(new Date(epochMs));
  } catch {
    return formatEpochMs(epochMs);
  }
}

export interface NodeRuntimeMetadata {
  appName?: string;
  appVersion?: string;
  sdkVersion?: string;
  port?: number;
  pid?: number;
  javaVersion?: string;
  osName?: string;
  osArch?: string;
  virtualThreadsActive?: boolean;
}

/**
 * 解析 {@code WorkerNodeResponse.runtimeMetadata} JSON 字段，非法或为空时返回 null。
 */
export function parseNodeRuntimeMetadata(raw?: string | null): NodeRuntimeMetadata | null {
  if (!raw || raw.trim().length === 0) {
    return null;
  }
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as NodeRuntimeMetadata;
    }
  } catch {
    // 忽略非 JSON 历史内容
  }
  return null;
}
