/**
 * authSession 独立态访问令牌存储边界单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  STANDALONE_TOKEN_SESSION_KEY,
  applyStandaloneToken,
  clearStandaloneToken,
  normalizeBearerTokenInput,
  restoreStandaloneToken,
} from './authSession';
import { createAuthHeaders, hasMemoryAccessToken, setMemoryAccessToken } from './client';

afterEach(() => {
  setMemoryAccessToken(null);
  window.localStorage.clear();
  window.sessionStorage.clear();
  vi.restoreAllMocks();
});

describe('authSession 独立态令牌状态机与存储隔离红线', () => {
  it('正确归一化原始令牌并容错剥离 Bearer 前缀', () => {
    expect(normalizeBearerTokenInput('  my-secret-token  ')).toBe('my-secret-token');
    expect(normalizeBearerTokenInput('Bearer my-secret-token')).toBe('my-secret-token');
    expect(normalizeBearerTokenInput('bearer   abc-123  ')).toBe('abc-123');
    expect(normalizeBearerTokenInput('   ')).toBe('');
  });

  it('默认不记住时仅驻留内存闭包，localStorage 与 sessionStorage 均保持为空', () => {
    const applied = applyStandaloneToken('Bearer tok-mem-only', false, false);
    expect(applied).toBe('tok-mem-only');
    expect(hasMemoryAccessToken()).toBe(true);
    expect(createAuthHeaders().get('Authorization')).toBe('Bearer tok-mem-only');
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it('仅显式勾选当前标签页记住时写入 sessionStorage，且绝不写入 localStorage', () => {
    applyStandaloneToken('tok-tab-remember', true, false);
    expect(window.sessionStorage.getItem(STANDALONE_TOKEN_SESSION_KEY)).toBe('tok-tab-remember');
    expect(window.localStorage.length).toBe(0);

    // 模拟刷新后清空内存并从 sessionStorage 恢复
    setMemoryAccessToken(null);
    const restored = restoreStandaloneToken(false);
    expect(restored).toEqual({ active: true, rememberedInSession: true });
    expect(createAuthHeaders().get('Authorization')).toBe('Bearer tok-tab-remember');

    // 退出后彻底清空内存与 sessionStorage
    clearStandaloneToken(false);
    expect(hasMemoryAccessToken()).toBe(false);
    expect(window.sessionStorage.getItem(STANDALONE_TOKEN_SESSION_KEY)).toBeNull();
  });

  it('嵌入态（embedMode=true）严禁读写 sessionStorage 与 localStorage', () => {
    window.sessionStorage.setItem(STANDALONE_TOKEN_SESSION_KEY, 'pre-existing-standalone-token');
    const getItemSpy = vi.spyOn(Storage.prototype, 'getItem');
    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem');
    const removeItemSpy = vi.spyOn(Storage.prototype, 'removeItem');

    const restored = restoreStandaloneToken(true);
    expect(restored).toEqual({ active: false, rememberedInSession: false });
    expect(hasMemoryAccessToken()).toBe(false);

    applyStandaloneToken('embed-tok', true, true);
    expect(hasMemoryAccessToken()).toBe(true);

    clearStandaloneToken(true);
    expect(hasMemoryAccessToken()).toBe(false);

    expect(getItemSpy).not.toHaveBeenCalled();
    expect(setItemSpy).not.toHaveBeenCalled();
    expect(removeItemSpy).not.toHaveBeenCalled();
    expect(window.localStorage.length).toBe(0);
  });
});
