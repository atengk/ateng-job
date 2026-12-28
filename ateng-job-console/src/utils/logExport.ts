/**
 * 执行日志完整分页拉取与纯文本 .log 导出工具（UTF-8 / LF）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { ExecutionLogItemResponse, ExecutionLogPageResponse } from '../api/types';

export const LOG_EXPORT_PAGE_LIMIT = 1000;
const MAX_PAGES_PER_ATTEMPT = 200;
const MAX_EXPORT_ATTEMPTS = 1000;

export interface ExecutionLogExportMeta {
  executionId: string;
  definitionKey?: string;
  status?: string;
  totalAttempts: number;
}

export type FetchLogPageFn = (
  executionId: string,
  params: { attempt: number; afterSeq: number; limit: number },
) => Promise<ExecutionLogPageResponse>;

export interface CollectedExecutionLogs {
  entries: ExecutionLogItemResponse[];
  resolvedAttempts: number;
}

/**
 * 格式化单条结构化执行日志为易于检索存档的纯文本行。
 */
export function formatLogExportLine(entry: ExecutionLogItemResponse): string {
  const tsIso =
    typeof entry.ts === 'number' && Number.isFinite(entry.ts)
      ? new Date(entry.ts).toISOString()
      : '----';
  const attemptNo = entry.attempt ?? 1;
  const seqStr = String(entry.seq ?? 0).padStart(5, '0');
  const level = (entry.level ?? 'INFO').padEnd(6, ' ').trimEnd();
  const message = (entry.message ?? '').replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  return `[${tsIso}] [Attempt #${attemptNo}] [#${seqStr}] [${level}] ${message}`;
}

/**
 * 组装包含执行元信息头部与全部分段日志正文的 UTF-8 LF 纯文本文件内容。
 */
export function buildExecutionLogDocument(
  meta: ExecutionLogExportMeta,
  entries: ExecutionLogItemResponse[],
): string {
  const header = [
    `# AtengJob Execution Logs`,
    `# executionId: ${meta.executionId}`,
    `# definitionKey: ${meta.definitionKey ?? '-'}`,
    `# status: ${meta.status ?? '-'}`,
    `# attempts: ${Math.max(1, meta.totalAttempts)}`,
    `# totalLines: ${entries.length}`,
    '',
  ];
  if (entries.length === 0) {
    return `${header.join('\n')}(暂无持久化日志记录)\n`;
  }
  const lines = entries.map(formatLogExportLine);
  return `${header.join('\n')}${lines.join('\n')}\n`;
}

/**
 * 生成安全的 .log 导出文件名（剥离路径分隔符与特殊字符）。
 */
export function buildLogExportFilename(definitionKey: string | undefined, executionId: string): string {
  const sanitize = (raw: string) =>
    raw
      .trim()
      .replace(/\.{2,}/g, '-')
      .replace(/[^a-zA-Z0-9._-]+/g, '-')
      .replace(/^[.-]+|[.-]+$/g, '')
      .slice(0, 64);
  const safeDef = definitionKey ? sanitize(definitionKey) : 'execution';
  const safeId = sanitize(executionId) || 'logs';
  return `${safeDef || 'execution'}-${safeId}.log`;
}

/**
 * 顺序分页拉取指定执行实例全部分段（1..latestAttempt）的完整持久化日志；
 * 若导出过程中服务端发生重试导致 {@code latestAttempt} 增长，自动向后扩展拉取新增分段。
 */
export async function fetchAllExecutionLogs(
  executionId: string,
  totalAttempts: number,
  fetchPage: FetchLogPageFn,
  pageLimit = LOG_EXPORT_PAGE_LIMIT,
): Promise<CollectedExecutionLogs> {
  let maxAttempt = Math.max(1, Math.min(totalAttempts, MAX_EXPORT_ATTEMPTS));
  const collected: ExecutionLogItemResponse[] = [];

  for (let attempt = 1; attempt <= maxAttempt; attempt++) {
    let afterSeq = 0;
    for (let pageIndex = 0; pageIndex < MAX_PAGES_PER_ATTEMPT; pageIndex++) {
      const page = await fetchPage(executionId, {
        attempt,
        afterSeq,
        limit: pageLimit,
      });
      if (typeof page.latestAttempt === 'number' && page.latestAttempt > maxAttempt) {
        maxAttempt = Math.min(page.latestAttempt, MAX_EXPORT_ATTEMPTS);
      }
      const items = page.items ?? [];
      for (const item of items) {
        collected.push(item);
      }
      const nextCursor = page.nextAfterSeq ?? afterSeq;
      if (!page.hasMore || items.length === 0 || nextCursor <= afterSeq) {
        break;
      }
      afterSeq = nextCursor;
    }
  }
  return { entries: collected, resolvedAttempts: maxAttempt };
}

/**
 * 触发浏览器原生 UTF-8 纯文本文件下载并及时释放 Blob Object URL。
 */
export function triggerTextFileDownload(filename: string, content: string): void {
  const blob = new Blob([content], { type: 'text/plain;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  anchor.style.display = 'none';
  document.body.appendChild(anchor);
  try {
    anchor.click();
  } finally {
    document.body.removeChild(anchor);
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}
