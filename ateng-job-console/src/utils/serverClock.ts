/**
 * 服务端权威时钟偏移同步工具（消除浏览器本机时钟与数据库时钟偏差导致的“在线节点显示数分钟前”等失真）。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { useEffect, useState } from 'react';

let serverOffsetMs = 0;
let hasSyncedServerClock = false;

/**
 * 依据控制面响应中的 {@code serverTimeMs}（源自后端 DatabaseSyncedClock）校准本地时钟偏移。
 */
export function syncServerTime(serverTimeMs?: number | null): void {
  if (typeof serverTimeMs !== 'number' || !Number.isFinite(serverTimeMs) || serverTimeMs <= 0) {
    return;
  }
  serverOffsetMs = serverTimeMs - Date.now();
  hasSyncedServerClock = true;
}

/**
 * 返回校准后的当前服务端估算时间戳（UTC 毫秒）。
 */
export function getServerNowMs(): number {
  return Date.now() + serverOffsetMs;
}

/**
 * 返回当前已校准的时钟偏移毫秒数（供诊断展示或测试断言）。
 */
export function getServerClockOffsetMs(): number {
  return serverOffsetMs;
}

export function isServerClockSynced(): boolean {
  return hasSyncedServerClock;
}

/**
 * 重置时钟偏移（供单元测试隔离使用）。
 */
export function resetServerClock(): void {
  serverOffsetMs = 0;
  hasSyncedServerClock = false;
}

/**
 * 轻量定时心跳 Hook，用于驱动页面上的相对时间（倒计时、在途耗时、心跳距今）平稳刷新。
 */
export function useServerNowTick(intervalMs = 1_000, enabled = true): number {
  const [nowMs, setNowMs] = useState<number>(() => getServerNowMs());

  useEffect(() => {
    if (!enabled || intervalMs <= 0) {
      return;
    }
    setNowMs(getServerNowMs());
    const timer = window.setInterval(() => {
      setNowMs(getServerNowMs());
    }, intervalMs);
    return () => window.clearInterval(timer);
  }, [intervalMs, enabled]);

  return nowMs;
}
