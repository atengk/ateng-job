/**
 * resolveBootstrapUrl 路径推导单元测试（覆盖非根 context-path 与自定义 basePath）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it } from 'vitest';
import { resolveApiUrl, resolveBootstrapUrl, setRuntimeApiPrefix } from './client';

describe('resolveBootstrapUrl & 同源安全校验', () => {
  it('正确适配根路径、自定义 basePath、index.html 与非根 context-path', () => {
    expect(resolveBootstrapUrl('/')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/ateng-job/')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/ateng-job/index.html')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/biz-app/ops-job/')).toBe('/biz-app/ops-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/biz-app/ops-job/index.html')).toBe('/biz-app/ops-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/gw/biz-app/ateng-job')).toBe('/gw/biz-app/ateng-job/api/v1/bootstrap');
  });

  it('拒绝外部绝对 URL、协议相对路径与篡改的 apiPrefix，防止鉴权头泄漏', () => {
    setRuntimeApiPrefix('//evil.example.com/api');
    expect(resolveApiUrl('/definitions')).toContain('/ateng-job/api/v1/definitions');

    setRuntimeApiPrefix('/biz-app/ops-job/api/v1');
    expect(resolveApiUrl('/definitions')).toBe('/biz-app/ops-job/api/v1/definitions');
    expect(() => resolveApiUrl('HTTPS://evil.example.com/steal')).toThrow();
    expect(() => resolveApiUrl('//evil.example.com/steal')).toThrow();
    expect(() => resolveApiUrl('\\\\evil.example.com\\steal')).toThrow();
    setRuntimeApiPrefix(null);
  });
});
