/**
 * 宿主侧轻薄免登 iframe 桥接 SDK（随单 Jar 导出为 /ateng-job/embed-sdk.js，零第三方依赖）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { extractOriginFromUrl, isOriginAllowed, normalizeTrustedOrigin } from './origin';
import {
  DEFAULT_AUTH_HEADER_NAME, DEFAULT_TENANT_HEADER_NAME,
  EMBED_NAMESPACE, EMBED_VERSION, createEmbedMessage, parseEmbedMessage,
  sanitizeAuthHeaderName, sanitizeAuthHeaderPrefix,
  sanitizeCapabilities, sanitizeDensity, sanitizeExpiresAt, sanitizePrimaryColor, sanitizeRoutePath,
  sanitizeSidebarMode, sanitizeTenantHeaderName, sanitizeTenantId, sanitizeTheme, sanitizeToken,
  type EmbedAuthMode, type EmbedCapabilities, type EmbedDensity, type EmbedMessageType,
  type EmbedPayloadMap, type EmbedSidebarMode, type EmbedTheme, type ThemeChangePayload,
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
  /** 可选自定义认证 HTTP 请求头名（默认 'Authorization'，例如 'satoken-admin'）。 */
  authHeaderName?: string;
  /** 可选自定义认证头值前缀（默认 'Bearer '；传空字符串 '' 时发送裸令牌值）。 */
  authHeaderPrefix?: string;
  /** 可选自定义租户覆盖 HTTP 请求头名（默认 'X-Tenant-Id'，例如 'X-Ateng-Job-Tenant'）。 */
  tenantHeaderName?: string;
  tenantId?: string;
  theme?: EmbedTheme;
  primaryColor?: string;
  density?: EmbedDensity;
  /** 控制台左侧菜单展示模式：expanded（默认完整）/ collapsed（图标栏）/ hidden（隐藏由宿主接管）。 */
  sidebar?: EmbedSidebarMode;
  initialPath?: string;
  syncHostQuery?: boolean | string;
  getAccessToken?: TokenProvider;
  onReady?: () => void;
  /** 控制台完成 /bootstrap 并向宿主透出运行时能力位（如 logSearch / celExpression）时回调（同值去重）。 */
  onCapabilities?: (capabilities: EmbedCapabilities) => void;
  onRouteChange?: (path: string, search: string) => void;
  onAuthRefreshError?: (error: unknown) => void;
}

export interface EmbedBridgeHandle {
  readonly iframe: HTMLIFrameElement;
  /** 返回最近一次从控制台收到的运行时能力位只读副本；未收到前返回 null。 */
  getCapabilities(): EmbedCapabilities | null;
  setToken(accessToken: string, expiresAt?: number, tenantId?: string): void;
  setTheme(options: ThemeChangePayload): void;
  setSidebar(mode: EmbedSidebarMode): void;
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

/** 挂载控制台 iframe 并建立严格 (scheme, host, port) 起源校验的 9 消息桥接会话。 */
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
  const initSidebar = sanitizeSidebarMode(options.sidebar);
  const initTenant = sanitizeTenantId(options.tenantId);

  let initAuthHeaderName: string | undefined;
  if (options.authHeaderName !== undefined) {
    initAuthHeaderName = sanitizeAuthHeaderName(options.authHeaderName);
    if (!initAuthHeaderName) {
      throw new Error('ateng-job embed-sdk 的 authHeaderName 非法或命中高危保留头');
    }
  }
  let initAuthHeaderPrefix: string | undefined;
  if (options.authHeaderPrefix !== undefined) {
    initAuthHeaderPrefix = sanitizeAuthHeaderPrefix(options.authHeaderPrefix);
    if (initAuthHeaderPrefix === undefined) {
      throw new Error('ateng-job embed-sdk 的 authHeaderPrefix 非法（不可含控制字符且长度不超过 64）');
    }
  }
  let initTenantHeaderName: string | undefined;
  if (options.tenantHeaderName !== undefined) {
    initTenantHeaderName = sanitizeTenantHeaderName(options.tenantHeaderName);
    if (!initTenantHeaderName) {
      throw new Error('ateng-job embed-sdk 的 tenantHeaderName 非法或命中高危保留头');
    }
  }
  const effectiveAuthHeader = initAuthHeaderName ?? DEFAULT_AUTH_HEADER_NAME;
  const effectiveTenantHeader = initTenantHeaderName ?? DEFAULT_TENANT_HEADER_NAME;
  if (effectiveAuthHeader.toLowerCase() === effectiveTenantHeader.toLowerCase()) {
    throw new Error('ateng-job embed-sdk 的 authHeaderName 与 tenantHeaderName 不可同名冲突');
  }

  targetUrl.searchParams.set('embed', '1');
  if (authMode === 'cookie') targetUrl.searchParams.set('auth', 'cookie');
  if (initTheme) targetUrl.searchParams.set('theme', initTheme);
  if (initPrimary) targetUrl.searchParams.set('primaryColor', initPrimary);
  if (initDensity) targetUrl.searchParams.set('density', initDensity);
  if (initSidebar) targetUrl.searchParams.set('sidebar', initSidebar);
  const hostOrigin = normalizeTrustedOrigin(window.location.origin);
  if (hostOrigin) targetUrl.searchParams.set('parentOrigin', hostOrigin);
  if (initialPath) targetUrl.hash = `#${initialPath}`;

  const createdIframe = !options.iframe;
  const iframe = options.iframe ?? document.createElement('iframe');
  if (createdIframe) {
    if (!options.container) throw new Error('ateng-job embed-sdk 必须传入 container 或 iframe');
    iframe.style.cssText = 'width:100%;height:100%;border:0;display:block;';
    iframe.setAttribute('title', 'AtengJob 调度控制台');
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
  let lastCapabilities: EmbedCapabilities | null = null;

  const onMessage = async (event: MessageEvent) => {
    if (event.source !== iframe.contentWindow || !isOriginAllowed(event, [targetOrigin])) return;
    const msg = parseEmbedMessage(event.data);
    if (!msg) return;
    if (msg.type === 'READY') {
      const tok = await resolveToken('init').catch((err) => { options.onAuthRefreshError?.(err); return null; });
      post('INIT', {
        ...(tok ? { accessToken: tok.accessToken, ...(tok.expiresAt ? { expiresAt: tok.expiresAt } : {}) } : {}),
        ...(initAuthHeaderName ? { authHeaderName: initAuthHeaderName } : {}),
        ...(initAuthHeaderPrefix !== undefined ? { authHeaderPrefix: initAuthHeaderPrefix } : {}),
        ...(initTenantHeaderName ? { tenantHeaderName: initTenantHeaderName } : {}),
        ...(initTenant ? { tenantId: initTenant } : {}),
        ...(initTheme ? { theme: initTheme } : {}),
        ...(initPrimary ? { primaryColor: initPrimary } : {}),
        ...(initDensity ? { density: initDensity } : {}),
        ...(initSidebar ? { sidebar: initSidebar } : {}),
        ...(initialPath ? { initialPath } : {}),
      });
      options.onReady?.();
    } else if (msg.type === 'CAPABILITIES') {
      const next = sanitizeCapabilities(msg.payload);
      if (!next) return;
      if (
        lastCapabilities &&
        lastCapabilities.logSearch === next.logSearch &&
        lastCapabilities.celExpression === next.celExpression
      ) {
        return;
      }
      lastCapabilities = next;
      options.onCapabilities?.({ ...next });
    } else if (msg.type === 'AUTH_REFRESH_REQUEST') {
      const reqId = typeof msg.payload.requestId === 'string' ? msg.payload.requestId : undefined;
      try {
        const tok = await resolveToken('refresh');
        if (tok) post('AUTH_TOKEN', { accessToken: tok.accessToken, ...(tok.expiresAt ? { expiresAt: tok.expiresAt } : {}), ...(reqId ? { requestId: reqId } : {}) });
      } catch (err) { options.onAuthRefreshError?.(err); } // 失败时不发空 Token，控制台 5s 超时兜底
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
    getCapabilities() {
      return lastCapabilities ? { ...lastCapabilities } : null;
    },
    setToken(accessToken, expiresAt, tenantId) {
      const t = sanitizeToken(accessToken);
      const e = sanitizeExpiresAt(expiresAt);
      const tn = sanitizeTenantId(tenantId);
      if (t) post('AUTH_TOKEN', { accessToken: t, ...(e ? { expiresAt: e } : {}), ...(tn ? { tenantId: tn } : {}) });
    },
    setTheme(t) {
      const th = sanitizeTheme(t.theme);
      const p = sanitizePrimaryColor(t.primaryColor);
      const d = sanitizeDensity(t.density);
      const s = sanitizeSidebarMode(t.sidebar);
      post('THEME_CHANGE', { ...(th ? { theme: th } : {}), ...(p ? { primaryColor: p } : {}), ...(d ? { density: d } : {}), ...(s ? { sidebar: s } : {}) });
    },
    setSidebar(mode) {
      const safe = sanitizeSidebarMode(mode);
      if (safe) post('THEME_CHANGE', { sidebar: safe });
    },
    setTenant(tenantId) { const safe = sanitizeTenantId(tenantId); if (safe) post('TENANT_CHANGE', { tenantId: safe }); },
    navigate(path) { const safe = sanitizeRoutePath(path); if (safe) { syncQuery(safe); post('NAVIGATE', { path: safe }); } },
    destroy() {
      window.removeEventListener('message', onMessage);
      window.removeEventListener('popstate', onPopState);
      // 仅移除 SDK 自建 iframe，保留宿主显式传入 iframe 的 DOM 所有权
      if (createdIframe) {
        iframe.remove();
      }
    },
  };
}
