/**
 * OverviewTrendChart 分桶成功率口径单测（Issue #154）：
 * 验证时间桶成功率与大盘 KPI 统一按 SUCCEEDED / (SUCCEEDED + FAILED) 计算，
 * 排除 CANCELLED 与 DISCARDED；无有效执行样本的桶返回空占位“—”。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import OverviewTrendChart from './OverviewTrendChart';

const setOptionSpy = vi.fn();

class ResizeObserverStub {
  observe() {}
  unobserve() {}
  disconnect() {}
}
vi.stubGlobal('ResizeObserver', ResizeObserverStub);

vi.mock('echarts/core', () => ({
  use: vi.fn(),
  init: vi.fn(() => ({
    setOption: setOptionSpy,
    resize: vi.fn(),
    dispose: vi.fn(),
  })),
  graphic: {
    LinearGradient: class LinearGradient {},
  },
}));

afterEach(() => {
  setOptionSpy.mockClear();
});

describe('OverviewTrendChart 分桶有效执行成功率口径', () => {
  it('排除 CANCELLED 与 DISCARDED 后准确计算各时间桶成功率，并在无有效样本时留空断线', () => {
    const baseMs = Date.UTC(2026, 11, 31, 14, 0, 0);
    render(
      <OverviewTrendChart
        theme="light"
        trend={[
          { bucketStartMs: baseMs, bucketEndMs: baseMs + 60_000, total: 26, succeeded: 23, failed: 0, cancelled: 1, discarded: 2 },
          { bucketStartMs: baseMs + 60_000, bucketEndMs: baseMs + 120_000, total: 13, succeeded: 3, failed: 1, cancelled: 5, discarded: 4 },
          { bucketStartMs: baseMs + 120_000, bucketEndMs: baseMs + 180_000, total: 5, succeeded: 0, failed: 0, cancelled: 3, discarded: 2 },
          { bucketStartMs: baseMs + 180_000, bucketEndMs: baseMs + 240_000, total: 6, succeeded: 0, failed: 2, cancelled: 4, discarded: 0 },
        ]}
      />,
    );

    // 1. 校验表格语义渲染的各桶成功率列
    const rows = screen.getAllByRole('row').slice(1);
    expect(rows).toHaveLength(4);
    expect(within(rows[0]).getAllByRole('cell')[6]).toHaveTextContent('100%');
    expect(within(rows[1]).getAllByRole('cell')[6]).toHaveTextContent('75%');
    expect(within(rows[2]).getAllByRole('cell')[6]).toHaveTextContent('—');
    expect(within(rows[3]).getAllByRole('cell')[6]).toHaveTextContent('0%');

    // 2. 校验传入 ECharts 折线序列的数据点（空有效样本为 null 断线）
    const optionArg = setOptionSpy.mock.calls.at(-1)?.[0] as {
      series?: Array<{ name?: string; data?: Array<number | null> }>;
    };
    const rateSeries = optionArg?.series?.find((s) => s.name === '成功率');
    expect(rateSeries?.data).toEqual([100, 75, null, 0]);
  });
});
