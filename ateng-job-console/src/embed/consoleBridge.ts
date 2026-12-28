/**
 * 控制台侧免登 iframe 桥接辅助：解析服务端权威起源白名单、应用主色/密度变量、
 * 定位初始宿主投递起源（严禁使用 '*' 广播）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { extractOriginFromUrl, isOriginAllowed, normalizeTrustedOrigin, parseAllowedOriginsMeta } from './origin';
import { sanitizeDensity, sanitizePrimaryColor, type EmbedDensity } from './protocol';

export const EMBED_HANDSHAKE_TIMEOUT_MS = 5_000;

/**
 * 读取服务端注入的 `<meta name="ateng-job-allowed-origins">` 并解析为精确起源白名单。
 * 生产环境严格遵循 fail-closed，仅在 Vite 本地 dev 模式下未注入时允许同源调试。
 */
export function readServerAllowedOrigins(): string[] {
  const meta = document.querySelector('meta[name="ateng-job-allowed-origins"]');
  const content = meta?.getAttribute('content') ?? '';
  const parsed = parseAllowedOriginsMeta(content, window.location.origin);
  if (parsed.length > 0) {
    return parsed;
  }
  if (import.meta.env.DEV) {
    const selfOrigin = normalizeTrustedOrigin(window.location.origin);
    return selfOrigin ? [selfOrigin] : [];
  }
  return [];
}

/**
 * 推算 READY 消息的合法定向投递起源清单（优先 ?parentOrigin= / document.referrer 命中项）。
 * 绝不返回通配符 '*'。
 */
export function resolveReadyTargetOrigins(allowedOrigins: readonly string[]): string[] {
  if (allowedOrigins.length === 0) {
    return [];
  }
  const params = new URLSearchParams(window.location.search);
  const candidates = [
    normalizeTrustedOrigin(params.get('parentOrigin') ?? ''),
    extractOriginFromUrl(document.referrer),
  ];
  for (const candidate of candidates) {
    if (candidate && isOriginAllowed(candidate, allowedOrigins)) {
      return [candidate];
    }
  }
  return [...allowedOrigins];
}

function computeBrandForeground(color: string): string {
  const hexMatch = color.match(/^#([0-9a-fA-F]{3,8})$/);
  if (!hexMatch) {
    return '#ffffff';
  }
  let hex = hexMatch[1];
  if (hex.length === 3 || hex.length === 4) {
    hex = `${hex[0]}${hex[0]}${hex[1]}${hex[1]}${hex[2]}${hex[2]}`;
  }
  if (hex.length < 6) {
    return '#ffffff';
  }
  const r = parseInt(hex.slice(0, 2), 16) / 255;
  const g = parseInt(hex.slice(2, 4), 16) / 255;
  const b = parseInt(hex.slice(4, 6), 16) / 255;
  const lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  return lum > 0.52 ? '#06212b' : '#ffffff';
}

/**
 * 应用经过严格净化的品牌主色 CSS 变量（拒绝一切非 Hex 或非安全函数色值）。
 */
export function applyPrimaryColorToDocument(raw: string | undefined | null): void {
  const safe = sanitizePrimaryColor(raw);
  if (!safe) {
    return;
  }
  const root = document.documentElement;
  root.style.setProperty('--brand', safe);
  root.style.setProperty('--brand-hover', `color-mix(in srgb, ${safe} 86%, black)`);
  root.style.setProperty('--brand-soft', `color-mix(in srgb, ${safe} 13%, transparent)`);
  root.style.setProperty('--brand-foreground', computeBrandForeground(safe));
}

/**
 * 应用界面布局密度（default / compact）。
 */
export function applyDensityToDocument(raw: EmbedDensity | string | undefined | null): void {
  const safe = sanitizeDensity(raw);
  if (!safe) {
    return;
  }
  document.documentElement.dataset.density = safe;
}
