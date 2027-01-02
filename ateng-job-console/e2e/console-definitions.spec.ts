/**
 * 接缝 3 E2E：真实打包 SPA 在非根 context-path (/biz-app) + 自定义 base-path (/ops-job) 下的完整闭环。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { expect, test } from '@playwright/test';

const BASE = '/biz-app/ops-job';

test.describe('控制台单 Jar SPA 与定义/动态表单闭环', () => {
  test('覆盖尾斜杠重定向、孤儿高亮、Cron 预览、启停编辑、Schema 校验触发、权限显隐与刷新零 404', async ({ page }) => {
    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];
    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        consoleErrors.push(msg.text());
      }
    });
    page.on('pageerror', (err) => {
      pageErrors.push(err.message);
    });

    // 1. 访问无尾斜杠地址自动重定向至带尾斜杠并默认落地「运行大盘」视图，再切换至「任务定义」
    await page.goto(BASE);
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/overview$`));
    await expect(page.getByRole('heading', { name: '运行大盘', exact: true })).toBeVisible();
    await page.getByRole('link', { name: '任务定义' }).click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/definitions$`));
    await expect(page.getByRole('heading', { name: '任务定义', exact: true })).toBeVisible();

    // 2. 单租户模式隐藏租户切换器
    await expect(page.locator('#tenant-switcher')).toHaveCount(0);

    // 3. 孤儿定义高亮提示「处理器未注册」
    const orphanRow = page.locator('tbody tr', { hasText: 'legacy-orphan-report' });
    await expect(orphanRow).toBeVisible();
    await expect(orphanRow.getByText('处理器未注册')).toBeVisible();

    // 4. 编辑 order-dispatch，校验 6 位 Cron 实时未来 5 次预览并保存持久化
    const orderRow = page.locator('tbody tr', { hasText: 'order-dispatch' });
    await expect(orderRow).toBeVisible();
    await orderRow.getByRole('button', { name: '编辑 order-dispatch' }).click();

    const drawer = page.getByRole('dialog');
    await expect(drawer).toBeVisible();
    await drawer.locator('#def-display-name').fill('订单派发任务-E2E');
    await drawer.locator('#def-cron').fill('0 */15 * * * *');

    const previewItems = drawer.getByTestId('cron-preview-panel').locator('ol li');
    await expect(previewItems).toHaveCount(5);

    await drawer.getByRole('button', { name: '保存变更' }).click();
    await expect(drawer).toBeHidden();
    await expect(orderRow).toContainText('订单派发任务-E2E');
    await expect(orderRow).toContainText('0 */15 * * * *');

    // 5. 启停开关切换（停用 -> 启用）
    await orderRow.getByRole('switch', { name: '停用定义 order-dispatch' }).click();
    await expect(orderRow.getByRole('switch', { name: '启用定义 order-dispatch' })).toBeVisible();
    await orderRow.getByRole('switch', { name: '启用定义 order-dispatch' }).click();
    await expect(orderRow.getByRole('switch', { name: '停用定义 order-dispatch' })).toBeVisible();

    // 6. 手动触发弹窗：动态 Schema 校验阻断 -> 修正合法值 -> 双向模式切换 -> 触发入队
    await orderRow.getByRole('button', { name: '触发 order-dispatch' }).click();
    const triggerDialog = page.getByRole('dialog');
    await expect(triggerDialog).toBeVisible();

    const orderNoInput = triggerDialog.getByLabel(/orderNo/);
    const retryLimitInput = triggerDialog.getByLabel(/retryLimit/);
    const emailInput = triggerDialog.getByLabel(/notifyEmail/);

    await orderNoInput.fill('a');
    await retryLimitInput.fill('0');
    await emailInput.fill('not-an-email');
    await triggerDialog.getByRole('button', { name: '确认触发' }).click();

    await expect(orderNoInput).toHaveAttribute('aria-invalid', 'true');
    await expect(retryLimitInput).toHaveAttribute('aria-invalid', 'true');
    await expect(emailInput).toHaveAttribute('aria-invalid', 'true');
    await expect(triggerDialog.getByTestId('triggered-execution-id')).toHaveCount(0);

    await orderNoInput.fill('ORD-202601');
    await retryLimitInput.fill('3');
    await emailInput.fill('ops@example.com');

    await triggerDialog.getByRole('tab', { name: '原始 JSON' }).click();
    await expect(triggerDialog.getByLabel('原始 JSON 参数')).toHaveValue(/ORD-202601/);
    await triggerDialog.getByRole('tab', { name: '可视化表单' }).click();
    await expect(triggerDialog.getByLabel(/orderNo/)).toHaveValue('ORD-202601');

    const [triggerResp] = await Promise.all([
      page.waitForResponse((res) => res.url().includes('/definitions/order-dispatch/trigger')),
      triggerDialog.getByRole('button', { name: '确认触发' }).click(),
    ]);
    expect(triggerResp.status()).toBe(201);
    await expect(triggerDialog.getByTestId('triggered-execution-id')).toBeVisible();
    await triggerDialog.getByRole('button', { name: '完成' }).click();

    // 7. 非根 context-path 下页面刷新零 404（含执行历史页）
    await page.getByRole('link', { name: '执行历史' }).click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/executions$`));
    await expect(page.locator('tbody tr', { hasText: 'order-dispatch' }).first()).toBeVisible();
    const reloadResp = await page.reload();
    expect(reloadResp?.status()).toBe(200);
    await expect(page.getByRole('heading', { name: '执行历史' })).toBeVisible();

    await page.goto(`${BASE}/#/definitions`);
    const defReloadResp = await page.reload();
    expect(defReloadResp?.status()).toBe(200);
    await expect(page.locator('tbody tr', { hasText: '订单派发任务-E2E' })).toBeVisible();

    // 8. 权限感知按钮显隐：切换至只读主体（仅 ateng-job:read）
    await page.route('**/api/v1/**', async (route) => {
      const headers = {
        ...route.request().headers(),
        authorization: 'Bearer e2e-readonly',
      };
      await route.continue({ headers });
    });
    await page.reload();
    await expect(page.locator('tbody tr', { hasText: 'order-dispatch' })).toBeVisible();
    await expect(page.getByRole('button', { name: '新建定义' })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /触发 order-dispatch/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /编辑 order-dispatch/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /删除 order-dispatch/ })).toHaveCount(0);
    await expect(page.getByRole('switch')).toHaveCount(0);

    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });
});
