/**
 * 宿主侧轻薄免登 iframe 桥接 SDK（随单 Jar 导出为 /ateng-job/embed-sdk.js，零第三方依赖）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { extractOriginFromUrl, isOriginAllowed, normalizeTrustedOrigin } from './origin';
import {
  EMBED_NAMESPACE, EMBED_VERSION, createEmbedMessage, parseEmbedMessage,
  sanitizeDensity, sanitizeExpiresAt, sanitizePrimaryColor, sanitizeRoutePath,
  sanitizeTenantId, sanitizeTheme, sanitizeToken,
  type EmbedAuthMode, type EmbedDensity, type EmbedMessageType,
  type EmbedPayloadMap, type EmbedTheme, type ThemeChangePayload,
} from './protocol';

export const PROTOCOL_NAMESPACE = EMBED_NAMESPACE;
export const PROTOCOL_VERSION = EMBED_VERSION;

export interface AccessTokenResult { accessToken: string; expiresAt?: number; }
export type TokenProvider = (
  reason: 'init' | 'refresh',
) => string | AccessTokenResult | null | undefined | Promise<string | AccessTokenResult | null | undefined>;

export interface EmbedMountOptions {
  consoleUrl: string;
  container?: HTMLElement;
  iframe?: HTMLIFrameElement;
  allowedOrigin?: string;
  authMode?: EmbedAuthMode;
  tenantId?: string;
  theme?: EmbedTheme;
  primaryColor?: string;
  density?: EmbedDensity;
  initialPath?: string;
  syncHostQuery?: boolean | string;
  getAccessToken?: TokenProvider;
  onReady?: () => void;
  onRouteChange?: (path: string, search: string) => void;
  onAuthRefreshError?: (error: unknown) => void;
}

export interface EmbedBridgeHandle {
  readonly iframe: HTMLIFrameElement;
  setToken(accessToken: string, expiresAt?: number): void;
  setTheme(options: ThemeChangePayload): void;
  setTenant(tenantId: string): void;
  navigate(path: string): void;
  destroy(): void;
}

function normalizeToken(raw: string | AccessTokenResult | null | undefined): AccessTokenResult | null {
  if (!raw) return null;
  if (typeof raw === 'string') {
    const accessToken = sanitizeToken(raw);
    return accessToken ? { accessToken } : null;
  }
  const accessToken = sanitizeToken(raw.accessToken);
  return accessToken ? { accessToken, expiresAt: sanitizeExpiresAt(raw.expiresAt) } : null;
}

/** 挂载控制台 iframe 并建立严格 (scheme, host, port) 起源校验的 8 消息桥接会话。 */
export function mount(options: EmbedMountOptions): EmbedBridgeHandle {
  const targetUrl = new URL(options.consoleUrl, window.location.href);
  const derivedOrigin = extractOriginFromUrl(targetUrl.href);
  const targetOrigin = options.allowedOrigin ? normalizeTrustedOrigin(options.allowedOrigin) : derivedOrigin;
  if (!derivedOrigin || !targetOrigin || targetOrigin !== derivedOrigin) {
    throw new Error('ateng-job 嵌入目标 URL 或 allowedOrigin 非法（必须为精确 HTTP(S) 起源，严禁 * 或 null）');
  }
  const authMode: EmbedAuthMode = options.authMode === 'cookie' ? 'cookie' : 'token';
  const queryKey = options.syncHostQuery === false ? null : typeof options.syncHostQuery === 'string' ? options.syncHostQuery : 'jobPath';
  const hostPath = queryKey ? sanitizeRoutePath(new URLSearchParams(window.location.search).get(queryKey)) : undefined;
  const initialPath = hostPath ?? sanitizeRoutePath(options.initialPath);
  const initTheme = sanitizeTheme(options.theme);
  const initPrimary = sanitizePrimaryColor(options.primaryColor);
  const initDensity = sanitizeDensity(options.density);
  const initTenant = sanitizeTenantId(options.tenantId);

  targetUrl.searchParams.set('embed', '1');
  if (authMode === 'cookie') targetUrl.searchParams.set('auth', 'cookie');
  if (initTheme) targetUrl.searchParams.set('theme', initTheme);
  if (initPrimary) targetUrl.searchParams.set('primaryColor', initPrimary);
  if (initDensity) targetUrl.searchParams.set('density', initDensity);
  const hostOrigin = normalizeTrustedOrigin(window.location.origin);
  if (hostOrigin) targetUrl.searchParams.set('parentOrigin', hostOrigin);
  if (initialPath) targetUrl.hash = `#${initialPath}`;

  const iframe = options.iframe ?? document.createElement('iframe');
  if (!options.iframe) {
    if (!options.container) throw new Error('ateng-job embed-sdk 必须传入 container 或 iframe');
    iframe.style.cssText = 'width:100%;height:100%;border:0;display:block;';
    iframe.setAttribute('title', 'ateng-job 调度控制台');
    options.container.appendChild(iframe);
  }
  iframe.src = targetUrl.href;

  const post = <T extends EmbedMessageType>(type: T, payload: EmbedPayloadMap[T]) =>
    iframe.contentWindow?.postMessage(createEmbedMessage(type, payload), targetOrigin);
  const syncQuery = (safePath: string) => {
    if (!queryKey) return;
    const url = new URL(window.location.href); url.searchParams.set(queryKey, safePath);
    window.history.replaceState(window.history.state, '', url.href);
  };
  const resolveToken = async (reason: 'init' | 'refresh') =>
    options.getAccessToken ? normalizeToken(await options.getAccessToken(reason)) : null;

  const onMessage = async (event: MessageEvent) => {
    if (event.source !== iframe.contentWindow || !isOriginAllowed(event, [targetOrigin])) return;
    const msg = parseEmbedMessage(event.data);
    if (!msg) return;
    if (msg.type === 'READY') {
      const tok = await resolveToken('init').catch((err) => { options.onAuthRefreshError?.(err); return null; });
      post('INIT', {
        ...(tok ? { accessToken: tok.accessToken, ...(tok.expiresAt ? { expiresAt: tok.expiresAt } : {}) } : {}),
        ...(initTenant ? { tenantId: initTenant } : {}),
        ...(initTheme ? { theme: initTheme } : {}),
        ...(initPrimary ? { primaryColor: initPrimary } : {}),
        ...(initDensity ? { density: initDensity } : {}),
        ...(initialPath ? { initialPath } : {}),
      });
      options.onReady?.();
    } else if (msg.type === 'AUTH_REFRESH_REQUEST') {
      const reqId = typeof msg.payload.requestId === 'string' ? msg.payload.requestId : undefined;
      try {
        const tok = await resolveToken('refresh');
        if (tok) post('AUTH_TOKEN', { accessToken: tok.accessToken, ...(tok.expiresAt ? { expiresAt: tok.expiresAt } : {}), ...(reqId ? { requestId: reqId } : {}) });
      } catch (err) { options.onAuthRefreshError?.(err); }
    } else if (msg.type === 'ROUTE_CHANGE') {
      const safePath = sanitizeRoutePath(`${msg.payload.path ?? ''}${typeof msg.payload.search === 'string' ? msg.payload.search : ''}`);
      if (!safePath) return;
      syncQuery(safePath);
      const qIdx = safePath.indexOf('?');
      options.onRouteChange?.(qIdx >= 0 ? safePath.slice(0, qIdx) : safePath, qIdx >= 0 ? safePath.slice(qIdx) : '');
    }
  };
  const onPopState = () => {
    const path = queryKey ? sanitizeRoutePath(new URLSearchParams(window.location.search).get(queryKey)) : undefined;
    if (path) post('NAVIGATE', { path });
  };
  window.addEventListener('message', onMessage);
  window.addEventListener('popstate', onPopState);
  return {
    iframe,
    setToken(accessToken, expiresAt) { const safe = sanitizeToken(accessToken); if (safe) post('AUTH_TOKEN', { accessToken: safe, ...(sanitizeExpiresAt(expiresAt) ? { expiresAt: sanitizeExpiresAt(expiresAt) } : {}) }); },
    setTheme(t) { post('THEME_CHANGE', { ...(sanitizeTheme(t.theme) ? { theme: t.theme } : {}), ...(sanitizePrimaryColor(t.primaryColor) ? { primaryColor: sanitizePrimaryColor(t.primaryColor) } : {}), ...(sanitizeDensity(t.density) ? { density: t.density } : {}) }); },
    setTenant(tenantId) { const safe = sanitizeTenantId(tenantId); if (safe) post('TENANT_CHANGE', { tenantId: safe }); },
    navigate(path) { const safe = sanitizeRoutePath(path); if (safe) { syncQuery(safe); post('NAVIGATE', { path: safe }); } },
    destroy() { window.removeEventListener('message', onMessage); window.removeEventListener('popstate', onPopState); },
  };
}
