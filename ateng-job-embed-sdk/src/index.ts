/**
 * @atengk/job-embed 对外统一导出入口：包含宿主挂载控制器、9 消息协议契约与安全起源校验工具。
 *
 * @author Ateng
 * @since 2026-12-28
 */
export {
  PROTOCOL_NAMESPACE,
  PROTOCOL_VERSION,
  mount,
  type AccessTokenResult,
  type EmbedBridgeHandle,
  type EmbedMountOptions,
  type TokenProvider,
} from './sdk';
export {
  DEFAULT_AUTH_HEADER_NAME,
  DEFAULT_AUTH_HEADER_PREFIX,
  DEFAULT_TENANT_HEADER_NAME,
  EMBED_NAMESPACE,
  EMBED_VERSION,
  createEmbedMessage,
  parseEmbedMessage,
  sanitizeAuthHeaderName,
  sanitizeAuthHeaderPrefix,
  sanitizeCapabilities,
  sanitizeDensity,
  sanitizeExpiresAt,
  sanitizePrimaryColor,
  sanitizeRoutePath,
  sanitizeSidebarMode,
  sanitizeTenantHeaderName,
  sanitizeTenantId,
  sanitizeTheme,
  sanitizeToken,
  type AuthRefreshRequestPayload,
  type AuthTokenPayload,
  type CapabilitiesPayload,
  type EmbedAuthMode,
  type EmbedCapabilities,
  type EmbedDensity,
  type EmbedMessage,
  type EmbedMessageType,
  type EmbedPayloadMap,
  type EmbedSidebarMode,
  type EmbedTheme,
  type InitPayload,
  type NavigatePayload,
  type ReadyPayload,
  type RouteChangePayload,
  type TenantChangePayload,
  type ThemeChangePayload,
} from './protocol';
export {
  extractOriginFromUrl,
  isOriginAllowed,
  normalizeTrustedOrigin,
  parseAllowedOriginsMeta,
} from './origin';
