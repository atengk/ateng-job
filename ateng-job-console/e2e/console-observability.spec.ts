/**
 * 接缝 3 E2E：执行历史多维检索、取消/人工重跑闭环、50,000 行原生 SSE 虚拟日志流、
 * WorkerNode 健康页与按需懒加载 Apache ECharts 6 大盘验证。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { expect, test } from '@playwright/test';

const BASE = '/biz-app/ops-job';

test.describe('控制台排障、50,000 行 SSE 虚拟日志与可观测视图闭环', () => {
  test('覆盖 ECharts 懒加载大盘、节点健康、执行检索取消重跑与 50,000 行 SSE 虚拟滚动', async ({ page }) => {
    test.setTimeout(120_000);

    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];
    const loadedScripts: string[] = [];

    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        consoleErrors.push(msg.text());
      }
    });
    page.on('pageerror', (err) => {
      pageErrors.push(err.message);
    });
    page.on('response', (res) => {
      if (res.request().resourceType() === 'script') {
        loadedScripts.push(res.url());
      }
    });

    // 1. 首屏进入 /definitions，确认按需懒加载的 ECharts 图表 chunk 尚未加载
    await page.goto(`${BASE}/#/definitions`);
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();
    expect(loadedScripts.some((u) => /OverviewTrendChart|echarts/i.test(u))).toBe(false);

    // 2. 通过控制面 API 触发 cancellable-wait-job（带唯一 bizKey 便于检索与取消）
    const cancelBizKey = `e2e-cancel-${Date.now()}`;
    const triggerCancelResp = await page.request.post(
      `${BASE}/api/v1/definitions/cancellable-wait-job/trigger`,
      { data: { bizKey: cancelBizKey, params: { scene: 'cancel-check' } } },
    );
    expect(triggerCancelResp.status()).toBe(201);
    const cancelExec = (await triggerCancelResp.json()) as { id: string };

    // 3. 进入执行历史页，按 bizKey + 时间窗预设检索并打开右侧详情抽屉
    await page.getByRole('link', { name: '执行历史' }).click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/executions$`));

    await page.locator('#exec-filter-bizkey').fill(cancelBizKey);
    await page.getByRole('button', { name: '近 1h' }).click();
    await page.getByRole('button', { name: '检索' }).click();

    const targetRow = page.locator('tbody tr', { hasText: cancelExec.id });
    await expect(targetRow).toBeVisible();
    await targetRow.getByRole('button', { name: `查看执行 ${cancelExec.id} 详情` }).click();

    const drawer = page.getByRole('dialog');
    await expect(drawer).toBeVisible();
    await expect(drawer).toContainText('cancel-check');
    await expect(drawer).toContainText('Attempt #1');

    // 4. 执行协作取消并等待状态收敛至 CANCELLED
    await drawer.getByRole('button', { name: '取消执行' }).click();
    await drawer.getByRole('button', { name: '确认取消' }).click();
    await expect(drawer).toContainText('CANCELLED 已取消', { timeout: 15_000 });

    // 5. 人工重跑（带二次确认）派生全新不可变 JobExecution（triggerSource=RERUN）
    await drawer.getByRole('button', { name: '人工重跑' }).click();
    const [rerunResp] = await Promise.all([
      page.waitForResponse((res) => res.url().includes(`/executions/${cancelExec.id}/rerun`)),
      drawer.getByRole('button', { name: '确认重跑' }).click(),
    ]);
    expect(rerunResp.status()).toBe(201);
    const rerunData = (await rerunResp.json()) as { execution: { id: string } };
    expect(rerunData.execution.id).not.toBe(cancelExec.id);
    await expect(drawer).toContainText(rerunData.execution.id);
    await expect(drawer).toContainText('RERUN');

    // 关闭抽屉并清理刚派生出的重跑长任务，避免占用并发槽位
    await drawer.getByRole('button', { name: '关闭弹窗' }).click();
    await page.request.post(`${BASE}/api/v1/executions/${rerunData.execution.id}/cancel`);

    // 6. 50,000 行高频原生 SSE 实时日志流虚拟滚动压测
    const burstResp = await page.request.post(`${BASE}/api/v1/definitions/burst-log-50k-job/trigger`, {
      data: { bizKey: `e2e-burst-${Date.now()}` },
    });
    expect(burstResp.status()).toBe(201);
    const burstExec = (await burstResp.json()) as { id: string };

    await page.locator('#exec-filter-bizkey').fill('');
    await page.locator('#exec-filter-def').fill('burst-log-50k-job');
    await page.getByRole('button', { name: '近 1h' }).click();
    await page.getByRole('button', { name: '检索' }).click();

    const burstRow = page.locator('tbody tr', { hasText: burstExec.id });
    await expect(burstRow).toBeVisible();
    await burstRow.getByRole('button', { name: `查看执行 ${burstExec.id} 详情` }).click();

    const burstDrawer = page.getByRole('dialog');
    await expect(burstDrawer).toBeVisible();
    await burstDrawer.getByRole('tab', { name: '实时日志' }).click();

    await expect(burstDrawer.getByTestId('log-received-count')).toContainText('50,000', {
      timeout: 60_000,
    });
    await expect(burstDrawer).toContainText('已收口', { timeout: 15_000 });

    // 验证虚拟滚动：DOM 挂载行数始终远低于 50,000（严格 < 120）
    const renderedRows = await burstDrawer.getByTestId('log-virtual-row').count();
    expect(renderedRows).toBeGreaterThan(0);
    expect(renderedRows).toBeLessThan(120);

    // 校验底部可见第 50,000 行，真实中段滚动与顶部可见第 1 行，并检查堆内存受控
    await burstDrawer.getByRole('button', { name: '底部' }).click();
    await expect(burstDrawer.getByTestId('log-virtual-viewport')).toContainText('BURST-LINE-50000');
    const usedHeapBytes = await page.evaluate(() => {
      const mem = (performance as { memory?: { usedJSHeapSize: number } }).memory;
      return mem?.usedJSHeapSize ?? 0;
    });
    if (usedHeapBytes > 0) {
      expect(usedHeapBytes).toBeLessThan(300 * 1024 * 1024);
    }
    const viewport = burstDrawer.getByTestId('log-virtual-viewport');
    await viewport.evaluate((el) => {
      el.scrollTop = Math.floor(el.scrollHeight / 2);
      el.dispatchEvent(new Event('scroll'));
    });
    await expect(burstDrawer.getByRole('button', { name: '恢复跟随' })).toBeVisible();
    await expect(viewport).toContainText(/BURST-LINE-2[45]\d{3}/);
    await burstDrawer.getByRole('button', { name: '顶部' }).click();
    await expect(viewport).toContainText('BURST-LINE-00001');

    // 验证只读主体隐藏取消/重跑按钮且不建立 /logs/stream SSE 请求
    await burstDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    const readonlySseRequests: string[] = [];
    await page.route('**/api/v1/**', async (route) => {
      if (route.request().url().includes('/logs/stream')) {
        readonlySseRequests.push(route.request().url());
      }
      const headers = {
        ...route.request().headers(),
        authorization: 'Bearer e2e-readonly',
      };
      await route.continue({ headers });
    });
    await page.reload();
    await page.locator('#exec-filter-def').fill('burst-log-50k-job');
    await page.getByRole('button', { name: '检索' }).click();
    await page
      .locator('tbody tr', { hasText: burstExec.id })
      .getByRole('button', { name: `查看执行 ${burstExec.id} 详情` })
      .click();
    const readonlyDrawer = page.getByRole('dialog');
    await expect(readonlyDrawer).toBeVisible();
    await expect(readonlyDrawer.getByRole('button', { name: '人工重跑' })).toHaveCount(0);
    await expect(readonlyDrawer.getByRole('button', { name: '取消执行' })).toHaveCount(0);
    await readonlyDrawer.getByRole('tab', { name: '实时日志' }).click();
    await expect(readonlyDrawer).toContainText('缺少日志读取权限');
    expect(readonlySseRequests).toHaveLength(0);
    await readonlyDrawer.getByRole('button', { name: '关闭弹窗' }).click();

    await page.unroute('**/api/v1/**');

    // 7. 验证 WorkerNode 集群健康页与节点详情抽屉（完整已注册 Handler 列表）
    await page.getByRole('link', { name: '集群节点' }).click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/nodes$`));
    const onlineNodeRow = page.locator('tbody tr', { hasText: 'ONLINE' }).first();
    await expect(onlineNodeRow).toBeVisible();
    await onlineNodeRow.click();
    const nodeDrawer = page.getByRole('dialog');
    await expect(nodeDrawer).toBeVisible();
    await expect(nodeDrawer).toContainText('burst-log-50k-job');
    await nodeDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    await expect(nodeDrawer).toBeHidden();

    // 8. 验证运行大盘页按需加载 Apache ECharts 6 趋势图并渲染 canvas
    await page.getByRole('link', { name: '运行大盘' }).click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/overview$`));
    await expect(page.locator('[data-testid="overview-echarts-container"] canvas')).toBeVisible({
      timeout: 15_000,
    });
    expect(loadedScripts.some((u) => /OverviewTrendChart/i.test(u))).toBe(true);
    await page.getByRole('button', { name: '近 7d' }).click();
    await expect(page.getByText('查看趋势数据明细表')).toBeVisible();

    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });
});
