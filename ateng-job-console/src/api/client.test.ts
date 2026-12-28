/**
 * resolveBootstrapUrl 路径推导单元测试（覆盖非根 context-path 与自定义 basePath）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it } from 'vitest';
import { resolveBootstrapUrl } from './client';

describe('resolveBootstrapUrl', () => {
  it('正确适配根路径、自定义 basePath、index.html 与非根 context-path', () => {
    expect(resolveBootstrapUrl('/')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/ateng-job/')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/ateng-job/index.html')).toBe('/ateng-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/biz-app/ops-job/')).toBe('/biz-app/ops-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/biz-app/ops-job/index.html')).toBe('/biz-app/ops-job/api/v1/bootstrap');
    expect(resolveBootstrapUrl('/gw/biz-app/ateng-job')).toBe('/gw/biz-app/ateng-job/api/v1/bootstrap');
  });
});
