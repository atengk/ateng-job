/**
 * DefinitionRevision 变更历史字段级 Diff 格式化与快照对比单元测试。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { describe, expect, it } from 'vitest';
import {
  REVISION_ACTION_META,
  computeSnapshotDiff,
  formatRevisionDiffRows,
} from './revisionDiff';

describe('revisionDiff 修订历史字段级 Diff 格式化', () => {
  it('将结构化 diff 条目归一化为带中文标签、变更类型与 JSON 美化文本的展示行', () => {
    const rows = formatRevisionDiffRows([
      {
        field: 'triggerConfig',
        before: '{"cron":"0 */10 * * * *","zoneId":"Asia/Shanghai"}',
        after: '{"cron":"0 */5 * * * *","zoneId":"Asia/Shanghai"}',
      },
      {
        field: 'calendarKey',
        before: undefined,
        after: 'cn-holidays-2026',
      },
      {
        field: 'description',
        before: '旧说明',
        after: undefined,
      },
      {
        field: 'executionMode',
        before: 'CLUSTER',
        after: 'BROADCAST',
      },
    ]);

    expect(rows).toHaveLength(4);
    expect(rows[0]).toMatchObject({
      field: 'triggerConfig',
      label: '触发配置 (triggerConfig)',
      changeType: 'modified',
      isMultiline: true,
    });
    expect(rows[0].beforeDisplay).toContain('"cron": "0 */10 * * * *"');
    expect(rows[0].afterDisplay).toContain('"cron": "0 */5 * * * *"');

    expect(rows[1]).toMatchObject({
      field: 'calendarKey',
      changeType: 'added',
      beforeDisplay: '（空）',
      afterDisplay: 'cn-holidays-2026',
    });

    expect(rows[2]).toMatchObject({
      field: 'description',
      changeType: 'removed',
      beforeDisplay: '旧说明',
      afterDisplay: '（空）',
    });

    expect(rows[3]).toMatchObject({
      field: 'executionMode',
      changeType: 'modified',
      beforeDisplay: 'CLUSTER',
      afterDisplay: 'BROADCAST',
    });

    const shardingRows = formatRevisionDiffRows([
      { field: 'executionMode', before: 'CLUSTER', after: 'SHARDING' },
      { field: 'shardMaxConcurrency', before: '0', after: '4' },
      { field: 'shardFailFast', before: 'false', after: 'true' },
      { field: 'shardReduceOnPartialFailure', before: 'false', after: 'true' },
    ]);
    expect(shardingRows.map((row) => row.label)).toEqual([
      '执行模式 (executionMode)',
      '分片并发上限 (shardMaxConcurrency)',
      '分片失败快速止损 (shardFailFast)',
      '部分失败仍执行汇总 (shardReduceOnPartialFailure)',
    ]);
  });

  it('提供全部 5 种修订动作语义元数据并支持两份完整快照客户端对比', () => {
    expect(Object.keys(REVISION_ACTION_META)).toEqual([
      'CREATE',
      'UPDATE',
      'ENABLE',
      'DISABLE',
      'ROLLBACK',
    ]);

    const diff = computeSnapshotDiff(
      { displayName: '旧名称', maxRetries: 1, enabled: true },
      { displayName: '新名称', maxRetries: 1, enabled: false, calendarKey: 'cn-2026' },
    );
    expect(diff).toEqual([
      { field: 'displayName', before: '旧名称', after: '新名称' },
      { field: 'enabled', before: 'true', after: 'false' },
      { field: 'calendarKey', before: undefined, after: 'cn-2026' },
    ]);
  });
});
