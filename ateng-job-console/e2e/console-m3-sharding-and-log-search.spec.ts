/**
 * 接缝 3 E2E：M3 动态切片控制台进度/分片钻取/续跑与条件「日志检索」视图全链路验收闭环。
 *
 * <p>覆盖：
 * 1. DefinitionsPage 展示与编辑 SHARDING 执行模式（shardMaxConcurrency / shardFailFast /
 *    shardReduceOnPartialFailure），并在 DefinitionRevision 变更历史中校验中文字段级 Diff；
 * 2. 触发真实 DynamicSharding 作业后在 ExecutionsPage 观测 SHARD_PARENT 实时百分比进度条、
 *    各状态分片计数，进入详情抽屉完成分片分页翻页、按状态筛选、钻取单分片 output_json 与实时 SSE 日志；
 * 3. 验证只读主体隐藏「续跑失败分片」按钮，管理员一键触发「续跑失败分片」派生新父实例仅重跑失败分片、
 *    执行 SHARD_REDUCE 汇总并进入 SUCCEEDED（回写父 output_json）；
 * 4. 验证 capabilities.logSearch === true 时侧栏展示「日志检索」，按关键词+级别检索呈现 <mark> 高亮并
 *    点击命中直达对应 JobExecution 实时日志上下文及定位高亮行；
 * 5. 验证 capabilities.logSearch === false 时侧栏自动隐藏「日志检索」且直访路由给出友好降级提示。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { expect, test } from '@playwright/test';

const BASE = '/biz-app/ops-job';

test.describe('控制台 M3 动态切片分片钻取与条件「日志检索」闭环 E2E', () => {
  test('覆盖 SHARDING 定义配置/Diff、分片实时进度/钻取/续跑以及条件日志检索全链路', async ({ page }) => {
    test.setTimeout(90_000);

    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];

    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        consoleErrors.push(msg.text());
      }
    });
    page.on('pageerror', (err) => pageErrors.push(err.message));

    // ===== 旅程 1：DefinitionsPage 配置 SHARDING 治理参数并校验 Revision Diff =====
    await page.goto(`${BASE}/#/definitions`);
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();

    const shardingDefRow = page.locator('tbody tr', { hasText: 'e2e-order-sharding' });
    await expect(shardingDefRow).toBeVisible();
    await expect(shardingDefRow).toContainText('SHARDING · ≤2');

    await shardingDefRow.getByRole('button', { name: '编辑 e2e-order-sharding' }).click();
    const editDrawer = page.getByRole('dialog');
    await expect(editDrawer).toBeVisible();
    await expect(editDrawer.locator('#def-execution-mode')).toHaveValue('SHARDING');
    const shardingFieldset = editDrawer.getByTestId('sharding-config-fieldset');
    await expect(shardingFieldset).toBeVisible();
    await expect(shardingFieldset.locator('#def-shard-max-concurrency')).toHaveValue('2');

    await shardingFieldset.locator('#def-shard-max-concurrency').fill('3');
    await shardingFieldset.locator('#def-shard-fail-fast').check();
    await shardingFieldset.locator('#def-shard-reduce-partial').check();
    await editDrawer.locator('#def-change-reason').fill('调优切片并发上限并演练 Diff');
    await editDrawer.getByRole('button', { name: '保存变更' }).click();
    await expect(editDrawer).toBeHidden();
    await expect(shardingDefRow).toContainText('SHARDING · ≤3');

    // 打开配置修订历史（位于行尾更多操作菜单）验证 3 项切片治理字段的中文 Diff 标签
    await shardingDefRow.getByRole('button', { name: 'e2e-order-sharding 更多操作' }).click();
    await page.getByRole('menuitem', { name: '配置修订历史' }).click();
    const revDrawer = page.getByRole('dialog');
    await expect(revDrawer).toBeVisible();
    await expect(revDrawer).toContainText('分片并发上限 (shardMaxConcurrency)');
    await expect(revDrawer).toContainText('分片失败快速止损 (shardFailFast)');
    await expect(revDrawer).toContainText('部分失败仍执行汇总 (shardReduceOnPartialFailure)');
    await revDrawer.getByRole('button', { name: '关闭弹窗' }).click();

    // 恢复 shardFailFast=false 与 shardReduceOnPartialFailure=false，让后续 6 片完整跑完（4 成功 + 2 失败）
    await shardingDefRow.getByRole('button', { name: '编辑 e2e-order-sharding' }).click();
    const restoreDrawer = page.getByRole('dialog');
    await restoreDrawer.locator('#def-shard-fail-fast').uncheck();
    await restoreDrawer.locator('#def-shard-reduce-partial').uncheck();
    await restoreDrawer.locator('#def-change-reason').fill('恢复非快速止损以便演练分片续跑');
    await restoreDrawer.getByRole('button', { name: '保存变更' }).click();
    await expect(restoreDrawer).toBeHidden();

    // ===== 旅程 2：触发 DynamicSharding、实时进度/分页/状态筛选、单分片钻取与续跑失败分片 =====
    await shardingDefRow.getByRole('button', { name: '触发 e2e-order-sharding' }).click();
    const triggerDialog = page.getByRole('dialog');
    await expect(triggerDialog).toBeVisible();
    await triggerDialog.locator('summary').click();
    await triggerDialog.locator('#trigger-biz-key').fill('e2e-sharding-run-1');
    await triggerDialog.getByRole('button', { name: '确认触发' }).click();
    const triggeredIdEl = triggerDialog.getByTestId('triggered-execution-id');
    await expect(triggeredIdEl).toBeVisible();
    const parentExecId = (await triggeredIdEl.innerText()).trim();
    expect(parentExecId.length).toBeGreaterThan(8);
    await triggerDialog.getByRole('button', { name: '完成' }).click();

    // 跳转到执行历史并按 bizKey 检索父切片实例
    await page.getByRole('link', { name: '执行历史' }).click();
    await expect(page.getByRole('heading', { name: '执行历史' })).toBeVisible();
    await page.locator('#exec-filter-bizkey').fill('e2e-sharding-run-1');
    await page.getByRole('button', { name: '检索' }).click();

    const parentRow = page.locator('tbody tr', { hasText: parentExecId }).first();
    await expect(parentRow).toBeVisible();
    await expect(parentRow).toContainText('切片父');

    // 等待父切片进入终态 FAILED 且进度条收敛至 6/6 (100%，成功 4，失败 2)
    await expect
      .poll(
        async () => {
          await page.getByRole('button', { name: '刷新' }).click();
          return await parentRow.innerText();
        },
        { timeout: 25_000, intervals: [500, 1000] },
      )
      .toContain('FAILED');

    await expect(parentRow.getByTestId('sharding-progress')).toContainText('已完成 6 / 6 分片');
    await expect(parentRow.getByTestId('sharding-progress-percent')).toContainText('100%');
    await expect(parentRow.getByTestId('sharding-progress')).toContainText('成功 4');
    await expect(parentRow.getByTestId('sharding-progress')).toContainText('失败 2');
    await expect(parentRow.getByRole('progressbar')).toBeVisible();

    // 打开 SHARD_PARENT 详情抽屉，演练分页、状态筛选与单分片 output_json / 日志钻取
    await parentRow.getByRole('button', { name: `查看执行 ${parentExecId} 详情` }).click();
    const execDrawer = page.getByRole('dialog');
    await expect(execDrawer).toBeVisible();
    const shardsPanel = execDrawer.getByTestId('sharding-shards-panel');
    await expect(shardsPanel).toBeVisible();
    await expect(shardsPanel.getByTestId('sharding-progress')).toContainText('已完成 6 / 6 分片');

    // 分页：切至每页 5 条 -> 第 1 / 2 页展示 #0..#4，翻页至第 2 / 2 页展示 #5
    await shardsPanel.locator('#shard-page-size').selectOption('5');
    await expect(shardsPanel.getByTestId('sharding-pagination-info')).toContainText('当前筛选共 6 片 · 第 1 / 2 页');
    await expect(shardsPanel.getByTestId('shard-row-0')).toBeVisible();
    await expect(shardsPanel.getByTestId('shard-row-5')).toHaveCount(0);
    await shardsPanel.getByRole('button', { name: '下一页' }).click();
    await expect(shardsPanel.getByTestId('sharding-pagination-info')).toContainText('当前筛选共 6 片 · 第 2 / 2 页');
    await expect(shardsPanel.getByTestId('shard-row-5')).toBeVisible();

    // 状态筛选：仅看 FAILED 分片（#2、#4）
    await shardsPanel.locator('#shard-status-filter').selectOption('FAILED');
    await expect(shardsPanel.getByTestId('sharding-pagination-info')).toContainText('当前筛选共 2 片');
    await expect(shardsPanel.getByTestId('shard-row-2')).toContainText('上游对账超时');
    await expect(shardsPanel.getByTestId('shard-row-4')).toContainText('上游对账超时');
    await expect(shardsPanel.getByTestId('shard-row-0')).toHaveCount(0);

    // 切至 SUCCEEDED 分片并钻取分片 #0 的 output_json 与实时 SSE 日志
    await shardsPanel.locator('#shard-status-filter').selectOption('SUCCEEDED');
    await expect(shardsPanel.getByTestId('sharding-pagination-info')).toContainText('当前筛选共 4 片');
    await expect(shardsPanel.getByTestId('shard-row-0')).toContainText('output_json');
    await shardsPanel.getByRole('button', { name: '查看分片 #0 详情与输出' }).click();

    await expect(execDrawer).toContainText('SHARD_TASK · 索引 0 / 共 6 片');
    // SHARD_TASK 内部阶段不可直接单实例重跑，应隐藏「人工重跑」入口
    await expect(execDrawer.getByRole('button', { name: '人工重跑' })).toHaveCount(0);
    const shardOutputBox = execDrawer.getByTestId('execution-output-json');
    await expect(shardOutputBox).toBeVisible();
    await expect(shardOutputBox).toContainText('"region": "cn-east"');
    await expect(shardOutputBox).toContainText('"reconciledCount": 100');

    await execDrawer.getByRole('tab', { name: '实时日志' }).click();
    await expect(execDrawer).toContainText('E2E_SHARD_DONE 分片 #0 区域 cn-east 对账完成', {
      timeout: 15_000,
    });

    // 返回父切片实例
    await execDrawer.getByRole('button', { name: '返回父切片实例' }).click();
    await expect(execDrawer.getByTestId('sharding-shards-panel')).toBeVisible();

    // 验证缺少 ateng-job:execution:trigger 的只读主体严格隐藏「续跑失败分片」按钮
    await page.route('**/api/v1/**', async (route) => {
      await route.continue({
        headers: { ...route.request().headers(), authorization: 'Bearer e2e-readonly' },
      });
    });
    await page.goto(`${BASE}/#/executions?executionId=${encodeURIComponent(parentExecId)}`);
    await page.reload();
    const roDrawer = page.getByRole('dialog');
    await expect(roDrawer.getByTestId('sharding-shards-panel')).toBeVisible();
    await expect(roDrawer.getByTestId('resume-failed-shards-btn')).toHaveCount(0);
    await page.unroute('**/api/v1/**');

    // 恢复管理员权限并一键触发「续跑失败分片」-> 派生新父实例仅重跑 #2、#4 并完成 SHARD_REDUCE
    await page.goto(`${BASE}/#/executions?executionId=${encodeURIComponent(parentExecId)}`);
    await page.reload();
    const adminDrawer = page.getByRole('dialog');
    const resumeBtn = adminDrawer.getByTestId('resume-failed-shards-btn');
    await expect(resumeBtn).toBeVisible();

    const [resumeResp] = await Promise.all([
      page.waitForResponse((res) => res.url().includes('/resume-failed-shards')),
      resumeBtn.click(),
    ]);
    expect(resumeResp.status()).toBe(201);

    // 新派生父实例应带「溯源原父实例」入口，并最终收敛为 SUCCEEDED 且携带 Reduce 汇总 output_json
    await expect(adminDrawer.getByRole('button', { name: '溯源原父实例' })).toBeVisible();
    await expect(adminDrawer).toContainText('SUCCEEDED 成功', { timeout: 25_000 });
    await expect(adminDrawer.getByTestId('sharding-progress')).toContainText('已完成 6 / 6 分片');
    await expect(adminDrawer.getByTestId('sharding-progress')).toContainText('成功 6');
    await expect(adminDrawer.getByTestId('sharding-progress')).toContainText('失败 0');
    await expect(adminDrawer.getByTestId('execution-output-json')).toContainText('"totalReconciled": 2100');
    await adminDrawer.getByRole('button', { name: '关闭弹窗' }).click();

    // ===== 旅程 3：capabilities.logSearch === true 时条件「日志检索」、高亮与直达上下文 =====
    const logSearchNavLink = page.getByRole('link', { name: '日志检索' });
    await expect(logSearchNavLink).toBeVisible();
    await logSearchNavLink.click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/log-search$`));
    await expect(page.getByRole('heading', { name: '日志检索' })).toBeVisible();

    await page.locator('#log-search-keyword').fill('E2E_SHARD_FAIL_MARKER');
    await page.locator('#log-search-level').selectOption('ERROR');
    await page.getByRole('button', { name: '检索日志' }).click();

    const firstHitRow = page.getByTestId('log-search-hit-row').first();
    await expect(firstHitRow).toBeVisible();
    await expect(firstHitRow).toContainText('e2e-order-sharding');
    await expect(firstHitRow.locator('mark').first()).toHaveText('E2E_SHARD_FAIL_MARKER');

    // 点击命中行直达目标分片执行实例的实时日志上下文并高亮定位目标行
    await firstHitRow.click();
    await expect(page).toHaveURL(/#\/executions\?.*executionId=.*tab=logs.*seq=/);
    const jumpedDrawer = page.getByRole('dialog');
    await expect(jumpedDrawer).toBeVisible();
    await expect(jumpedDrawer.getByTestId('log-highlight-indicator')).toBeVisible();
    await expect(jumpedDrawer.locator('[data-highlighted="true"]')).toContainText('E2E_SHARD_FAIL_MARKER', {
      timeout: 15_000,
    });
    await jumpedDrawer.getByRole('button', { name: '关闭弹窗' }).click();

    // ===== 旅程 4：capabilities.logSearch === false 时自动隐藏侧栏菜单并降级提示 =====
    await page.route('**/api/v1/bootstrap*', async (route) => {
      const response = await route.fetch();
      const json = (await response.json()) as Record<string, unknown>;
      const prevCaps = (json.capabilities as Record<string, unknown> | undefined) ?? {};
      await route.fulfill({
        response,
        contentType: 'application/json',
        body: JSON.stringify({
          ...json,
          capabilities: {
            ...prevCaps,
            logSearch: false,
          },
        }),
      });
    });

    await page.goto(`${BASE}/#/definitions`);
    await page.reload();
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();
    await expect(page.getByRole('link', { name: '日志检索' })).toHaveCount(0);

    await page.goto(`${BASE}/#/log-search`);
    await expect(page.getByTestId('log-search-unavailable')).toBeVisible();
    await page.unroute('**/api/v1/bootstrap*');

    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });
});
