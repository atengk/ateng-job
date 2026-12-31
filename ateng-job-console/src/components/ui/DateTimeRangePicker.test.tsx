/**
 * DateTimeRangePicker 组件单元测试：覆盖快捷预设、精确到秒解析、顺序/跨度校验与清空重置。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { DateTimeRangePicker, type DateTimeRangeValue } from './DateTimeRangePicker';

function ControlledWrapper({
  initial = {},
  maxSpanMs,
  onChangeSpy,
}: {
  initial?: DateTimeRangeValue;
  maxSpanMs?: number;
  onChangeSpy: (v: DateTimeRangeValue) => void;
}) {
  const [val, setVal] = useState<DateTimeRangeValue>(initial);
  return (
    <DateTimeRangePicker
      value={val}
      maxSpanMs={maxSpanMs}
      now={() => new Date(2026, 11, 28, 12, 0, 0).getTime()}
      onChange={(next) => {
        setVal(next);
        onChangeSpy(next);
      }}
    />
  );
}

describe('DateTimeRangePicker', () => {
  it('支持近 15m / 1h / 24h / 7d 快捷时间窗预设并精确产出毫秒范围', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    render(<ControlledWrapper onChangeSpy={onChange} />);

    const expectedEnd = new Date(2026, 11, 28, 12, 0, 0).getTime();

    await user.click(screen.getByRole('button', { name: '近 15m' }));
    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: expectedEnd - 15 * 60_000,
      toMs: expectedEnd,
    });
    expect(screen.getByRole('button', { name: '近 15m' })).toHaveAttribute('aria-pressed', 'true');

    await user.click(screen.getByRole('button', { name: '近 1h' }));
    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: expectedEnd - 60 * 60_000,
      toMs: expectedEnd,
    });

    await user.click(screen.getByRole('button', { name: '近 24h' }));
    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: expectedEnd - 24 * 60 * 60_000,
      toMs: expectedEnd,
    });

    await user.click(screen.getByRole('button', { name: '近 7d' }));
    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: expectedEnd - 7 * 24 * 60 * 60_000,
      toMs: expectedEnd,
    });

    await user.click(screen.getByRole('button', { name: '清空时间范围' }));
    expect(onChange).toHaveBeenLastCalledWith({ fromMs: undefined, toMs: undefined });
  });

  it('非整秒时钟按向上取整至整秒生成快捷时间窗，避免漏掉当秒新记录', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    render(
      <DateTimeRangePicker
        value={{}}
        now={() => new Date(2026, 11, 28, 12, 0, 0, 250).getTime()}
        onChange={onChange}
      />,
    );
    const expectedEnd = new Date(2026, 11, 28, 12, 0, 1, 0).getTime();
    await user.click(screen.getByRole('button', { name: '近 15m' }));
    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: expectedEnd - 15 * 60_000,
      toMs: expectedEnd,
    });
  });

  it('校验精确到秒起止顺序与最大跨度，非法时不触发 onChange', () => {
    const onChange = vi.fn();
    render(<ControlledWrapper maxSpanMs={2 * 86_400_000} onChangeSpy={onChange} />);

    const fromInput = screen.getByLabelText('起始');
    const toInput = screen.getByLabelText('截止');

    fireEvent.change(fromInput, { target: { value: '2026-12-28T10:15:30' } });
    fireEvent.change(toInput, { target: { value: '2026-12-28T10:15:45' } });
    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: new Date(2026, 11, 28, 10, 15, 30).getTime(),
      toMs: new Date(2026, 11, 28, 10, 15, 45).getTime(),
    });
    expect(fromInput).toHaveAttribute('aria-invalid', 'false');

    const prevCalls = onChange.mock.calls.length;
    fireEvent.change(fromInput, { target: { value: '2026-12-28T11:00:00' } });
    expect(screen.getByRole('alert')).toHaveTextContent('起始时间不能晚于截止时间');
    expect(fromInput).toHaveAttribute('aria-invalid', 'true');
    expect(onChange).toHaveBeenCalledTimes(prevCalls);

    fireEvent.change(fromInput, { target: { value: '2026-12-20T00:00:00' } });
    expect(screen.getByRole('alert')).toHaveTextContent('不能超过 2 天');
    expect(onChange).toHaveBeenCalledTimes(prevCalls);
  });

  it('支持通过定制日历与时分秒浮层面板选择日期与时间', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    render(
      <ControlledWrapper
        initial={{
          fromMs: new Date(2026, 11, 27, 10, 0, 0).getTime(),
          toMs: new Date(2026, 11, 28, 12, 0, 0).getTime(),
        }}
        onChangeSpy={onChange}
      />,
    );

    await user.click(screen.getByRole('button', { name: '打开起始时间日历面板' }));
    await user.click(screen.getByRole('button', { name: '2026年12月28日' }));
    await user.click(screen.getByRole('button', { name: '确定' }));

    expect(onChange).toHaveBeenLastCalledWith({
      fromMs: new Date(2026, 11, 28, 10, 0, 0).getTime(),
      toMs: new Date(2026, 11, 28, 12, 0, 0).getTime(),
    });
  });

  it('初始受控范围命中快捷跨度（如近 24h）时自动点亮对应预设激活态', () => {
    const end = new Date(2026, 11, 28, 12, 0, 0).getTime();
    const start = end - 24 * 60 * 60_000;
    render(
      <ControlledWrapper
        initial={{ fromMs: start, toMs: end }}
        onChangeSpy={vi.fn()}
      />,
    );

    expect(screen.getByRole('button', { name: '近 24h' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('button', { name: '近 1h' })).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByRole('button', { name: '近 7d' })).toHaveAttribute('aria-pressed', 'false');
  });
});
