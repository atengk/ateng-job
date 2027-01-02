/**
 * 接缝 3 全链路安全 E2E：模拟三方跨源宿主（18089）与恶意错源宿主（18090），实测验收
 * CSP frame-ancestors、错源与沙箱 "null" 起源拦截、首屏挂起防 401 与 5s 诊断、
 * Token 零落盘、AUTH_REFRESH_REQUEST 静默续期重放、权限实时刷新、亮暗/主色/密度无闪白切换、
 * 租户切换请求头、?jobPath= 双向深链刷新保活与同源 ?embed=1&auth=cookie 透传闭环。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { createServer, type Server } from 'node:http';
import { expect, test } from '@playwright/test';

const BACKEND_PORT = process.env.E2E_PORT ?? '18088';
const BACKEND_ORIGIN = `http://127.0.0.1:${BACKEND_PORT}`;
const CONSOLE_URL = `${BACKEND_ORIGIN}/biz-app/ops-job/`;
const ALLOWED_HOST_PORT = 18089;
const ALLOWED_HOST_ORIGIN = `http://127.0.0.1:${ALLOWED_HOST_PORT}`;
const EVIL_HOST_PORT = 18090;
const EVIL_HOST_ORIGIN = `http://127.0.0.1:${EVIL_HOST_PORT}`;

const HOST_PAGE_HTML = `<!doctype html>
<html lang="zh-CN">
  <head>
    <meta charset="UTF-8" />
    <title>模拟合法跨源宿主</title>
    <style>html,body,#mount{margin:0;height:100vh;width:100vw;overflow:hidden;}</style>
  </head>
  <body>
    <div id="mount"></div>
    <script src="${CONSOLE_URL}embed-sdk.js"></script>
    <script>
      (() => {
        const params = new URLSearchParams(window.location.search);
        const events = [];
        let nextToken = params.get('initialToken') || 'e2e-expired';
        let refreshToken = params.get('refreshToken') || 'e2e-refreshed-admin';
        const bridge = window.AtengJobEmbed.mount({
          container: document.getElementById('mount'),
          consoleUrl: ${JSON.stringify(CONSOLE_URL)},
          theme: params.get('initialTheme') || 'light',
          primaryColor: params.get('initialPrimary') || '#e11d48',
          density: params.get('initialDensity') || 'compact',
          tenantId: params.get('initialTenant') || undefined,
          getAccessToken: async (reason) => {
            events.push({ type: 'TOKEN_REQ', reason });
            const tok = reason === 'refresh' ? refreshToken : nextToken;
            return { accessToken: tok, expiresAt: Date.now() + 600_000 };
          },
          onReady: () => events.push({ type: 'READY' }),
          onRouteChange: (path, search) => events.push({ type: 'ROUTE_CHANGE', path, search }),
        });
        window.__hostCtrl = { bridge, events, setNextRefreshToken: (t) => { refreshToken = t; } };
      })();
    </script>
  </body>
</html>`;

const TIMEOUT_HOST_HTML = `<!doctype html>
<html lang="zh-CN">
  <head><meta charset="UTF-8" /><title>无 INIT 响应宿主</title></head>
  <body style="margin:0;height:100vh;">
    <iframe id="no-init-frame" src="${CONSOLE_URL}?embed=1" style="width:100%;height:100%;border:0;"></iframe>
  </body>
</html>`;

const SANDBOX_ATTACK_HTML = `<!doctype html>
<html lang="zh-CN">
  <head><meta charset="UTF-8" /><title>沙箱 null 起源攻击测试</title></head>
  <body style="margin:0;height:100vh;">
    <iframe id="target-frame" src="${CONSOLE_URL}?embed=1&theme=light" style="width:100%;height:80%;border:0;"></iframe>
    <iframe
      id="sandbox-attacker"
      sandbox="allow-scripts"
      style="width:100%;height:20%;border:0;"
      srcdoc="<script>
        const payloads = [
          { namespace: 'ateng-job', version: 1, type: 'INIT', payload: { accessToken: 'fake-null-tok', theme: 'dark', initialPath: '/nodes' } },
          { namespace: 'ateng-job', version: 1, type: 'AUTH_TOKEN', payload: { accessToken: 'fake-null-tok' } },
          { namespace: 'ateng-job', version: 1, type: 'THEME_CHANGE', payload: { theme: 'dark' } },
          { namespace: 'ateng-job', version: 1, type: 'NAVIGATE', payload: { path: '/nodes' } }
        ];
        window.addEventListener('load', () => {
          for (const msg of payloads) {
            window.parent.frames[0].postMessage(msg, '*');
            window.parent.postMessage({ attackerReady: true, origin: 'null' }, '*');
          }
        });
      </script>sandbox-attacker"
    ></iframe>
  </body>
</html>`;

const EVIL_HOST_HTML = `<!doctype html>
<html lang="zh-CN">
  <head><meta charset="UTF-8" /><title>恶意未授权跨源宿主</title></head>
  <body style="margin:0;height:100vh;">
    <iframe id="evil-frame" src="${CONSOLE_URL}?embed=1" style="width:100%;height:100%;border:0;"></iframe>
  </body>
</html>`;

function startServer(port: number, routes: Record<string, string>): Promise<Server> {
  return new Promise((resolve, reject) => {
    const server = createServer((req, res) => {
      const path = (req.url ?? '/').split('?')[0];
      const html = routes[path];
      if (!html) {
        res.writeHead(404, { 'Content-Type': 'text/plain;charset=UTF-8' });
        res.end('Not Found');
        return;
      }
      res.writeHead(200, { 'Content-Type': 'text/html;charset=UTF-8' });
      res.end(html);
    });
    server.on('error', reject);
    server.listen(port, '127.0.0.1', () => resolve(server));
  });
}

function closeServer(server: Server | undefined): Promise<void> {
  if (!server) return Promise.resolve();
  return new Promise((resolve) => server.close(() => resolve()));
}

test.describe('免登 iframe 桥接 SDK 与全链路安全 E2E', () => {
  let allowedServer: Server;
  let evilServer: Server;

  test.beforeAll(async () => {
    allowedServer = await startServer(ALLOWED_HOST_PORT, {
      '/host': HOST_PAGE_HTML,
      '/timeout-host': TIMEOUT_HOST_HTML,
      '/sandbox-attack': SANDBOX_ATTACK_HTML,
    });
    evilServer = await startServer(EVIL_HOST_PORT, {
      '/evil-host': EVIL_HOST_HTML,
    });
  });

  test.afterAll(async () => {
    await closeServer(allowedServer);
    await closeServer(evilServer);
  });

  test('后端对页面、embed-sdk.js 与 API 统一输出精确 CSP frame-ancestors 白名单', async ({ request }) => {
    for (const url of [CONSOLE_URL, `${CONSOLE_URL}embed-sdk.js`, `${CONSOLE_URL}api/v1/bootstrap`]) {
      const resp = await request.get(url);
      expect(resp.status()).toBe(200);
      const csp = resp.headers()['content-security-policy'] ?? '';
      expect(csp).toBe(`frame-ancestors 'self' ${ALLOWED_HOST_ORIGIN}`);
      expect(csp).not.toContain('*');
      expect(csp).not.toContain('null');
    }
  });

  test('嵌入首屏挂起零业务请求直至 INIT，超时 5s 展示中文诊断提示', async ({ page }) => {
    const apiRequests: string[] = [];
    page.on('request', (req) => {
      if (req.url().includes('/api/v1/')) {
        apiRequests.push(req.url());
      }
    });

    await page.goto(`${ALLOWED_HOST_ORIGIN}/timeout-host`);
    const frame = page.frameLocator('#no-init-frame');
    await expect(frame.getByText('正在等待宿主安全握手...')).toBeVisible();
    await expect(frame.getByRole('alert')).toContainText('等待宿主 INIT 握手超时（5s）', {
      timeout: 8_000,
    });
    expect(apiRequests).toHaveLength(0);
  });

  test('拦截未授权错源嵌入（CSP frame-ancestors）与沙箱 "null" 起源伪造消息', async ({ page }) => {
    // 1. 恶意未授权跨源 18090 嵌入被 CSP 阻断
    await page.goto(`${EVIL_HOST_ORIGIN}/evil-host`);
    await page.waitForTimeout(1_000);
    const evilFrameContent = await page
      .frame({ url: /ops-job/ })
      ?.locator('body')
      .innerText()
      .catch(() => '');
    expect(evilFrameContent ?? '').not.toContain('正在等待宿主安全握手');
    expect(evilFrameContent ?? '').not.toContain('任务定义');

    // 2. 沙箱 iframe（真实 event.origin === "null"）伪造 INIT / THEME_CHANGE / NAVIGATE 全部被拒
    const apiRequests: string[] = [];
    page.on('request', (req) => {
      if (req.url().includes('/api/v1/')) {
        apiRequests.push(req.url());
      }
    });
    await page.goto(`${ALLOWED_HOST_ORIGIN}/sandbox-attack`);
    const targetFrame = page.frameLocator('#target-frame');
    await expect(targetFrame.getByText('正在等待宿主安全握手...')).toBeVisible();
    await page.waitForTimeout(1_200);

    expect(apiRequests).toHaveLength(0);
    const rawTarget = page.frames().find((f) => f.url().includes('ops-job'));
    expect(rawTarget).toBeDefined();
    const state = await rawTarget!.evaluate(() => ({
      isDark: document.documentElement.classList.contains('dark'),
      hash: window.location.hash,
    }));
    expect(state.isDark).toBe(false);
    expect(state.hash).not.toContain('/nodes');
  });

  test('免登全链路：无闪白浅色/主色/紧凑切换、Token 零落盘、401 静默续期、权限显隐、租户头与 ?jobPath= 刷新保活', async ({
    page,
  }) => {
    const consoleErrors: string[] = [];
    const expected401Logs: string[] = [];
    const pageErrors: string[] = [];
    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        const text = msg.text();
        // 首次加载与 reload 各主动注入一次 e2e-expired 以实测真实 401 → AUTH_REFRESH_REQUEST 静默续期重放
        if (/responded with a status of 401\b|401 \(Unauthorized\)/.test(text)) {
          expected401Logs.push(text);
        } else {
          consoleErrors.push(text);
        }
      }
    });
    page.on('pageerror', (err) => pageErrors.push(err.message));

    await page.goto(
      `${ALLOWED_HOST_ORIGIN}/host?initialTheme=light&initialPrimary=%23e11d48&initialDensity=compact`,
    );

    const frame = page.frameLocator('#mount iframe');
    // 1. 首次传入 e2e-expired 触发真实 401 -> 自动发 AUTH_REFRESH_REQUEST -> 静默续期重放为「续期管理员」（默认落地运行大盘）
    await expect(frame.getByRole('heading', { name: '运行大盘', exact: true })).toBeVisible({ timeout: 15_000 });
    await expect(frame.locator('header')).toContainText('续期管理员');
    // 嵌入态严格禁止弹出独立解锁页或展示独立态退出/切换令牌按钮
    await expect(frame.getByRole('heading', { name: '访问令牌解锁' })).toHaveCount(0);
    await expect(frame.getByRole('button', { name: '退出或切换访问令牌' })).toHaveCount(0);

    const tokenEvents = await page.evaluate(() =>
      (window as unknown as { __hostCtrl: { events: Array<{ type: string; reason?: string }> } }).__hostCtrl.events,
    );
    expect(tokenEvents.some((e) => e.type === 'TOKEN_REQ' && e.reason === 'init')).toBe(true);
    expect(tokenEvents.some((e) => e.type === 'TOKEN_REQ' && e.reason === 'refresh')).toBe(true);

    // 2. 验证初始 ?theme=light + 主色 #e11d48 + compact 密度生效，并验收左右顶栏在展开/折叠态像素级齐平
    const rawTarget = page.frames().find((f) => f.url().includes('ops-job'))!;
    const assertTopbarBottomAligned = async (expectedHeight: number, expectedSidebarMode: 'expanded' | 'collapsed') => {
      await expect
        .poll(async () =>
          rawTarget.evaluate(() => {
            const aside = document.querySelector('aside');
            const brand = document.querySelector('[data-console-topbar="brand"]');
            const mainHeader = document.querySelector('[data-console-topbar="main"]');
            if (!aside || !brand || !mainHeader) {
              return null;
            }
            const brandRect = brand.getBoundingClientRect();
            const headerRect = mainHeader.getBoundingClientRect();
            return {
              sidebarMode: aside.getAttribute('data-sidebar-mode'),
              brandHeight: Math.round(brandRect.height),
              headerHeight: Math.round(headerRect.height),
              bottomDiff: Math.abs(brandRect.bottom - headerRect.bottom),
            };
          }),
        )
        .toEqual({
          sidebarMode: expectedSidebarMode,
          brandHeight: expectedHeight,
          headerHeight: expectedHeight,
          bottomDiff: 0,
        });
    };

    const initialStyle = await rawTarget.evaluate(() => ({
      isDark: document.documentElement.classList.contains('dark'),
      colorScheme: document.documentElement.style.colorScheme,
      brand: document.documentElement.style.getPropertyValue('--brand').trim(),
      density: document.documentElement.dataset.density,
    }));
    expect(initialStyle).toEqual({
      isDark: false,
      colorScheme: 'light',
      brand: '#e11d48',
      density: 'compact',
    });

    // compact 密度（3rem = 48px）下 expanded 与 collapsed 侧栏的左右顶栏底线严格齐平
    await assertTopbarBottomAligned(48, 'expanded');
    await frame.getByRole('button', { name: '折叠左侧菜单' }).click();
    await assertTopbarBottomAligned(48, 'collapsed');
    await frame.getByRole('button', { name: '展开左侧菜单' }).click();
    await assertTopbarBottomAligned(48, 'expanded');

    // 3. 运行时 THEME_CHANGE 切换为 dark + #10b981 + default，并验收切换后展开/折叠态仍像素级齐平
    await page.evaluate(() => {
      (
        window as unknown as {
          __hostCtrl: { bridge: { setTheme: (t: Record<string, string>) => void } };
        }
      ).__hostCtrl.bridge.setTheme({ theme: 'dark', primaryColor: '#10b981', density: 'default' });
    });
    await expect
      .poll(async () =>
        rawTarget.evaluate(() => ({
          isDark: document.documentElement.classList.contains('dark'),
          brand: document.documentElement.style.getPropertyValue('--brand').trim(),
          density: document.documentElement.dataset.density,
        })),
      )
      .toEqual({ isDark: true, brand: '#10b981', density: 'default' });

    // default 密度（3.5rem = 56px）下 expanded 与 collapsed 侧栏的左右顶栏底线严格齐平
    await assertTopbarBottomAligned(56, 'expanded');
    await frame.getByRole('button', { name: '折叠左侧菜单' }).click();
    await assertTopbarBottomAligned(56, 'collapsed');
    await frame.getByRole('button', { name: '展开左侧菜单' }).click();
    await assertTopbarBottomAligned(56, 'expanded');

    // 4. 断言 Access Token 绝不写入宿主或 iframe 的 localStorage / sessionStorage / Cookie
    const checkNoTokenPersisted = async () => {
      const dump = async () => ({
        ls: JSON.stringify(localStorage),
        ss: JSON.stringify(sessionStorage),
        ck: document.cookie,
      });
      const hostDump = await page.evaluate(dump);
      const frameDump = await rawTarget.evaluate(dump);
      for (const blob of [hostDump.ls, hostDump.ss, hostDump.ck, frameDump.ls, frameDump.ss, frameDump.ck]) {
        expect(blob).not.toContain('e2e-expired');
        expect(blob).not.toContain('e2e-refreshed-admin');
        expect(blob).not.toContain('e2e-readonly');
      }
    };
    await checkNoTokenPersisted();

    // 5. 只读权限实时切换：先进入任务定义页，AUTH_TOKEN 切为 e2e-readonly 后自动刷新 /bootstrap 并隐藏操作按钮
    await frame.getByRole('link', { name: '任务定义' }).click();
    await expect(frame.getByRole('heading', { name: '任务定义', exact: true })).toBeVisible();
    await expect(frame.getByRole('button', { name: '新建定义' })).toBeVisible();
    await page.evaluate(() => {
      (
        window as unknown as { __hostCtrl: { bridge: { setToken: (t: string) => void } } }
      ).__hostCtrl.bridge.setToken('e2e-readonly');
    });
    await expect(frame.locator('header')).toContainText('只读访客');
    await expect(frame.getByRole('button', { name: '新建定义' })).toHaveCount(0);
    await expect(frame.getByRole('button', { name: /触发 order-dispatch/ })).toHaveCount(0);
    await expect(frame.getByRole('switch')).toHaveCount(0);

    // 切回管理员立即恢复
    await page.evaluate(() => {
      (
        window as unknown as { __hostCtrl: { bridge: { setToken: (t: string) => void } } }
      ).__hostCtrl.bridge.setToken('e2e-refreshed-admin');
    });
    await expect(frame.locator('header')).toContainText('续期管理员');
    await expect(frame.getByRole('button', { name: '新建定义' })).toBeVisible();
    await checkNoTokenPersisted();

    // 6. TENANT_CHANGE 触发带 X-Tenant-Id 请求头的上下文刷新
    const tenantReqPromise = page.waitForRequest(
      (req) =>
        req.url().includes('/api/v1/bootstrap') &&
        req.headers()['x-tenant-id'] === 'tenant-beta',
    );
    await page.evaluate(() => {
      (
        window as unknown as { __hostCtrl: { bridge: { setTenant: (t: string) => void } } }
      ).__hostCtrl.bridge.setTenant('tenant-beta');
    });
    await tenantReqPromise;

    // 7. ?jobPath= 双向深链同步与刷新保活
    await frame.getByRole('link', { name: '执行历史' }).click();
    await expect(frame.getByRole('heading', { name: '执行历史' })).toBeVisible();
    await expect
      .poll(() => new URL(page.url()).searchParams.get('jobPath'))
      .toBe('/executions');

    await page.reload();
    const reloadedFrame = page.frameLocator('#mount iframe');
    await expect(reloadedFrame.getByRole('heading', { name: '执行历史' })).toBeVisible({
      timeout: 15_000,
    });

    await page.evaluate(() => {
      (
        window as unknown as { __hostCtrl: { bridge: { navigate: (p: string) => void } } }
      ).__hostCtrl.bridge.navigate('/nodes');
    });
    await expect(reloadedFrame.getByRole('heading', { name: '集群节点' })).toBeVisible();
    await expect
      .poll(() => new URL(page.url()).searchParams.get('jobPath'))
      .toBe('/nodes');

    expect(expected401Logs).toHaveLength(2);
    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });

  test('同源 ?embed=1&auth=cookie 模式在 iframe 内免 Authorization 头透传 Cookie 鉴权', async ({ context, page }) => {
    await context.addCookies([
      {
        name: 'ateng_e2e_session',
        value: 'cookie-ops',
        domain: '127.0.0.1',
        path: '/',
        httpOnly: true,
        sameSite: 'Lax',
      },
    ]);

    const authHeaders: Array<string | undefined> = [];
    page.on('request', (req) => {
      if (req.url().includes('/api/v1/bootstrap')) {
        authHeaders.push(req.headers()['authorization']);
      }
    });

    // 通过同源 18088 虚拟宿主 HTML 页面挂载真实同源 iframe，验证无 Authorization 头下 Cookie 透传鉴权
    const sameOriginHostUrl = `${BACKEND_ORIGIN}/biz-app/ops-job/__e2e_cookie_host`;
    await page.route(sameOriginHostUrl, (route) =>
      route.fulfill({
        status: 200,
        contentType: 'text/html;charset=UTF-8',
        body: `<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"/></head><body style="margin:0;height:100vh;"><iframe id="same-origin-cookie-frame" src="${CONSOLE_URL}?embed=1&auth=cookie&theme=dark" style="width:100%;height:100%;border:0;"></iframe></body></html>`,
      }),
    );
    await page.goto(sameOriginHostUrl);
    const frame = page.frameLocator('#same-origin-cookie-frame');
    await expect(frame.getByRole('heading', { name: '运行大盘', exact: true })).toBeVisible();
    await expect(frame.locator('header')).toContainText('同源Cookie操作员');
    expect(authHeaders.length).toBeGreaterThan(0);
    expect(authHeaders.every((h) => !h)).toBe(true);
    await page.unroute(sameOriginHostUrl);
  });
});
