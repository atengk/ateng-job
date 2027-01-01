/**
 * 免登 iframe 桥接协议契约与载荷净化校验器（9 条收敛消息，命名空间 ateng-job，版本 1）。
 *
 * @author Ateng
 * @since 2026-12-28
 */

export const EMBED_NAMESPACE = 'ateng-job' as const;
export const EMBED_VERSION = 1 as const;
export const DEFAULT_AUTH_HEADER_NAME = 'Authorization' as const;
export const DEFAULT_AUTH_HEADER_PREFIX = 'Bearer ' as const;
export const DEFAULT_TENANT_HEADER_NAME = 'X-Tenant-Id' as const;

export type EmbedTheme = 'dark' | 'light';
export type EmbedDensity = 'default' | 'compact';
export type EmbedSidebarMode = 'expanded' | 'collapsed' | 'hidden';
export type EmbedAuthMode = 'token' | 'cookie';

export interface ReadyPayload {
  version: string;
  currentPath: string;
  authMode: EmbedAuthMode;
}

/**
 * 控制面运行时动态激活的可选扩展能力标志（1:1 映射后端 GET /bootstrap.capabilities）。
 */
export interface EmbedCapabilities {
  /** 当前运行时是否已装配支持跨执行全文检索的 SearchableJobLogStore 插件（ES / ClickHouse）。 */
  logSearch: boolean;
  /** 当前运行时是否已装配并激活 CEL 条件表达式沙箱引擎插件。 */
  celExpression: boolean;
}

export type CapabilitiesPayload = EmbedCapabilities;

export interface AuthRefreshRequestPayload {
  reason: 'expiring' | 'unauthorized' | 'manual';
  requestId?: string;
}

export interface RouteChangePayload {
  path: string;
  search?: string;
}

export interface InitPayload {
  accessToken?: string;
  expiresAt?: number;
  tenantId?: string;
  /** 可选自定义认证 HTTP 请求头名（默认 'Authorization'，例如适配 Sa-Token 的 'satoken-admin'）。 */
  authHeaderName?: string;
  /** 可选自定义认证头值前缀（默认 'Bearer '；传空字符串 '' 时发送裸令牌值）。 */
  authHeaderPrefix?: string;
  /** 可选自定义租户覆盖 HTTP 请求头名（默认 'X-Tenant-Id'，例如 'X-Ateng-Job-Tenant'）。 */
  tenantHeaderName?: string;
  theme?: EmbedTheme;
  primaryColor?: string;
  density?: EmbedDensity;
  sidebar?: EmbedSidebarMode;
  initialPath?: string;
}

export interface AuthTokenPayload {
  accessToken: string;
  expiresAt?: number;
  /** 可选随令牌切换同步更新租户域，消除切账号时新 Token 配旧租户头的瞬态 403。 */
  tenantId?: string;
  requestId?: string;
}

export interface ThemeChangePayload {
  theme?: EmbedTheme;
  primaryColor?: string;
  density?: EmbedDensity;
  sidebar?: EmbedSidebarMode;
}

export interface TenantChangePayload {
  tenantId: string;
}

export interface NavigatePayload {
  path: string;
}

export interface EmbedPayloadMap {
  READY: ReadyPayload;
  CAPABILITIES: CapabilitiesPayload;
  AUTH_REFRESH_REQUEST: AuthRefreshRequestPayload;
  ROUTE_CHANGE: RouteChangePayload;
  INIT: InitPayload;
  AUTH_TOKEN: AuthTokenPayload;
  THEME_CHANGE: ThemeChangePayload;
  TENANT_CHANGE: TenantChangePayload;
  NAVIGATE: NavigatePayload;
}

export type EmbedMessageType = keyof EmbedPayloadMap;

export type EmbedMessage<T extends EmbedMessageType = EmbedMessageType> = {
  [K in T]: {
    namespace: typeof EMBED_NAMESPACE;
    version: typeof EMBED_VERSION;
    type: K;
    payload: EmbedPayloadMap[K];
  };
}[T];

const MESSAGE_TYPES = new Set<string>([
  'READY',
  'CAPABILITIES',
  'AUTH_REFRESH_REQUEST',
  'ROUTE_CHANGE',
  'INIT',
  'AUTH_TOKEN',
  'THEME_CHANGE',
  'TENANT_CHANGE',
  'NAVIGATE',
]);

const ALLOWED_ROUTE_PATHS = new Set<string>([
  '/overview',
  '/definitions',
  '/workflows',
  '/calendars',
  '/executions',
  '/log-search',
  '/nodes',
]);
const CONTROL_CHAR_PATTERN = /[\u0000-\u001f\u007f]/;
const HTTP_HEADER_TOKEN_PATTERN = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/;
const MAX_HEADER_NAME_LENGTH = 64;
const MAX_HEADER_PREFIX_LENGTH = 64;
const FORBIDDEN_CUSTOM_HEADER_NAMES = new Set<string>([
  'host',
  'cookie',
  'origin',
  'referer',
  'content-type',
  'content-length',
  'accept',
  'last-event-id',
  'connection',
  'transfer-encoding',
  'x-ateng-job-proxy-secret',
]);
const FORBIDDEN_CUSTOM_HEADER_PREFIXES = ['proxy-', 'sec-', 'x-forwarded-'] as const;
const HEX_COLOR_PATTERN = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/;
const FUNC_COLOR_PATTERN = /^(?:rgb|rgba|hsl|hsla|oklch)\(\s*[0-9.%\s,/-]+\s*\)$/i;

export function createEmbedMessage<T extends EmbedMessageType>(
  type: T,
  payload: EmbedPayloadMap[T],
): EmbedMessage<T> {
  return {
    namespace: EMBED_NAMESPACE,
    version: EMBED_VERSION,
    type,
    payload,
  };
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * 校验并解析跨窗口 postMessage 封套，拒收任何错命名空间、错版本、未知类型或非对象载荷。
 */
export function parseEmbedMessage(data: unknown): EmbedMessage | null {
  if (!isPlainObject(data)) {
    return null;
  }
  if (data.namespace !== EMBED_NAMESPACE || data.version !== EMBED_VERSION) {
    return null;
  }
  if (typeof data.type !== 'string' || !MESSAGE_TYPES.has(data.type)) {
    return null;
  }
  if (!isPlainObject(data.payload)) {
    return null;
  }
  return {
    namespace: EMBED_NAMESPACE,
    version: EMBED_VERSION,
    type: data.type as EmbedMessageType,
    payload: data.payload,
  } as EmbedMessage;
}

export function sanitizeTheme(value: unknown): EmbedTheme | undefined {
  return value === 'dark' || value === 'light' ? value : undefined;
}

export function sanitizeDensity(value: unknown): EmbedDensity | undefined {
  return value === 'default' || value === 'compact' ? value : undefined;
}

export function sanitizeSidebarMode(value: unknown): EmbedSidebarMode | undefined {
  return value === 'expanded' || value === 'collapsed' || value === 'hidden' ? value : undefined;
}

/**
 * 严格净化 CSS 主色值，仅允许安全 Hex 或纯数字参数的 rgb()/hsl()/oklch() 函数。
 */
export function sanitizePrimaryColor(value: unknown): string | undefined {
  if (typeof value !== 'string' || CONTROL_CHAR_PATTERN.test(value)) {
    return undefined;
  }
  const trimmed = value.trim();
  if (trimmed.length === 0 || trimmed.length > 64) {
    return undefined;
  }
  if (HEX_COLOR_PATTERN.test(trimmed) || FUNC_COLOR_PATTERN.test(trimmed)) {
    return trimmed;
  }
  return undefined;
}

/**
 * 严格净化控制台内部路由深链，仅放行已知主视图及其单层查询参数。
 */
export function sanitizeRoutePath(value: unknown): string | undefined {
  if (typeof value !== 'string' || CONTROL_CHAR_PATTERN.test(value)) {
    return undefined;
  }
  const trimmed = value.trim();
  if (
    trimmed.length === 0 ||
    !trimmed.startsWith('/') ||
    trimmed.startsWith('//') ||
    trimmed.includes('\\') ||
    trimmed.includes('#')
  ) {
    return undefined;
  }
  const qIndex = trimmed.indexOf('?');
  const pathOnly = qIndex >= 0 ? trimmed.slice(0, qIndex) : trimmed;
  const search = qIndex >= 0 ? trimmed.slice(qIndex) : '';
  if (!ALLOWED_ROUTE_PATHS.has(pathOnly)) {
    return undefined;
  }
  return `${pathOnly}${search}`;
}

export function sanitizeTenantId(value: unknown): string | undefined {
  if (typeof value !== 'string' || CONTROL_CHAR_PATTERN.test(value)) {
    return undefined;
  }
  const trimmed = value.trim();
  if (trimmed.length === 0 || trimmed.length > 64) {
    return undefined;
  }
  return trimmed;
}

export function sanitizeExpiresAt(value: unknown): number | undefined {
  if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) {
    return undefined;
  }
  return Math.floor(value);
}

export function sanitizeToken(value: unknown): string | undefined {
  if (typeof value !== 'string' || CONTROL_CHAR_PATTERN.test(value)) {
    return undefined;
  }
  const trimmed = value.trim();
  if (trimmed.length === 0) {
    return undefined;
  }
  return trimmed;
}

/**
 * 校验并净化自定义认证 HTTP 请求头名（RFC 9110 Token 字符白名单，拦截 Fetch 禁止头与代理可信头）。
 */
export function sanitizeAuthHeaderName(value: unknown): string | undefined {
  if (typeof value !== 'string' || CONTROL_CHAR_PATTERN.test(value)) {
    return undefined;
  }
  const trimmed = value.trim();
  if (
    trimmed.length === 0 ||
    trimmed.length > MAX_HEADER_NAME_LENGTH ||
    !HTTP_HEADER_TOKEN_PATTERN.test(trimmed)
  ) {
    return undefined;
  }
  const lower = trimmed.toLowerCase();
  if (FORBIDDEN_CUSTOM_HEADER_NAMES.has(lower)) {
    return undefined;
  }
  for (const prefix of FORBIDDEN_CUSTOM_HEADER_PREFIXES) {
    if (lower.startsWith(prefix)) {
      return undefined;
    }
  }
  return trimmed;
}

/**
 * 校验并净化自定义租户覆盖 HTTP 请求头名（在认证头规则基础上额外禁止占用 Authorization）。
 */
export function sanitizeTenantHeaderName(value: unknown): string | undefined {
  const safe = sanitizeAuthHeaderName(value);
  if (!safe || safe.toLowerCase() === 'authorization') {
    return undefined;
  }
  return safe;
}

/**
 * 校验自定义认证头值前缀：允许空字符串 ''（裸令牌）并显式保留非空前缀尾随空格（如 'Bearer ' / 'Token '），
 * 仅放行 Fetch Headers 合法的 ISO-8859-1 可打印 ByteString 字符且限长 64。
 */
export function sanitizeAuthHeaderPrefix(value: unknown): string | undefined {
  if (typeof value !== 'string' || value.length > MAX_HEADER_PREFIX_LENGTH) {
    return undefined;
  }
  // 拒绝控制字符及 > 0xFF 的非 ISO-8859-1 字符，防止运行期 Headers.set 抛 ByteString TypeError
  if (!/^[\u0020-\u007e\u00a0-\u00ff]*$/.test(value)) {
    return undefined;
  }
  return value;
}

/**
 * 严格净化控制台透出的能力位载荷：要求至少包含一个布尔能力标志，且已知字段若存在必须为严格 boolean。
 */
export function sanitizeCapabilities(value: unknown): EmbedCapabilities | undefined {
  if (!isPlainObject(value)) {
    return undefined;
  }
  const hasLogSearch = value.logSearch !== undefined;
  const hasCelExpression = value.celExpression !== undefined;
  if (!hasLogSearch && !hasCelExpression) {
    return undefined;
  }
  if (hasLogSearch && typeof value.logSearch !== 'boolean') {
    return undefined;
  }
  if (hasCelExpression && typeof value.celExpression !== 'boolean') {
    return undefined;
  }
  return {
    logSearch: hasLogSearch ? (value.logSearch as boolean) : false,
    celExpression: hasCelExpression ? (value.celExpression as boolean) : false,
  };
}
