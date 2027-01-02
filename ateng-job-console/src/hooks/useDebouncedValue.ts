/**
 * 通用输入防抖 Hook，统一用于全站实时搜索框，避免每次敲键即刻请求或触发受限权限 403 报错风暴。
 *
 * @author Ateng
 * @since 2027-01-02
 */
import { useEffect, useState } from 'react';

export function useDebouncedValue<T>(value: T, delayMs = 250): T {
  const [debounced, setDebounced] = useState<T>(value);

  useEffect(() => {
    if (delayMs <= 0) {
      setDebounced(value);
      return;
    }
    const timer = window.setTimeout(() => {
      setDebounced(value);
    }, delayMs);
    return () => window.clearTimeout(timer);
  }, [value, delayMs]);

  return debounced;
}
