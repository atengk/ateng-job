/**
 * @atengk/job-embed 公共入口导出契约测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it } from 'vitest';
import * as embedSdk from './index';

describe('@atengk/job-embed 公共入口契约', () => {
  it('稳定导出 mount、协议常量与核心安全校验工具', () => {
    expect(typeof embedSdk.mount).toBe('function');
    expect(embedSdk.PROTOCOL_NAMESPACE).toBe('ateng-job');
    expect(embedSdk.PROTOCOL_VERSION).toBe(1);
    expect(embedSdk.EMBED_NAMESPACE).toBe('ateng-job');
    expect(embedSdk.EMBED_VERSION).toBe(1);
    expect(typeof embedSdk.createEmbedMessage).toBe('function');
    expect(typeof embedSdk.parseEmbedMessage).toBe('function');
    expect(typeof embedSdk.normalizeTrustedOrigin).toBe('function');
    expect(typeof embedSdk.isOriginAllowed).toBe('function');
    expect(typeof embedSdk.sanitizeSidebarMode).toBe('function');
    expect(typeof embedSdk.sanitizeCapabilities).toBe('function');
  });
});
