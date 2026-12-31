/**
 * ConsoleContext 嵌入态 CAPABILITIES 推送契约单测（Issue #156）：
 * 验证 token 模式（INIT → /bootstrap → CAPABILITIES）与 cookie 模式（/bootstrap 先完成 → INIT 锁定起源后补发 CAPABILITIES），
 * 并确保仅定向投递至已锁定的宿主起源且同值去重。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, render, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import { JOB_PERMISSIONS } from '../api/types';
import { EMBED_NAMESPACE, EMBED_VERSION } from '../embed/protocol';
import { ConsoleProvider } from './ConsoleContext';

const HOST_ORIGIN = 'https://portal.example.com';

describe('ConsoleContext 嵌入态 CAPABILITIES 透传', () => {
  const originalParentDescriptor = Object.getOwnPropertyDescriptor(window, 'parent');
  let parentPostMessage: ReturnType<typeof vi.fn>;
  let fakeParent: Window;

  beforeEach(() => {
    parentPostMessage = vi.fn();
    fakeParent = { postMessage: parentPostMessage } as unknown as Window;
    Object.defineProperty(window, 'parent', {
      configurable: true,
      value: fakeParent,
    });
    document.head.innerHTML = `<meta name="ateng-job-allowed-origins" content="${HOST_ORIGIN}" />`;
  });

  afterEach(() => {
    if (originalParentDescriptor) {
      Object.defineProperty(window, 'parent', originalParentDescriptor);
    }
    document.head.innerHTML = '';
    window.history.replaceState(null, '', '/');
    vi.restoreAllMocks();
  });

  function mockBootstrap(capabilities: { logSearch: boolean; celExpression: boolean }) {
    return vi.spyOn(adminApi, 'fetchBootstrap').mockResolvedValue({
      apiPrefix: '/ateng-job/api/v1',
      principal: {
        id: 'ops-1',
        displayName: '运维人员',
        permissions: Object.values(JOB_PERMISSIONS),
      },
      roles: { console: true, scheduler: true, worker: true },
      tenantScope: { current: 'default', multiTenantEnabled: false, globalSupported: false },
      capabilities,
    });
  }

  function sendHostInit() {
    act(() => {
      window.dispatchEvent(
        new MessageEvent('message', {
          origin: HOST_ORIGIN,
          source: fakeParent,
          data: {
            namespace: EMBED_NAMESPACE,
            version: EMBED_VERSION,
            type: 'INIT',
            payload: {
              accessToken: 'YOUR_TEST_TOKEN',
              sidebar: 'hidden',
            },
          },
        }),
      );
    });
  }

  it('token 模式在 INIT 鉴权并完成 /bootstrap 后定向向宿主推送 CAPABILITIES（且不早于鉴权发送）', async () => {
    window.history.replaceState(null, '', `/?embed=1&parentOrigin=${encodeURIComponent(HOST_ORIGIN)}#/overview`);
    const bootstrapSpy = mockBootstrap({ logSearch: true, celExpression: false });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <div>child</div>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // READY 已发出，但尚未收到 INIT 前不调用 /bootstrap 也不发送 CAPABILITIES
    expect(bootstrapSpy).not.toHaveBeenCalled();
    expect(parentPostMessage).toHaveBeenCalledWith(
      expect.objectContaining({ type: 'READY' }),
      HOST_ORIGIN,
    );
    expect(
      parentPostMessage.mock.calls.some((call) => (call[0] as { type?: string })?.type === 'CAPABILITIES'),
    ).toBe(false);

    sendHostInit();

    await waitFor(() => {
      expect(parentPostMessage).toHaveBeenCalledWith(
        {
          namespace: EMBED_NAMESPACE,
          version: EMBED_VERSION,
          type: 'CAPABILITIES',
          payload: { logSearch: true, celExpression: false },
        },
        HOST_ORIGIN,
      );
    });

    // 宿主重新下发 INIT 握手时应重新同步 CAPABILITIES
    const beforeReInitCount = parentPostMessage.mock.calls.filter(
      (call) => (call[0] as { type?: string })?.type === 'CAPABILITIES',
    ).length;
    expect(beforeReInitCount).toBe(1);
    sendHostInit();
    await waitFor(() => {
      const afterReInitCount = parentPostMessage.mock.calls.filter(
        (call) => (call[0] as { type?: string })?.type === 'CAPABILITIES',
      ).length;
      expect(afterReInitCount).toBe(2);
    });
  });

  it('cookie 模式在 /bootstrap 早于 INIT 返回时，收到 INIT 锁定起源后仍会补发 CAPABILITIES', async () => {
    window.history.replaceState(
      null,
      '',
      `/?embed=1&auth=cookie&parentOrigin=${encodeURIComponent(HOST_ORIGIN)}#/overview`,
    );
    const bootstrapSpy = mockBootstrap({ logSearch: false, celExpression: true });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <ConsoleProvider>
          <div>child</div>
        </ConsoleProvider>
      </QueryClientProvider>,
    );

    // cookie 模式首屏先拉完 /bootstrap，但在 INIT 锁定宿主起源前不会外发 CAPABILITIES
    await waitFor(() => expect(bootstrapSpy).toHaveBeenCalledTimes(1));
    expect(
      parentPostMessage.mock.calls.some((call) => (call[0] as { type?: string })?.type === 'CAPABILITIES'),
    ).toBe(false);

    // 宿主发来 INIT 后必须定向补发 CAPABILITIES
    sendHostInit();

    await waitFor(() => {
      expect(parentPostMessage).toHaveBeenCalledWith(
        {
          namespace: EMBED_NAMESPACE,
          version: EMBED_VERSION,
          type: 'CAPABILITIES',
          payload: { logSearch: false, celExpression: true },
        },
        HOST_ORIGIN,
      );
    });
  });
});
