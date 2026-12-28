/**
 * logExport 完整日志分页拉取与 .log 纯文本导出工具单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it, vi } from 'vitest';
import {
  buildExecutionLogDocument,
  buildLogExportFilename,
  fetchAllExecutionLogs,
  formatLogExportLine,
} from './logExport';
import type { ExecutionLogItemResponse, ExecutionLogPageResponse } from '../api/types';

describe('logExport 日志分页收集与纯文本导出格式', () => {
  it('按标准格式输出时间戳、Attempt、Seq、级别与消息正文', () => {
    const line = formatLogExportLine({
      attempt: 2,
      seq: 12,
      ts: Date.UTC(2026, 11, 28, 9, 30, 0, 123),
      level: 'WARN',
      message: '重试即将开始\r\n第二行',
    });
    expect(line).toBe('[2026-12-28T09:30:00.123Z] [Attempt #2] [#00012] [WARN] 重试即将开始\n第二行');
  });

  it('构建带元信息头与 UTF-8 LF 换行的完整 .log 文档，并正确处理空日志', () => {
    const emptyDoc = buildExecutionLogDocument(
      { executionId: 'exec-001', definitionKey: 'order-sync', status: 'SUCCEEDED', totalAttempts: 1 },
      [],
    );
    expect(emptyDoc).toContain('# executionId: exec-001');
    expect(emptyDoc).toContain('# totalLines: 0');
    expect(emptyDoc).toContain('(暂无持久化日志记录)');
    expect(emptyDoc).not.toContain('\r');

    const entries: ExecutionLogItemResponse[] = [
      { attempt: 1, seq: 1, ts: 0, level: 'INFO', message: 'start' },
      { attempt: 1, seq: 2, ts: 1000, level: 'ERROR', message: 'boom' },
    ];
    const doc = buildExecutionLogDocument(
      { executionId: 'exec-002', definitionKey: 'order-sync', status: 'FAILED', totalAttempts: 1 },
      entries,
    );
    expect(doc).toContain('# totalLines: 2');
    expect(doc).toContain('[Attempt #1] [#00001] [INFO] start');
    expect(doc).toContain('[Attempt #1] [#00002] [ERROR] boom');
  });

  it('安全清洗文件名防止路径穿越字符', () => {
    expect(buildLogExportFilename('../order/sync', '019d-exec-1')).toBe('order-sync-019d-exec-1.log');
    expect(buildLogExportFilename(undefined, 'exec-99')).toBe('execution-exec-99.log');
  });

  it('按 attempt 与 afterSeq 游标顺序拉取跨分页全量日志', async () => {
    const fetchPage = vi.fn(
      async (
        _id: string,
        params: { attempt: number; afterSeq: number; limit: number },
      ): Promise<ExecutionLogPageResponse> => {
        if (params.attempt === 1 && params.afterSeq === 0) {
          return {
            executionId: 'exec-1',
            attempt: 1,
            latestAttempt: 2,
            hasMore: true,
            nextAfterSeq: 2,
            items: [
              { attempt: 1, seq: 1, ts: 100, level: 'INFO', message: 'a1-l1' },
              { attempt: 1, seq: 2, ts: 200, level: 'WARN', message: 'a1-l2' },
            ],
          };
        }
        if (params.attempt === 1 && params.afterSeq === 2) {
          return {
            executionId: 'exec-1',
            attempt: 1,
            latestAttempt: 2,
            hasMore: false,
            nextAfterSeq: 3,
            items: [{ attempt: 1, seq: 3, ts: 300, level: 'ERROR', message: 'a1-l3' }],
          };
        }
        return {
          executionId: 'exec-1',
          attempt: 2,
          latestAttempt: 2,
          hasMore: false,
          nextAfterSeq: 1,
          items: [{ attempt: 2, seq: 1, ts: 400, level: 'INFO', message: 'a2-l1' }],
        };
      },
    );

    const result = await fetchAllExecutionLogs('exec-1', 1, fetchPage, 2);
    expect(fetchPage).toHaveBeenCalledTimes(3);
    expect(result.resolvedAttempts).toBe(2);
    expect(result.entries.map((item) => item.message)).toEqual(['a1-l1', 'a1-l2', 'a1-l3', 'a2-l1']);
  });
});
