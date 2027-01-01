/**
 * 嵌入桥接 8 消息协议与载荷净化器单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it } from 'vitest';
import {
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
} from './protocol';

describe('embed/protocol 9 消息封套与净化校验', () => {
  it('完整解析全部 9 条合法消息并拒绝畸形封套', () => {
    const validMessages = [
      createEmbedMessage('READY', { version: '0.1.0', currentPath: '/definitions', authMode: 'token' }),
      createEmbedMessage('CAPABILITIES', { logSearch: true, celExpression: false }),
      createEmbedMessage('AUTH_REFRESH_REQUEST', { reason: 'unauthorized', requestId: 'req-1' }),
      createEmbedMessage('ROUTE_CHANGE', { path: '/executions', search: '?status=FAILED' }),
      createEmbedMessage('INIT', {
        accessToken: 'tok-123',
        expiresAt: 1800000000000,
        tenantId: 'tenant-alpha',
        theme: 'light',
        primaryColor: '#e11d48',
        density: 'compact',
        sidebar: 'hidden',
        initialPath: '/overview',
      }),
      createEmbedMessage('AUTH_TOKEN', { accessToken: 'tok-456', expiresAt: 1800000005000, tenantId: 'tenant-beta', requestId: 'req-1' }),
      createEmbedMessage('THEME_CHANGE', { theme: 'dark', primaryColor: '#10b981', density: 'default', sidebar: 'collapsed' }),
      createEmbedMessage('TENANT_CHANGE', { tenantId: 'tenant-beta' }),
      createEmbedMessage('NAVIGATE', { path: '/nodes' }),
    ];

    for (const msg of validMessages) {
      expect(msg.namespace).toBe(EMBED_NAMESPACE);
      expect(msg.version).toBe(EMBED_VERSION);
      expect(parseEmbedMessage(msg)).toEqual(msg);
    }

    expect(parseEmbedMessage(null)).toBeNull();
    expect(parseEmbedMessage('READY')).toBeNull();
    expect(parseEmbedMessage([])).toBeNull();
    expect(parseEmbedMessage({ namespace: 'other', version: 1, type: 'READY', payload: {} })).toBeNull();
    expect(parseEmbedMessage({ namespace: EMBED_NAMESPACE, version: 2, type: 'READY', payload: {} })).toBeNull();
    expect(parseEmbedMessage({ namespace: EMBED_NAMESPACE, version: 1, type: 'UNKNOWN', payload: {} })).toBeNull();
    expect(parseEmbedMessage({ namespace: EMBED_NAMESPACE, version: 1, type: 'INIT', payload: [] })).toBeNull();
    expect(parseEmbedMessage({ namespace: EMBED_NAMESPACE, version: 1, type: 'INIT', payload: 'str' })).toBeNull();
  });

  it('严格净化主题、密度、主色 CSS 注入、子路由深链、租户 ID 与过期时间戳', () => {
    expect(sanitizeTheme('dark')).toBe('dark');
    expect(sanitizeTheme('light')).toBe('light');
    expect(sanitizeTheme('blue')).toBeUndefined();

    expect(sanitizeDensity('default')).toBe('default');
    expect(sanitizeDensity('compact')).toBe('compact');
    expect(sanitizeDensity('tiny')).toBeUndefined();

    expect(sanitizeSidebarMode('expanded')).toBe('expanded');
    expect(sanitizeSidebarMode('collapsed')).toBe('collapsed');
    expect(sanitizeSidebarMode('hidden')).toBe('hidden');
    expect(sanitizeSidebarMode('drawer')).toBeUndefined();

    expect(sanitizePrimaryColor('#e11d48')).toBe('#e11d48');
    expect(sanitizePrimaryColor('#09f')).toBe('#09f');
    expect(sanitizePrimaryColor('rgb(16, 185, 129)')).toBe('rgb(16, 185, 129)');
    expect(sanitizePrimaryColor('hsl(160 84% 39%)')).toBe('hsl(160 84% 39%)');
    expect(sanitizePrimaryColor('oklch(0.69 0.17 162)')).toBe('oklch(0.69 0.17 162)');
    expect(sanitizePrimaryColor('red; background:url(javascript:alert(1))')).toBeUndefined();
    expect(sanitizePrimaryColor('expression(alert(1))')).toBeUndefined();
    expect(sanitizePrimaryColor('#12345')).toBeUndefined();

    expect(sanitizeRoutePath('/overview')).toBe('/overview');
    expect(sanitizeRoutePath('/definitions')).toBe('/definitions');
    expect(sanitizeRoutePath('/workflows?tab=runs')).toBe('/workflows?tab=runs');
    expect(sanitizeRoutePath('/calendars')).toBe('/calendars');
    expect(sanitizeRoutePath('/executions?status=RUNNING')).toBe('/executions?status=RUNNING');
    expect(sanitizeRoutePath('/log-search?keyword=timeout')).toBe('/log-search?keyword=timeout');
    expect(sanitizeRoutePath('/nodes')).toBe('/nodes');
    expect(sanitizeRoutePath('/overview/sub')).toBeUndefined();
    expect(sanitizeRoutePath('//evil.example/overview')).toBeUndefined();
    expect(sanitizeRoutePath('https://evil.example/overview')).toBeUndefined();
    expect(sanitizeRoutePath('/admin-secret')).toBeUndefined();
    expect(sanitizeRoutePath('/nodes\\evil')).toBeUndefined();

    expect(sanitizeTenantId('tenant-alpha')).toBe('tenant-alpha');
    expect(sanitizeTenantId('  ')).toBeUndefined();
    expect(sanitizeTenantId('a'.repeat(65))).toBeUndefined();
    expect(sanitizeTenantId('bad\ntenant')).toBeUndefined();

    expect(sanitizeExpiresAt(1800000000000)).toBe(1800000000000);
    expect(sanitizeExpiresAt(0)).toBeUndefined();
    expect(sanitizeExpiresAt(-10)).toBeUndefined();
    expect(sanitizeExpiresAt(Number.NaN)).toBeUndefined();
    expect(sanitizeExpiresAt('1800000000000')).toBeUndefined();

    expect(sanitizeCapabilities({ logSearch: true, celExpression: false })).toEqual({
      logSearch: true,
      celExpression: false,
    });
    expect(sanitizeCapabilities({ logSearch: true })).toEqual({
      logSearch: true,
      celExpression: false,
    });
    expect(sanitizeCapabilities({ celExpression: true })).toEqual({
      logSearch: false,
      celExpression: true,
    });
    expect(sanitizeCapabilities({})).toBeUndefined();
    expect(sanitizeCapabilities({ logSearch: 'yes' })).toBeUndefined();
    expect(sanitizeCapabilities({ logSearch: true, celExpression: 1 })).toBeUndefined();
    expect(sanitizeCapabilities(null)).toBeUndefined();
  });

  it('严格校验自定义认证头名、前缀与租户头名并拦截高危保留头与控制字符', () => {
    expect(sanitizeAuthHeaderName('Authorization')).toBe('Authorization');
    expect(sanitizeAuthHeaderName('satoken-admin')).toBe('satoken-admin');
    expect(sanitizeAuthHeaderName(' X-Auth-Token ')).toBe('X-Auth-Token');
    expect(sanitizeAuthHeaderName('a'.repeat(65))).toBeUndefined();
    expect(sanitizeAuthHeaderName('bad header')).toBeUndefined();
    expect(sanitizeAuthHeaderName('bad\r\nheader')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Host')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Cookie')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Origin')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Referer')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Content-Type')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Accept')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Last-Event-ID')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Proxy-Authorization')).toBeUndefined();
    expect(sanitizeAuthHeaderName('Sec-Fetch-Mode')).toBeUndefined();
    expect(sanitizeAuthHeaderName('X-Forwarded-User')).toBeUndefined();
    expect(sanitizeAuthHeaderName('X-Ateng-Job-Proxy-Secret')).toBeUndefined();

    expect(sanitizeTenantHeaderName('X-Ateng-Job-Tenant')).toBe('X-Ateng-Job-Tenant');
    expect(sanitizeTenantHeaderName('Authorization')).toBeUndefined();
    expect(sanitizeTenantHeaderName('X-Forwarded-Tenant')).toBeUndefined();

    // authHeaderPrefix 允许空字符串且显式保留尾随空格，拒绝控制字符与非 ISO-8859-1 字符
    expect(sanitizeAuthHeaderPrefix('')).toBe('');
    expect(sanitizeAuthHeaderPrefix('Bearer ')).toBe('Bearer ');
    expect(sanitizeAuthHeaderPrefix('Token ')).toBe('Token ');
    expect(sanitizeAuthHeaderPrefix('Bad\nPrefix')).toBeUndefined();
    expect(sanitizeAuthHeaderPrefix('令牌 ')).toBeUndefined();
    expect(sanitizeAuthHeaderPrefix('p'.repeat(65))).toBeUndefined();
  });
});
