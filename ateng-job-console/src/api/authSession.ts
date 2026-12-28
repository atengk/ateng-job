/**
 * 独立态控制台访问令牌会话状态机。
 *
 * <p>默认仅将令牌驻留在内存闭包（{@code client.ts}）中；仅当处于非嵌入独立模式且运维人员
 * 显式勾选“仅在当前标签页记住”时才写入 {@code sessionStorage}。任何模式下均严禁写入
 * {@code localStorage} 或 Cookie；处于 {@code ?embed=1} 嵌入模式时严禁读写任何 Web Storage。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { setMemoryAccessToken } from './client';

export const STANDALONE_TOKEN_SESSION_KEY = 'ateng-job-standalone-token';

export interface StandaloneRestoreResult {
  active: boolean;
  rememberedInSession: boolean;
}

/**
 * 归一化用户输入的访问令牌：去除首尾空白并兼容容错剥离误粘贴的 {@code Bearer } 前缀。
 */
export function normalizeBearerTokenInput(raw: string): string {
  const trimmed = raw.trim();
  if (/^bearer\s+/i.test(trimmed)) {
    return trimmed.replace(/^bearer\s+/i, '').trim();
  }
  return trimmed;
}

/**
 * 启动期按模式恢复独立态访问令牌（嵌入态严格短路，绝不触碰任何浏览器存储）。
 */
export function restoreStandaloneToken(embedMode: boolean): StandaloneRestoreResult {
  if (embedMode) {
    return { active: false, rememberedInSession: false };
  }
  try {
    const saved = window.sessionStorage.getItem(STANDALONE_TOKEN_SESSION_KEY);
    if (saved && saved.trim().length > 0) {
      const normalized = normalizeBearerTokenInput(saved);
      if (normalized.length > 0) {
        setMemoryAccessToken(normalized);
        return { active: true, rememberedInSession: true };
      }
    }
  } catch {
    // 受限浏览器环境下忽略 sessionStorage 读取异常，回退纯内存态
  }
  return { active: false, rememberedInSession: false };
}

/**
 * 将已验证通过的访问令牌写入内存闭包；仅在独立态且显式勾选时持久化到当前标签页 sessionStorage。
 */
export function applyStandaloneToken(
  rawToken: string,
  rememberInTab: boolean,
  embedMode: boolean,
): string {
  const token = normalizeBearerTokenInput(rawToken);
  if (token.length === 0) {
    throw new Error('请输入有效的访问令牌');
  }
  setMemoryAccessToken(token);
  if (!embedMode) {
    try {
      if (rememberInTab) {
        window.sessionStorage.setItem(STANDALONE_TOKEN_SESSION_KEY, token);
      } else {
        window.sessionStorage.removeItem(STANDALONE_TOKEN_SESSION_KEY);
      }
    } catch {
      // 忽略受限环境下的 sessionStorage 写入异常
    }
  }
  return token;
}

/**
 * 彻底清空内存态访问令牌；独立态同步移除当前标签页 sessionStorage 记录。
 */
export function clearStandaloneToken(embedMode: boolean): void {
  setMemoryAccessToken(null);
  if (embedMode) {
    return;
  }
  try {
    window.sessionStorage.removeItem(STANDALONE_TOKEN_SESSION_KEY);
  } catch {
    // 忽略受限环境下的存储清理异常
  }
}
