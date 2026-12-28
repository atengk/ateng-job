/**
 * 安全起源校验工具单元测试（覆盖默认端口归一化、Origin.from 特性检测与 opaque "null" 拦截）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { afterEach, describe, expect, it } from 'vitest';
import {
  extractOriginFromUrl,
  isOriginAllowed,
  normalizeTrustedOrigin,
  parseAllowedOriginsMeta,
} from './origin';

const originalOriginGlobal = (globalThis as Record<string, unknown>).Origin;

afterEach(() => {
  if (originalOriginGlobal === undefined) {
    delete (globalThis as Record<string, unknown>).Origin;
  } else {
    Object.defineProperty(globalThis, 'Origin', {
      value: originalOriginGlobal,
      configurable: true,
      writable: true,
    });
  }
});

describe('embed/origin 安全起源校验', () => {
  it('normalizeTrustedOrigin 归一化默认端口并拒绝通配符、null、非 HTTP(S) 与携带路径或凭据的值', () => {
    expect(normalizeTrustedOrigin('https://portal.example.com:443')).toBe('https://portal.example.com');
    expect(normalizeTrustedOrigin('http://portal.example.com:80/')).toBe('http://portal.example.com');
    expect(normalizeTrustedOrigin('http://127.0.0.1:18089')).toBe('http://127.0.0.1:18089');

    expect(normalizeTrustedOrigin('')).toBeNull();
    expect(normalizeTrustedOrigin('*')).toBeNull();
    expect(normalizeTrustedOrigin('null')).toBeNull();
    expect(normalizeTrustedOrigin("'null'")).toBeNull();
    expect(normalizeTrustedOrigin('https://portal.example.com/sub')).toBeNull();
    expect(normalizeTrustedOrigin('https://portal.example.com?a=1')).toBeNull();
    expect(normalizeTrustedOrigin('https://portal.example.com#h')).toBeNull();
    expect(normalizeTrustedOrigin('https://user:pass@portal.example.com')).toBeNull();
    expect(normalizeTrustedOrigin('javascript:alert(1)')).toBeNull();
    expect(normalizeTrustedOrigin('data:text/html,hi')).toBeNull();
    expect(normalizeTrustedOrigin('https://portal.example.com\n')).toBeNull();
    expect(normalizeTrustedOrigin('https://portal.example.com\r\n')).toBeNull();
  });

  it('extractOriginFromUrl 仅从合法 HTTP(S) URL 提取精确起源并拒收不透明协议', () => {
    expect(extractOriginFromUrl('https://jobs.example.com:443/biz-app/ateng-job/?embed=1')).toBe(
      'https://jobs.example.com',
    );
    expect(extractOriginFromUrl('/ateng-job/?embed=1', 'http://127.0.0.1:18088/host')).toBe(
      'http://127.0.0.1:18088',
    );
    expect(extractOriginFromUrl('data:text/html,<h1>x</h1>')).toBeNull();
    expect(extractOriginFromUrl('blob:https://jobs.example.com/123')).toBeNull();
    expect(extractOriginFromUrl('javascript:void(0)')).toBeNull();
    expect(extractOriginFromUrl('null')).toBeNull();
  });

  it('isOriginAllowed 在无 Origin API 环境严格按 (scheme, host, port) 匹配并阻断前缀欺骗与 null', () => {
    delete (globalThis as Record<string, unknown>).Origin;
    const allowlist = ['https://portal.example.com:443', 'http://127.0.0.1:18089', '*', 'null'];

    expect(isOriginAllowed('https://portal.example.com', allowlist)).toBe(true);
    expect(isOriginAllowed(new MessageEvent('message', { origin: 'http://127.0.0.1:18089' }), allowlist)).toBe(true);

    // 前缀、子域、协议降级、端口不同、"null" 与畸形值一律拒绝
    expect(isOriginAllowed('https://portal.example.com.evil.test', allowlist)).toBe(false);
    expect(isOriginAllowed('https://sub.portal.example.com', allowlist)).toBe(false);
    expect(isOriginAllowed('http://portal.example.com', allowlist)).toBe(false);
    expect(isOriginAllowed('http://127.0.0.1:18090', allowlist)).toBe(false);
    expect(isOriginAllowed(new MessageEvent('message', { origin: 'null' }), allowlist)).toBe(false);
    expect(isOriginAllowed('null', allowlist)).toBe(false);
    expect(isOriginAllowed('*', allowlist)).toBe(false);
    expect(isOriginAllowed('https://any.evil.example', allowlist)).toBe(false);
  });

  it('isOriginAllowed 优先使用全局 Origin.from 识别真实 opaque 并兼容合成 MessageEvent 回退', () => {
    class MockOrigin {
      readonly serialized: string;
      readonly opaque: boolean;

      constructor(serialized: string, opaque: boolean) {
        this.serialized = serialized;
        this.opaque = opaque;
      }

      isSameOrigin(other: MockOrigin): boolean {
        return !this.opaque && !other.opaque && this.serialized === other.serialized;
      }

      static from(candidate: unknown): MockOrigin {
        if (candidate instanceof MessageEvent) {
          if (candidate.data === '__opaque_native__') {
            return new MockOrigin('null', true);
          }
          // 模拟真实浏览器对合成 MessageEvent 抛 TypeError，验证回退到 candidate.origin
          throw new TypeError('Synthetic MessageEvent lacks internal origin');
        }
        if (typeof candidate === 'string') {
          if (candidate === 'null' || candidate === '*') {
            throw new TypeError('Invalid origin string');
          }
          const url = new URL(candidate);
          if (url.origin === 'null') {
            return new MockOrigin('null', true);
          }
          return new MockOrigin(url.origin, false);
        }
        throw new TypeError('Unsupported candidate');
      }
    }

    Object.defineProperty(globalThis, 'Origin', {
      value: MockOrigin,
      configurable: true,
      writable: true,
    });

    const allowlist = ['https://portal.example.com'];
    expect(
      isOriginAllowed(new MessageEvent('message', { origin: 'https://portal.example.com' }), allowlist),
    ).toBe(true);
    expect(
      isOriginAllowed(new MessageEvent('message', { origin: 'null', data: '__opaque_native__' }), allowlist),
    ).toBe(false);
    expect(
      isOriginAllowed(new MessageEvent('message', { origin: 'null' }), allowlist),
    ).toBe(false);
    expect(
      isOriginAllowed(new MessageEvent('message', { origin: 'https://portal.example.com.attacker' }), allowlist),
    ).toBe(false);
  });

  it('parseAllowedOriginsMeta 将 self 展开为当前起源并剔除 none、*、null 与重复项', () => {
    expect(
      parseAllowedOriginsMeta("'self' https://portal.example.com:443 'self' 'none' * null", 'http://127.0.0.1:18088'),
    ).toEqual(['http://127.0.0.1:18088', 'https://portal.example.com']);
    expect(parseAllowedOriginsMeta("'none'", 'http://127.0.0.1:18088')).toEqual([]);
    expect(parseAllowedOriginsMeta('', 'http://127.0.0.1:18088')).toEqual([]);
  });
});
