/**
 * 服务端时钟同步与偏移校准工具单元测试：
 * 验证正/负时钟偏差补偿、非法时间忽略及 formatRelativeAge 在时钟漂移下不误报“2 分钟前”。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { formatRelativeAge } from './format';
import { getServerClockOffsetMs, getServerNowMs, syncServerTime } from './serverClock';

afterEach(() => {
  vi.restoreAllMocks();
  syncServerTime(Date.now());
});

describe('serverClock 服务端时钟偏移同步', () => {
  it('同步服务端毫秒时间后准确校准 getServerNowMs 与相对时间计算', () => {
    const clientNow = 1_800_000_000_000;
    const serverNow = clientNow - 120_000; // 服务端比浏览器慢 2 分钟
    vi.spyOn(Date, 'now').mockReturnValue(clientNow);

    syncServerTime(serverNow);
    expect(getServerClockOffsetMs()).toBe(-120_000);
    expect(getServerNowMs()).toBe(serverNow);

    // 节点刚在服务端时间 3 秒前上报心跳：若未校准会被误算成“2 分钟前”，校准后应显示“刚刚”
    expect(formatRelativeAge(serverNow - 3_000)).toBe('刚刚');
  });

  it('忽略空值或非正数服务端时间，避免破坏已校准偏移量', () => {
    const clientNow = 1_800_000_000_000;
    vi.spyOn(Date, 'now').mockReturnValue(clientNow);
    syncServerTime(clientNow + 5_000);
    expect(getServerClockOffsetMs()).toBe(5_000);

    syncServerTime(undefined);
    syncServerTime(null);
    syncServerTime(0);
    syncServerTime(-100);
    syncServerTime(Number.NaN);
    expect(getServerClockOffsetMs()).toBe(5_000);
  });
});
