/**
 * 接缝 3 E2E：M2 治理增量视图全链路验收闭环。
 *
 * <p>覆盖：
 * 1. ExclusionCalendar CRUD、global 公共域普通租户只读隔离、年度节假日 JSON 导出与导入、
 *    409 CALENDAR_IN_USE 删除引用保护，以及 Cron 预览联动排除窗口生效；
 * 2. 新建 ateng.http (HttpJob) 定义（结构化 HTTP 配置与确定性 JSONPath 断言表单 ↔ 原始 JSON 切换、
 *    ${ENV_VAR} 安全提示）以及 CLUSTER / BROADCAST 执行模式切换；
 * 3. 编辑定义后查看「变更历史」DefinitionRevision 时间轴与字段级 Diff 高亮，执行一键追加式回滚恢复配置，
 *    并验证只读主体仅可查看审计历史且隐藏回滚入口；
 * 4. BROADCAST_PARENT 进度条与子执行列表（点击跳转子执行实时 SSE 日志、对离线失败节点定向重跑触发
 *    409 TARGET_NODE_OFFLINE 清晰反馈、对在线节点定向重跑成功派生新实例）；
 * 5. WorkerNode 集群节点页区分 DIRECT_JDBC（嵌入式直连）与 HTTP_PULL（跨库长轮询）接入模式标签与筛选。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';

const BASE = '/biz-app/ops-job';

test.describe('控制台 M2 治理视图（排除日历、HttpJob、版本回滚、广播执行与节点接入模式）E2E', () => {
  test('覆盖 M2 全部 5 大治理与可观测端到端旅程', async ({ page }) => {
    test.setTimeout(90_000);

    const consoleErrors: string[] = [];
    const expectedConflictLogs: string[] = [];
    const pageErrors: string[] = [];

    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        const text = msg.text();
        // 主动演练 409 CALENDAR_IN_USE 与 409 TARGET_NODE_OFFLINE 时浏览器会输出对应 409 网络日志
        if (/409 \(Conflict\)|status of 409\b/.test(text)) {
          expectedConflictLogs.push(text);
        } else {
          consoleErrors.push(text);
        }
      }
    });
    page.on('pageerror', (err) => pageErrors.push(err.message));

    // ===== 旅程 1：ExclusionCalendar CRUD、JSON 导出/导入、global 只读隔离与 Cron 预览联动 =====
    await page.goto(`${BASE}/#/calendars`);
    await expect(page.getByRole('heading', { name: '排除日历' })).toBeVisible();

    const globalCalRow = page.locator('tbody tr', { hasText: 'global-cn-holidays' });
    await expect(globalCalRow).toBeVisible();
    await expect(globalCalRow).toContainText('global 公共');

    // 新建排除日历（屏蔽每日 00:00:00 ~ 12:00:00，以便 Cron 每小时预览可确定性验证排除结果）
    await page.getByRole('button', { name: '新建日历' }).click();
    const calDrawer = page.getByRole('dialog');
    await expect(calDrawer).toBeVisible();
    await calDrawer.locator('#cal-key').fill('e2e-morning-block');
    await calDrawer.locator('#cal-display-name').fill('上午维护封窗');
    await calDrawer.locator('#cal-zone-id').fill('Asia/Shanghai');
    await calDrawer.locator('#cal-add-date').fill('2026-12-31');
    await calDrawer.getByRole('button', { name: '添加单日' }).click();
    await expect(calDrawer).toContainText('2026-12-31');
    await calDrawer.getByRole('button', { name: '添加时段' }).click();
    await calDrawer.getByLabel('第 1 条每日时段开始时刻').fill('00:00:00');
    await calDrawer.getByLabel('第 1 条每日时段结束时刻').fill('12:00:00');
    await calDrawer.getByRole('button', { name: '创建日历' }).click();
    await expect(calDrawer).toBeHidden();

    const createdCalRow = page.locator('tbody tr', { hasText: 'e2e-morning-block' });
    await expect(createdCalRow).toBeVisible();
    await expect(createdCalRow).toContainText('1 个日期 · 1 个时段');

    // 编辑排除日历（PUT /calendars/{key}）：补充精确封窗区间并验证乐观锁版本递增为 v1
    await createdCalRow.getByRole('button', { name: '编辑日历 e2e-morning-block' }).click();
    const editCalDrawer = page.getByRole('dialog');
    await expect(editCalDrawer).toBeVisible();
    await editCalDrawer.locator('#cal-display-name').fill('上午维护封窗-已更新');
    await editCalDrawer.getByRole('button', { name: '添加区间' }).click();
    await editCalDrawer.getByLabel('第 1 条排除区间开始时间').fill('2027-02-01T00:00:00');
    await editCalDrawer.getByLabel('第 1 条排除区间结束时间').fill('2027-02-02T00:00:00');
    await editCalDrawer.getByRole('button', { name: '保存变更' }).click();
    await expect(editCalDrawer).toBeHidden();
    await expect(createdCalRow).toContainText('上午维护封窗-已更新');
    await expect(createdCalRow).toContainText('1 个日期 · 1 个区间 · 1 个时段');
    await expect(createdCalRow).toContainText('v1');

    // 导出 JSON 并校验导出内容
    const [exportDownload] = await Promise.all([
      page.waitForEvent('download'),
      createdCalRow.getByRole('button', { name: '导出日历 e2e-morning-block' }).click(),
    ]);
    expect(exportDownload.suggestedFilename()).toBe('ateng-job-calendar-e2e-morning-block.json');
    const exportedPath = await exportDownload.path();
    expect(exportedPath).toBeTruthy();
    const exportedText = await readFile(exportedPath!, 'utf8');
    expect(exportedText).toContain('e2e-morning-block');
    expect(exportedText).toContain('2026-12-31');

    // 批量导入 JSON
    await page.getByRole('button', { name: '批量导入' }).click();
    const importDialog = page.getByRole('dialog');
    await expect(importDialog).toBeVisible();
    await importDialog.locator('#cal-import-json').fill(
      JSON.stringify({
        formatVersion: '1.0',
        calendars: [
          {
            calendarKey: 'e2e-imported-holidays',
            displayName: 'E2E 批量导入节假日',
            zoneId: 'Asia/Shanghai',
            rules: {
              excludedDates: ['2027-01-01'],
              excludedDaysOfWeek: ['SATURDAY', 'SUNDAY'],
            },
          },
        ],
      }),
    );
    await expect(importDialog).toContainText('预校验通过，待导入 1 条日历');
    await importDialog.getByRole('button', { name: '确认导入' }).click();
    await expect(importDialog).toBeHidden();
    await expect(page.locator('tbody tr', { hasText: 'e2e-imported-holidays' })).toBeVisible();

    // 在任务定义编辑抽屉中绑定 e2e-morning-block 并验证 Cron 预览确实跳过 00:00~11:59
    await page.getByRole('link', { name: '任务定义' }).click();
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();

    const orderRow = page.locator('tbody tr', { hasText: 'order-dispatch' });
    await orderRow.getByRole('button', { name: '编辑 order-dispatch' }).click();
    const defDrawer = page.getByRole('dialog');
    await defDrawer.locator('#def-cron').fill('0 0 * * * *');
    await defDrawer.locator('#def-zone-id').fill('Asia/Shanghai');
    await defDrawer.locator('#def-calendar-key').selectOption('e2e-morning-block');

    const cronPanel = defDrawer.getByTestId('cron-preview-panel');
    await expect(cronPanel).toContainText('已排除：e2e-morning-block');
    const previewRows = cronPanel.locator('ol li');
    await expect(previewRows).toHaveCount(5);
    await expect(previewRows.first()).toContainText(/(?:^|\s|T)(?:1[2-9]|2[0-3]):\d{2}:\d{2}/);
    const previewTexts = await previewRows.allInnerTexts();
    for (const line of previewTexts) {
      const hourMatch = line.match(/(?:^|\s|T)(\d{2}):\d{2}:\d{2}/);
      expect(hourMatch).not.toBeNull();
      expect(Number(hourMatch![1])).toBeGreaterThanOrEqual(12);
    }

    await defDrawer.getByRole('button', { name: '保存变更' }).click();
    await expect(defDrawer).toBeHidden();
    await expect(orderRow).toContainText('e2e-morning-block');

    // 返回排除日历页：删除在用日历触发真实 409 CALENDAR_IN_USE；删除未引用日历成功
    await page.getByRole('link', { name: '排除日历' }).click();
    await expect(page.locator('tbody tr', { hasText: 'e2e-morning-block' })).toContainText('1 个定义');
    await page
      .locator('tbody tr', { hasText: 'e2e-morning-block' })
      .getByRole('button', { name: '删除日历 e2e-morning-block' })
      .click();
    const delInUseDialog = page.getByRole('dialog');
    await delInUseDialog.getByRole('button', { name: '确认删除' }).click();
    await expect(delInUseDialog.getByRole('alert')).toContainText('CALENDAR_IN_USE');
    await delInUseDialog.getByRole('button', { name: '取消' }).click();

    await page
      .locator('tbody tr', { hasText: 'e2e-imported-holidays' })
      .getByRole('button', { name: '删除日历 e2e-imported-holidays' })
      .click();
    await page.getByRole('dialog').getByRole('button', { name: '确认删除' }).click();
    await expect(page.locator('tbody tr', { hasText: 'e2e-imported-holidays' })).toHaveCount(0);

    // 验证非 TENANT_ADMIN 普通编排员查看 global 日历为只读且无编辑/删除按钮
    await page.route('**/api/v1/**', async (route) => {
      await route.continue({
        headers: { ...route.request().headers(), authorization: 'Bearer e2e-tenant-writer' },
      });
    });
    await page.reload();
    const roGlobalRow = page.locator('tbody tr', { hasText: 'global-cn-holidays' });
    await expect(roGlobalRow).toContainText('只读');
    await expect(roGlobalRow.getByRole('button', { name: /编辑日历/ })).toHaveCount(0);
    await expect(roGlobalRow.getByRole('button', { name: /删除日历/ })).toHaveCount(0);
    await expect(
      page.locator('tbody tr', { hasText: 'e2e-morning-block' }).getByRole('button', { name: /编辑日历/ }),
    ).toBeVisible();
    await page.unroute('**/api/v1/**');

    // ===== 旅程 2 & 3：新建 ateng.http 定义、CLUSTER/BROADCAST 切换、变更历史 Diff 与一键回滚 =====
    await page.goto(`${BASE}/#/definitions`);
    await page.reload();
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();

    await page.getByRole('button', { name: '新建定义' }).click();
    const createDrawer = page.getByRole('dialog');
    await createDrawer.locator('#def-key').fill('e2e-http-probe');
    await createDrawer.locator('#def-display-name').fill('HTTP 巡检探测');
    await createDrawer.locator('#def-handler').fill('ateng.http');
    await createDrawer.locator('#def-execution-mode').selectOption('BROADCAST');
    await createDrawer.locator('#def-trigger-type').selectOption('MANUAL');

    const httpEditor = createDrawer.getByTestId('http-job-editor');
    await expect(httpEditor).toBeVisible();
    await expect(httpEditor).toContainText('${ENV_VAR}');

    await httpEditor.locator('#http-method').selectOption('POST');
    await httpEditor.locator('#http-url').fill('http://127.0.0.1:18088/biz-app/ops-job/api/v1/bootstrap');
    await httpEditor.getByRole('button', { name: '添加 Header' }).click();
    await httpEditor.getByLabel('请求头名称 1').fill('Authorization');
    await httpEditor.getByLabel('请求头值 1').fill('Bearer hardcoded-plain-token');
    await expect(httpEditor.getByRole('alert')).toContainText('疑似包含明文凭证');

    await httpEditor.getByLabel('请求头值 1').fill('Bearer ${E2E_HTTP_TOKEN}');
    await expect(httpEditor.getByRole('alert')).toHaveCount(0);

    await httpEditor.getByRole('button', { name: '添加断言' }).click();
    await httpEditor.getByLabel('断言路径 1').fill('$.version');
    await httpEditor.getByLabel('断言操作符 1').selectOption('notNull');

    // 切换原始 JSON 校验序列化正确，并在原始 JSON 反向调整 expectedStatusMax 与 maxRedirects 后切回表单验证同步
    await httpEditor.getByRole('tab', { name: '原始 JSON' }).click();
    const rawJsonInput = httpEditor.locator('#http-raw-json');
    await expect(rawJsonInput).toHaveValue(/\$\{E2E_HTTP_TOKEN\}/);
    await expect(rawJsonInput).toHaveValue(/"notNull"/);
    const currentRawJson = await rawJsonInput.inputValue();
    const mutatedJsonObj = JSON.parse(currentRawJson) as Record<string, unknown>;
    mutatedJsonObj.expectedStatusMax = 204;
    mutatedJsonObj.maxRedirects = 2;
    await rawJsonInput.fill(JSON.stringify(mutatedJsonObj, null, 2));

    await httpEditor.getByRole('tab', { name: 'HTTP 结构化表单' }).click();
    await expect(httpEditor.locator('#http-url')).toHaveValue(/\/bootstrap$/);
    await expect(httpEditor.locator('#http-status-max')).toHaveValue('204');
    await expect(httpEditor.locator('#http-max-redirects')).toHaveValue('2');

    await createDrawer.locator('#def-change-reason').fill('初始化 HTTP 广播巡检任务');
    await createDrawer.getByRole('button', { name: '创建定义' }).click();
    await expect(createDrawer).toBeHidden();

    const httpRow = page.locator('tbody tr', { hasText: 'e2e-http-probe' });
    await expect(httpRow).toBeVisible();
    await expect(httpRow).toContainText('BROADCAST');
    await expect(httpRow).toContainText('HttpJob');

    // 编辑定义：将 executionMode 从 BROADCAST 切回 CLUSTER 并修改展示名
    await httpRow.getByRole('button', { name: '编辑 e2e-http-probe' }).click();
    const editHttpDrawer = page.getByRole('dialog');
    await editHttpDrawer.locator('#def-display-name').fill('HTTP 巡检探测-单节点版');
    await editHttpDrawer.locator('#def-execution-mode').selectOption('CLUSTER');
    await editHttpDrawer.locator('#def-change-reason').fill('临时切换为集群单节点模式');
    await editHttpDrawer.getByRole('button', { name: '保存变更' }).click();
    await expect(editHttpDrawer).toBeHidden();
    await expect(httpRow).toContainText('HTTP 巡检探测-单节点版');
    await expect(httpRow).not.toContainText('BROADCAST');

    // 打开「配置修订历史」（位于行尾更多操作菜单）查看字段级 Diff 并一键回滚至 #1 恢复 BROADCAST 配置
    await httpRow.getByRole('button', { name: 'e2e-http-probe 更多操作' }).click();
    await page.getByRole('menuitem', { name: '配置修订历史' }).click();
    const revDrawer = page.getByRole('dialog');
    await expect(revDrawer).toBeVisible();
    const rev2 = revDrawer.getByTestId('revision-item-2');
    await expect(rev2).toContainText('临时切换为集群单节点模式');
    await expect(revDrawer.getByTestId('revision-diff-2-executionMode')).toContainText('BROADCAST');
    await expect(revDrawer.getByTestId('revision-diff-2-executionMode')).toContainText('CLUSTER');

    await revDrawer.getByRole('button', { name: '回滚至版本 #1' }).click();
    await revDrawer.locator('#rollback-reason-1').fill('确认恢复全节点广播巡检');
    await revDrawer.getByRole('button', { name: '确认回滚' }).click();

    await expect(revDrawer.getByTestId('revision-item-3')).toContainText('回滚 ROLLBACK');
    await expect(revDrawer.getByTestId('revision-item-3')).toContainText('回滚自 #1');
    await revDrawer.getByRole('button', { name: '关闭弹窗' }).click();

    await expect(httpRow).toContainText('HTTP 巡检探测');
    await expect(httpRow).toContainText('BROADCAST');

    // 只读主体可查看修订历史但严格隐藏回滚按钮
    await page.route('**/api/v1/**', async (route) => {
      await route.continue({
        headers: { ...route.request().headers(), authorization: 'Bearer e2e-readonly' },
      });
    });
    await page.reload();
    await page.locator('tbody tr', { hasText: 'e2e-http-probe' }).getByRole('button', { name: 'e2e-http-probe 更多操作' }).click();
    await page.getByRole('menuitem', { name: '配置修订历史' }).click();
    const roRevDrawer = page.getByRole('dialog');
    await expect(roRevDrawer.getByTestId('revision-timeline')).toBeVisible();
    await expect(roRevDrawer.getByRole('button', { name: /回滚至版本/ })).toHaveCount(0);
    await roRevDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    await page.unroute('**/api/v1/**');

    // ===== 旅程 4：BROADCAST_PARENT 进度条、子执行日志跳转与单节点定向重跑 / 409 TARGET_NODE_OFFLINE =====
    await page.goto(`${BASE}/#/executions`);
    await page.reload();
    await expect(page.getByRole('heading', { name: '执行历史' })).toBeVisible();

    await page.locator('#exec-filter-bizkey').fill('e2e-broadcast-partial');
    await page.getByRole('button', { name: '检索' }).click();

    const parentRow = page.locator('tbody tr', { hasText: 'remote-cache-sync' }).first();
    await expect(parentRow).toBeVisible();
    await expect(parentRow).toContainText('广播父');
    await expect(parentRow.getByTestId('broadcast-progress')).toContainText('已完成 2 / 2 节点');
    await expect(parentRow.locator('progress')).toBeVisible();

    await parentRow.getByRole('button', { name: /详情/ }).click();
    const execDrawer = page.getByRole('dialog');
    await expect(execDrawer).toBeVisible();
    const childrenPanel = execDrawer.getByTestId('broadcast-children-panel');
    await expect(childrenPanel).toBeVisible();
    await expect(childrenPanel.getByTestId('broadcast-child-row-remote-http-node-1')).toContainText('SUCCEEDED');
    await expect(childrenPanel.getByTestId('broadcast-child-row-remote-http-node-2')).toContainText('FAILED');

    // 跳转到在线成功子节点的实时 SSE 日志流
    await childrenPanel.getByRole('button', { name: '查看节点 remote-http-node-1 实时日志' }).click();
    await expect(execDrawer).toContainText('BROADCAST_CHILD · remote-http-node-1');
    await expect(execDrawer).toContainText('E2E 广播子节点 remote-http-node-1 缓存刷新成功', {
      timeout: 15_000,
    });

    // 返回广播父实例并对已离线失败节点 remote-http-node-2 执行定向重跑 -> 触发真实 409 TARGET_NODE_OFFLINE
    await execDrawer.getByRole('button', { name: '返回父广播实例' }).click();
    await expect(execDrawer.getByTestId('broadcast-children-panel')).toBeVisible();
    await execDrawer.getByRole('button', { name: '定向重跑节点 remote-http-node-2' }).click();
    await expect(execDrawer.getByTestId('broadcast-rerun-error')).toContainText('TARGET_NODE_OFFLINE');

    // 对在线节点 remote-http-node-1 执行单节点定向重跑 -> 成功派生新实例（201）
    const [childRerunResp] = await Promise.all([
      page.waitForResponse((res) => res.url().includes('/rerun')),
      execDrawer.getByRole('button', { name: '定向重跑节点 remote-http-node-1' }).click(),
    ]);
    expect(childRerunResp.status()).toBe(201);
    await expect(execDrawer).toContainText('RERUN');
    await execDrawer.getByRole('button', { name: '关闭弹窗' }).click();

    // ===== 旅程 5：WorkerNode 集群节点页区分 DIRECT_JDBC 与 HTTP_PULL 接入模式 =====
    await page.getByRole('link', { name: '集群节点' }).click();
    await expect(page).toHaveURL(new RegExp(`${BASE}/#/nodes$`));
    await expect(page.locator('tbody')).toContainText('DIRECT_JDBC · 嵌入式直连');
    await expect(page.locator('tbody')).toContainText('HTTP_PULL · 跨库长轮询');

    await page.locator('#node-filter-transport').selectOption('HTTP_PULL');
    await expect(page.locator('tbody')).toContainText('remote-http-node-1');
    await expect(page.locator('tbody')).not.toContainText('DIRECT_JDBC');

    expect(expectedConflictLogs.length).toBeGreaterThanOrEqual(2);
    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });
});
