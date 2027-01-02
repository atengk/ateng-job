/**
 * 接缝 3 E2E：独立态 401 访问令牌解锁（纯内存默认 / 可选 sessionStorage / 退出切换）、
 * 任务定义多选批量启停与权限提示、以及执行详情一键导出完整 .log 纯文本日志闭环。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';

const BASE = '/biz-app/ops-job';
const STANDALONE_TOKEN_SESSION_KEY = 'ateng-job-standalone-token';

test.describe('独立态令牌解锁、定义批量启停与日志导出闭环', () => {
  test('独立态遇 401 展示访问令牌解锁页，验证错误反馈、内存态默认、可选 sessionStorage 记住与退出清空', async ({
    page,
  }) => {
    const pageErrors: string[] = [];
    page.on('pageerror', (err) => pageErrors.push(err.message));

    // 模拟启用 STATIC_TOKEN 的独立服务端：无令牌或非预期令牌改写为 e2e-expired，交由真实后端返回 RFC 9457 401
    await page.route('**/api/v1/**', async (route) => {
      const headers = { ...route.request().headers() };
      if (headers.authorization !== 'Bearer e2e-refreshed-admin') {
        headers.authorization = 'Bearer e2e-expired';
      }
      await route.continue({ headers });
    });

    // 1. 首次进入独立控制台，401 自动渲染「访问令牌解锁」页
    await page.goto(`${BASE}/#/definitions`);
    await expect(page.getByRole('heading', { name: '访问令牌解锁' })).toBeVisible();
    const rememberCheckbox = page.getByLabel(/仅在当前标签页记住/);
    await expect(rememberCheckbox).not.toBeChecked();

    // 2. 提交错误令牌：展示清晰错误提示，不写入任何浏览器存储
    await page.getByLabel(/访问令牌（Bearer Token）/).fill('bad-token-123');
    await page.getByRole('button', { name: '解锁进入控制台' }).click();
    await expect(page.getByRole('alert')).toContainText('访问令牌无效或已过期');
    const storageAfterFail = await page.evaluate(() => ({
      lsLen: localStorage.length,
      ssLen: sessionStorage.length,
    }));
    expect(storageAfterFail).toEqual({ lsLen: 0, ssLen: 0 });

    // 3. 默认不勾选记住提交正确令牌：解锁进入控制台且 localStorage/sessionStorage 均为空
    await page.getByLabel(/访问令牌（Bearer Token）/).fill('e2e-refreshed-admin');
    await page.getByRole('button', { name: '解锁进入控制台' }).click();
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();
    await expect(page.locator('header')).toContainText('续期管理员');
    await expect(page.getByRole('button', { name: '退出或切换访问令牌' })).toBeVisible();

    const storageInMemoryMode = await page.evaluate((key) => ({
      lsLen: localStorage.length,
      ssToken: sessionStorage.getItem(key),
    }), STANDALONE_TOKEN_SESSION_KEY);
    expect(storageInMemoryMode).toEqual({ lsLen: 0, ssToken: null });

    // 4. 纯内存态刷新页面后退回解锁页
    await page.reload();
    await expect(page.getByRole('heading', { name: '访问令牌解锁' })).toBeVisible();

    // 5. 显式勾选“仅在当前标签页记住”后提交正确令牌：仅写入 sessionStorage，刷新保活
    await page.getByLabel(/访问令牌（Bearer Token）/).fill('Bearer e2e-refreshed-admin');
    await page.getByLabel(/仅在当前标签页记住/).check();
    await page.getByRole('button', { name: '解锁进入控制台' }).click();
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();

    const storageInSessionMode = await page.evaluate((key) => ({
      lsLen: localStorage.length,
      ssToken: sessionStorage.getItem(key),
    }), STANDALONE_TOKEN_SESSION_KEY);
    expect(storageInSessionMode).toEqual({ lsLen: 0, ssToken: 'e2e-refreshed-admin' });

    await page.reload();
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();
    await expect(page.locator('header')).toContainText('续期管理员');

    // 6. 点击顶栏「退出/切换令牌」立即清空内存与 sessionStorage 并回退解锁页
    await page.getByRole('button', { name: '退出或切换访问令牌' }).click();
    await expect(page.getByRole('heading', { name: '访问令牌解锁' })).toBeVisible();

    const storageAfterLogout = await page.evaluate((key) => ({
      lsLen: localStorage.length,
      ssToken: sessionStorage.getItem(key),
    }), STANDALONE_TOKEN_SESSION_KEY);
    expect(storageAfterLogout).toEqual({ lsLen: 0, ssToken: null });

    await page.unroute('**/api/v1/**');
    expect(pageErrors).toEqual([]);
  });

  test('任务定义页支持多选批量停用/启用与只读提示，执行详情支持一键导出 .log 完整纯文本日志', async ({
    page,
  }) => {
    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];
    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        consoleErrors.push(msg.text());
      }
    });
    page.on('pageerror', (err) => pageErrors.push(err.message));

    // 1. 打开任务定义页，勾选两条定义执行批量停用与批量启用
    await page.goto(`${BASE}/#/definitions`);
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();

    const orderCheckbox = page.getByRole('checkbox', { name: '选择定义 order-dispatch' });
    const waitCheckbox = page.getByRole('checkbox', { name: '选择定义 cancellable-wait-job' });
    await expect(orderCheckbox).toBeVisible();
    await orderCheckbox.check();
    await waitCheckbox.check();

    const bulkBar = page.getByRole('region', { name: '批量操作栏' });
    await expect(bulkBar).toContainText('已选择 2 条任务定义');

    const [batchDisableResp] = await Promise.all([
      page.waitForResponse((res) => res.url().includes('/definitions/batch-disable')),
      bulkBar.getByRole('button', { name: '批量停用' }).click(),
    ]);
    expect(batchDisableResp.status()).toBe(200);

    const orderRow = page.locator('tbody tr', { hasText: 'order-dispatch' });
    const waitRow = page.locator('tbody tr', { hasText: 'cancellable-wait-job' });
    await expect(orderRow.getByRole('switch', { name: '启用定义 order-dispatch' })).toBeVisible();
    await expect(waitRow.getByRole('switch', { name: '启用定义 cancellable-wait-job' })).toBeVisible();

    await orderCheckbox.check();
    await waitCheckbox.check();
    const [batchEnableResp] = await Promise.all([
      page.waitForResponse((res) => res.url().includes('/definitions/batch-enable')),
      bulkBar.getByRole('button', { name: '批量启用' }).click(),
    ]);
    expect(batchEnableResp.status()).toBe(200);
    await expect(orderRow.getByRole('switch', { name: '停用定义 order-dispatch' })).toBeVisible();
    await expect(waitRow.getByRole('switch', { name: '停用定义 cancellable-wait-job' })).toBeVisible();

    // 2. 触发一次 order-dispatch 执行并等待完成，验证执行详情抽屉一键导出 .log 完整纯文本日志
    const exportBizKey = `e2e-export-${Date.now()}`;
    const triggerResp = await page.request.post(`${BASE}/api/v1/definitions/order-dispatch/trigger`, {
      data: {
        bizKey: exportBizKey,
        params: { orderNo: 'ORD-EXPORT-99', retryLimit: 2, notifyEmail: 'export@example.com' },
      },
    });
    expect(triggerResp.status()).toBe(201);
    const createdExec = (await triggerResp.json()) as { id: string };

    await expect
      .poll(async () => {
        const res = await page.request.get(`${BASE}/api/v1/executions/${createdExec.id}`);
        const json = (await res.json()) as { status: string };
        return json.status;
      }, { timeout: 10_000 })
      .toBe('SUCCEEDED');

    await page.getByRole('link', { name: '执行历史' }).click();
    await page.locator('#exec-filter-bizkey').fill(exportBizKey);
    await page.getByRole('button', { name: '近 1h' }).click();
    await page.getByRole('button', { name: '检索' }).click();

    const execRow = page.locator('tbody tr', { hasText: createdExec.id });
    await expect(execRow).toBeVisible();
    await execRow.getByRole('button', { name: `查看执行 ${createdExec.id} 详情` }).click();

    const drawer = page.getByRole('dialog');
    await expect(drawer).toBeVisible();
    const exportBtn = drawer.getByRole('button', { name: /导出日志/ });
    await expect(exportBtn).toBeVisible();

    const [download] = await Promise.all([
      page.waitForEvent('download'),
      exportBtn.click(),
    ]);
    expect(download.suggestedFilename()).toMatch(/^order-dispatch-.*\.log$/);
    const downloadPath = await download.path();
    expect(downloadPath).toBeTruthy();
    const content = await readFile(downloadPath!, 'utf8');
    expect(content).toContain(`# executionId: ${createdExec.id}`);
    expect(content).toContain('# definitionKey: order-dispatch');
    expect(content).toContain('E2E 派发订单: orderNo=ORD-EXPORT-99');

    await drawer.getByRole('button', { name: '关闭弹窗' }).click();

    // 3. 切换至只读主体（仅 ateng-job:read）：验证隐藏多选框、批量条与导出日志按钮并显示只读提示
    await page.route('**/api/v1/**', async (route) => {
      const headers = {
        ...route.request().headers(),
        authorization: 'Bearer e2e-readonly',
      };
      await route.continue({ headers });
    });

    await page.goto(`${BASE}/#/definitions`);
    await page.reload();
    await expect(page.getByText(/当前主体处于只读模式/)).toBeVisible();
    await expect(page.locator('header')).toContainText('只读');
    await expect(page.getByRole('link', { name: '访问令牌' })).toHaveCount(0);
    await expect(page.getByRole('checkbox', { name: /选择定义/ })).toHaveCount(0);
    await expect(page.getByRole('region', { name: '批量操作栏' })).toHaveCount(0);

    await page.getByRole('link', { name: '执行历史' }).click();
    await page.locator('#exec-filter-bizkey').fill(exportBizKey);
    await page.getByRole('button', { name: '检索' }).click();
    await page.locator('tbody tr', { hasText: createdExec.id }).click();
    const readonlyDrawer = page.getByRole('dialog');
    await expect(readonlyDrawer).toBeVisible();
    await expect(readonlyDrawer.getByRole('button', { name: /导出日志/ })).toHaveCount(0);

    await page.unroute('**/api/v1/**');
    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });

  test('独立服务端 ACCESS_TOKEN 模式覆盖访问令牌菜单、签发一次性弹窗、编辑与永久吊销闭环', async ({
    page,
  }) => {
    const pageErrors: string[] = [];
    page.on('pageerror', (err) => pageErrors.push(err.message));

    const managedTokens: Array<Record<string, unknown>> = [];

    await page.route('**/api/v1/bootstrap*', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          apiPrefix: `${BASE}/api/v1`,
          basePath: BASE,
          version: '0.3.0-SNAPSHOT',
          embedMode: false,
          roles: { scheduler: true, worker: false, console: true },
          authMode: 'server-access-token',
          principal: {
            id: 'server-admin',
            displayName: 'Server Admin',
            permissions: [
              'ateng-job:read',
              'ateng-job:log:read',
              'ateng-job:definition:write',
              'ateng-job:execution:trigger',
              'ateng-job:execution:cancel',
              'ateng-job:tenant:admin',
            ],
            allowedWorkerGroups: [],
          },
          tenantScope: {
            multiTenantEnabled: false,
            current: 'default',
            globalSupported: false,
            availableTenants: ['default'],
          },
          capabilities: { celExpression: false, logSearch: false, accessTokens: true },
        }),
      });
    });

    await page.route('**/api/v1/access-tokens**', async (route) => {
      const req = route.request();
      const url = new URL(req.url());
      const method = req.method().toUpperCase();

      if (method === 'GET' && url.pathname.endsWith('/access-tokens')) {
        const statusFilter = url.searchParams.get('status');
        const filtered = statusFilter
          ? managedTokens.filter((t) => t.status === statusFilter)
          : managedTokens;
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            bootstrapRoot: {
              principalId: 'server-admin',
              displayName: 'Server Admin',
              envVarName: 'ATENG_JOB_SERVER_STATIC_TOKEN',
              active: true,
            },
            currentTokenId: null,
            currentIsBootstrapRoot: true,
            page: 1,
            size: 20,
            total: filtered.length,
            items: filtered,
          }),
        });
        return;
      }

      if (method === 'POST' && url.pathname.endsWith('/access-tokens')) {
        const body = req.postDataJSON() as Record<string, unknown>;
        const item = {
          id: 'e2e-tok-1',
          principalId: body.principalId,
          displayName: body.displayName || body.principalId,
          tokenPrefix: 'ajk_e2e12345',
          status: 'ACTIVE',
          permissions: body.permissions,
          allowedWorkerGroups: body.allowedWorkerGroups ?? [],
          canManageTokens: Boolean(body.canManageTokens),
          description: body.description ?? null,
          expiresAt: body.expiresAt ?? null,
          revokedAt: null,
          revokedBy: null,
          lastUsedAt: null,
          createdBy: 'server-admin',
          createdAt: Date.now(),
          updatedBy: 'server-admin',
          updatedAt: Date.now(),
        };
        managedTokens.unshift(item);
        await route.fulfill({
          status: 201,
          contentType: 'application/json',
          body: JSON.stringify({
            token: item,
            plainTextToken: 'ajk_e2e1234567890ABCDEFGHIJKLMNOPQRSTUVWXYZ',
          }),
        });
        return;
      }

      if (method === 'PUT' && url.pathname.endsWith('/access-tokens/e2e-tok-1')) {
        const body = req.postDataJSON() as Record<string, unknown>;
        managedTokens[0] = { ...managedTokens[0], displayName: body.displayName };
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(managedTokens[0]),
        });
        return;
      }

      if (method === 'POST' && url.pathname.endsWith('/access-tokens/e2e-tok-1/revoke')) {
        managedTokens[0] = {
          ...managedTokens[0],
          status: 'REVOKED',
          revokedAt: Date.now(),
          revokedBy: 'server-admin',
        };
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(managedTokens[0]),
        });
        return;
      }

      await route.continue();
    });

    await page.goto(`${BASE}/#/definitions`);
    const tokenNav = page.getByRole('link', { name: '访问令牌' });
    await expect(tokenNav).toBeVisible();
    await tokenNav.click();

    await expect(page.getByText(/引导根令牌（受系统保护/)).toBeVisible();
    await page.getByRole('button', { name: '签发访问令牌' }).click();
    await page.getByLabel(/主体标识（principalId）/).fill('demo-viewer');
    await page.getByLabel(/受限工作组数据域/).fill('demo');
    await page.getByRole('button', { name: '立即签发令牌' }).click();

    await expect(page.getByTestId('plaintext-access-token')).toContainText(
      'ajk_e2e1234567890ABCDEFGHIJKLMNOPQRSTUVWXYZ',
    );
    await page.getByRole('button', { name: '我已妥善保存，关闭弹窗' }).click();

    const row = page.locator('tbody tr', { hasText: 'demo-viewer' });
    await expect(row).toBeVisible();
    await row.getByRole('button', { name: '编辑' }).click();
    await expect(page.getByLabel(/主体标识（principalId）/)).toBeDisabled();
    await page.getByLabel('展示名称').fill('Demo Viewer E2E');
    await page.getByRole('button', { name: '保存更改' }).click();
    await expect(row).toContainText('Demo Viewer E2E');

    await row.getByRole('button', { name: '吊销' }).click();
    await page.getByRole('button', { name: '确认永久吊销' }).click();
    await expect(row).toContainText('已吊销');

    await page.unroute('**/api/v1/bootstrap*');
    await page.unroute('**/api/v1/access-tokens**');
    expect(pageErrors).toEqual([]);
  });
});
