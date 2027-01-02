/**
 * 接缝 3 E2E：M3 控制台「工作流编排（WorkflowsPage）」@xyflow/react 懒加载画布、自动布局、
 * 修订回滚、实时 7 态运行追踪、TASK SSE 日志/output_json 钻取与一键「断点续跑」闭环，
 * 并同时验收暗色主题与免登 iframe 嵌入态零视觉裁切。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { createServer, type Server } from 'node:http';
import { expect, test, type Locator, type Page } from '@playwright/test';

const BACKEND_PORT = process.env.E2E_PORT ?? '18088';
const BACKEND_ORIGIN = `http://127.0.0.1:${BACKEND_PORT}`;
const BASE = '/biz-app/ops-job';
const CONSOLE_URL = `${BACKEND_ORIGIN}${BASE}/`;
const ALLOWED_HOST_PORT = 18089;
const ALLOWED_HOST_ORIGIN = `http://127.0.0.1:${ALLOWED_HOST_PORT}`;

const EMBED_WORKFLOWS_HOST_HTML = `<!doctype html>
<html lang="zh-CN">
  <head>
    <meta charset="UTF-8" />
    <link rel="icon" href="data:," />
    <title>嵌入态工作流编排宿主</title>
    <style>html,body,#mount{margin:0;height:100vh;width:100vw;overflow:hidden;}</style>
  </head>
  <body>
    <div id="mount"></div>
    <script src="${CONSOLE_URL}embed-sdk.js"></script>
    <script>
      (() => {
        window.AtengJobEmbed.mount({
          container: document.getElementById('mount'),
          consoleUrl: ${JSON.stringify(CONSOLE_URL)},
          theme: 'dark',
          sidebar: 'hidden',
          initialPath: '/workflows',
          getAccessToken: async () => ({
            accessToken: 'e2e-refreshed-admin',
            expiresAt: Date.now() + 600_000,
          }),
        });
      })();
    </script>
  </body>
</html>`;

function startEmbedHostServer(): Promise<Server> {
  return new Promise((resolve, reject) => {
    const server = createServer((req, res) => {
      const path = (req.url ?? '/').split('?')[0];
      if (path === '/favicon.ico') {
        res.writeHead(204);
        res.end();
        return;
      }
      if (path === '/embed-workflows') {
        res.writeHead(200, { 'Content-Type': 'text/html;charset=UTF-8' });
        res.end(EMBED_WORKFLOWS_HOST_HTML);
        return;
      }
      res.writeHead(404, { 'Content-Type': 'text/plain;charset=UTF-8' });
      res.end('Not Found');
    });
    server.on('error', reject);
    server.listen(ALLOWED_HOST_PORT, '127.0.0.1', () => resolve(server));
  });
}

function closeServer(server: Server | undefined): Promise<void> {
  if (!server) return Promise.resolve();
  return new Promise((resolve) => server.close(() => resolve()));
}

/**
 * 在右侧节点属性检查器中重命名当前选中节点 ID 并失去焦点触发同步。
 */
async function renameSelectedNode(editor: Locator, newId: string, displayName: string): Promise<void> {
  const idInput = editor.locator('#wf-node-id');
  await expect(idInput).toBeVisible();
  await idInput.fill(newId);
  await idInput.blur();
  await expect(editor.locator(`#wf-node-id`)).toHaveValue(newId);
  await editor.locator('#wf-node-name').fill(displayName);
}

/**
 * 在右侧节点属性检查器中为当前选中节点添加一条出边连线。
 */
async function connectOutgoingEdge(editor: Locator, targetNodeId: string): Promise<void> {
  const targetSelect = editor.getByLabel('选择要连线的下游节点');
  await expect(targetSelect).toBeVisible();
  await targetSelect.selectOption(targetNodeId);
  await editor.getByRole('button', { name: '连线', exact: true }).click();
}

/**
 * 居中画布并选中指定 ID 的自定义节点，同时校验右侧检查器已切换至目标节点。
 */
async function selectCanvasNode(container: Locator, nodeId: string): Promise<void> {
  const fitBtn = container.getByRole('button', { name: '适应画布视口' });
  if (await fitBtn.isVisible()) {
    await fitBtn.click();
    // 预留超过 fitView 过渡时长（200ms）的缓冲窗口，避免 CI 软件渲染期间点击落入缩放动画帧
    await container.page().waitForTimeout(360);
  }
  const node = container.getByTestId(`workflow-node-${nodeId}`);
  await expect(node).toBeVisible();
  await node.click();
  await expect(container.locator('#wf-node-id')).toHaveValue(nodeId);
}

/**
 * 校验视口无横向溢出且画布拥有健康的可视尺寸（无折叠或裁切）。
 */
async function assertCanvasNotClipped(pageOrFrame: Page | import('@playwright/test').Frame, canvas: Locator): Promise<void> {
  await expect(canvas).toBeVisible();
  const box = await canvas.boundingBox();
  expect(box).not.toBeNull();
  expect(box!.width).toBeGreaterThanOrEqual(320);
  expect(box!.height).toBeGreaterThanOrEqual(300);

  const overflow = await pageOrFrame.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth,
  }));
  expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.clientWidth + 2);
}

test.describe('控制台 M3 工作流编排（@xyflow/react 懒加载、自动布局与断点续跑）E2E', () => {
  let embedHostServer: Server;

  test.beforeAll(async () => {
    embedHostServer = await startEmbedHostServer();
  });

  test.afterAll(async () => {
    await closeServer(embedHostServer);
  });

  test('覆盖零首屏加载、懒加载画布编排、防环与自动排版、修订回滚、7 态运行追踪、SSE 日志钻取、断点续跑及暗色与嵌入态校验', async ({
    page,
  }) => {
    test.setTimeout(120_000);
    await page.setViewportSize({ width: 1440, height: 900 });

    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];
    const loadedAssetUrls: string[] = [];

    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        consoleErrors.push(msg.text());
      }
    });
    page.on('pageerror', (err) => pageErrors.push(err.message));
    page.on('response', (res) => {
      const url = res.url();
      if (url.includes('/assets/') && res.status() < 400) {
        loadedAssetUrls.push(url);
      }
    });

    // ===== 旅程 1：验证默认首屏（任务定义页）零 @xyflow/react chunk 请求，进入画布才按需懒加载 =====
    await page.goto(`${BASE}/#/definitions`);
    await expect(page.getByRole('heading', { name: '任务定义' })).toBeVisible();
    await page.waitForTimeout(300);

    expect(
      loadedAssetUrls.some((url) => /WorkflowDagCanvas/i.test(url)),
      `默认首屏不应加载 WorkflowDagCanvas 懒加载分块，实际已加载: ${loadedAssetUrls.join(', ')}`,
    ).toBe(false);

    // 通过侧边栏导航至「工作流编排」
    await page.getByRole('link', { name: '工作流编排' }).click();
    await expect(page.getByRole('heading', { name: '工作流编排' })).toBeVisible();

    // ===== 旅程 2：新建工作流、拖拽/添加 5 节点、条件分支、环路告警、自动排版、服务端预检与保存 =====
    await page.getByRole('button', { name: '新建工作流', exact: true }).click();
    const editor = page.getByRole('dialog');
    await expect(editor).toBeVisible();

    // 等待按需懒加载的 @xyflow/react 画布挂载完成，并断言独立异步 JS + CSS chunk 已被拉取
    const editorCanvas = editor.getByTestId('workflow-dag-canvas');
    await expect(editorCanvas).toBeVisible({ timeout: 15_000 });
    expect(loadedAssetUrls.some((url) => /WorkflowDagCanvas.*\.js$/i.test(url))).toBe(true);
    expect(loadedAssetUrls.some((url) => /WorkflowDagCanvas.*\.css$/i.test(url))).toBe(true);

    // 填写工作流元数据
    await editor.locator('#wf-key').fill('e2e-order-wf');
    await editor.locator('#wf-display-name').fill('E2E 订单履约工作流');
    await editor.locator('#wf-reason').fill('初始创建菱形条件编排');

    // 1) 通过真实 HTML5 拖拽从面板拖放添加首个 TASK 节点（prepare）
    const taskPalette = editor.getByTestId('palette-add-task');
    await taskPalette.dragTo(editorCanvas, {
      targetPosition: { x: 180, y: 140 },
    });
    await expect(editor.locator('#wf-node-id')).toBeVisible();
    await renameSelectedNode(editor, 'prepare', '订单预处理');
    await editor.locator('#wf-task-def-key').selectOption('wf-step-prepare');
    // 校验 DTO Schema 表单自动激活，并切换至 JSON 模板写入 ${workflow.input.orderNo} 声明式上下文变量
    await expect(editor.getByRole('tab', { name: 'DTO 表单' })).toBeEnabled();
    await editor.getByRole('tab', { name: 'JSON 模板' }).click();
    await editor
      .getByLabel('TASK 节点 JSON 入参模板')
      .fill('{"orderNo":"${workflow.input.orderNo}"}');

    // 2) 添加 CONDITION 节点（route）
    await editor.getByTestId('palette-add-condition').click();
    await renameSelectedNode(editor, 'route', 'VIP 等级路由');

    // 3) 添加 TASK 节点（vip_ship）
    await editor.getByTestId('palette-add-task').click();
    await renameSelectedNode(editor, 'vip_ship', 'VIP 履约发货');
    await editor.locator('#wf-task-def-key').selectOption('wf-step-vip-ship');
    await editor.getByRole('tab', { name: 'JSON 模板' }).click();
    await editor
      .getByLabel('TASK 节点 JSON 入参模板')
      .fill('{"orderNo":"${workflow.input.orderNo}","tier":"${nodes.prepare.output.tier}"}');

    // 4) 添加 TASK 节点（std_ship）
    await editor.getByTestId('palette-add-task').click();
    await renameSelectedNode(editor, 'std_ship', '普通履约发货');
    await editor.locator('#wf-task-def-key').selectOption('wf-step-standard-ship');

    // 5) 添加汇聚 TASK 节点（notify，策略 ALL_ACTIVE_SUCCESS）
    await editor.getByTestId('palette-add-task').click();
    await renameSelectedNode(editor, 'notify', '履约结果通知');
    await editor.locator('#wf-task-def-key').selectOption('wf-step-notify');
    await editor.locator('#wf-node-join-policy').selectOption('ALL_ACTIVE_SUCCESS');

    // 建立菱形拓扑边：prepare -> route -> (vip_ship | std_ship) -> notify
    await selectCanvasNode(editor, 'prepare');
    await connectOutgoingEdge(editor, 'route');

    await selectCanvasNode(editor, 'route');
    // 连线 route -> vip_ship（自动生成分支 #1），将分支 #1 配置为 $.nodes.prepare.output.tier == VIP
    await connectOutgoingEdge(editor, 'vip_ship');
    const branch0 = editor.getByTestId('condition-branch-0');
    await expect(branch0).toBeVisible();
    await branch0.getByLabel('分支 1 名称').fill('VIP 通道');
    await branch0.getByLabel('条件路径 1').fill('$.nodes.prepare.output.tier');
    await branch0.getByLabel('条件算子 1').selectOption('==');
    await branch0.getByLabel('条件比较值 1').fill('VIP');
    // 设置默认兜底分支为 std_ship（自动补齐 route -> std_ship 出边）
    await editor.locator('#wf-cond-default-target').selectOption('std_ship');

    await selectCanvasNode(editor, 'vip_ship');
    await connectOutgoingEdge(editor, 'notify');

    await selectCanvasNode(editor, 'std_ship');
    await connectOutgoingEdge(editor, 'notify');

    // 演练即时 Kahn 防环检测：构造回边 notify -> prepare 应立刻告警，断开后告警立即消失
    await selectCanvasNode(editor, 'notify');
    await connectOutgoingEdge(editor, 'prepare');
    await expect(editor.getByTestId('workflow-topology-alert')).toContainText('环路');
    await editor.getByRole('button', { name: '断开连线 notify 到 prepare' }).click();
    await expect(editor.getByTestId('workflow-topology-alert')).toHaveCount(0);

    // 点击一键「自动排版」并验证画布中 5 个节点渲染完整、无视觉裁切
    await editor.getByTestId('workflow-auto-layout-btn').click();
    await page.waitForTimeout(260);
    await assertCanvasNotClipped(page, editorCanvas);

    // 执行「服务端预检」校验（POST /workflows/validate）
    await editor.getByRole('button', { name: '服务端预检' }).click();
    await expect(editor.getByTestId('workflow-validate-ok')).toContainText('服务端预检通过');

    // 提交保存新建工作流
    await editor.getByTestId('workflow-save-btn').click();
    await expect(editor).toBeHidden({ timeout: 10_000 });

    const wfRow = page.locator('tbody tr', { hasText: 'e2e-order-wf' });
    await expect(wfRow).toBeVisible();
    await expect(wfRow).toContainText('E2E 订单履约工作流');
    await expect(wfRow).toContainText('5 节点 · 5 边');

    // ===== 旅程 3：编排编辑、变更历史字段 Diff 与一键追加式回滚 =====
    await wfRow.getByRole('button', { name: '编排编辑 e2e-order-wf' }).click();
    await expect(editor).toBeVisible();
    await editor.locator('#wf-display-name').fill('E2E 订单履约工作流-v2');
    await editor.locator('#wf-failure-policy').selectOption('WAIT_ACTIVE');
    await editor.locator('#wf-reason').fill('演练修改名称与失败收敛策略');
    await editor.getByTestId('workflow-save-btn').click();
    await expect(editor).toBeHidden({ timeout: 10_000 });
    await expect(wfRow).toContainText('E2E 订单履约工作流-v2');
    await expect(wfRow).toContainText('WAIT_ACTIVE');

    // 打开配置修订与回滚抽屉（位于行尾更多操作菜单）校验 Diff 并一键回滚至 #1
    await wfRow.getByRole('button', { name: '更多操作 e2e-order-wf' }).click();
    await page.getByRole('menuitem', { name: '配置修订与回滚' }).click();
    const revDrawer = page.getByRole('dialog');
    await expect(revDrawer).toBeVisible();
    const rev2 = revDrawer.getByTestId('workflow-revision-item-2');
    await expect(rev2).toBeVisible();
    await expect(rev2).toContainText('E2E 订单履约工作流-v2');
    await expect(rev2).toContainText('WAIT_ACTIVE');

    const rev1 = revDrawer.getByTestId('workflow-revision-item-1');
    await rev1.getByRole('button', { name: '回滚工作流至版本 #1' }).click();
    await rev1.locator('#wf-rollback-reason-1').fill('演练回滚恢复 FAIL_FAST');
    await rev1.getByRole('button', { name: '确认回滚' }).click();

    const rev3 = revDrawer.getByTestId('workflow-revision-item-3');
    await expect(rev3).toBeVisible({ timeout: 10_000 });
    await expect(rev3).toContainText('回滚自 #1');
    await revDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    await expect(revDrawer).toBeHidden();

    await expect(wfRow).toContainText('E2E 订单履约工作流');
    await expect(wfRow).toContainText('FAIL_FAST');

    // ===== 旅程 4：手动触发运行、实时 7 态节点着色、TASK SSE 日志与 output_json 钻取、失败后一键断点续跑 =====
    await wfRow.getByRole('button', { name: '触发工作流 e2e-order-wf' }).click();
    const triggerDialog = page.getByRole('dialog');
    await expect(triggerDialog).toBeVisible();
    await triggerDialog.locator('#wf-trigger-input').fill('{"orderNo":"ORD-WF-2026"}');
    await triggerDialog.locator('#wf-trigger-bizkey').fill('e2e-wf-run-1');
    await triggerDialog.getByRole('button', { name: '确认触发运行' }).click();

    // 自动进入 WorkflowRunDrawer 实时可视化追踪抽屉
    const runDrawer = page.getByRole('dialog', { name: /工作流运行追踪/ });
    await expect(runDrawer).toBeVisible({ timeout: 10_000 });

    // 等待首次运行自然推进至 FAILED（prepare/route 成功，vip_ship 确定性首次失败，std_ship 已跳过）
    await expect(runDrawer.getByTestId('workflow-node-run-row-vip_ship')).toContainText('失败', {
      timeout: 20_000,
    });
    await expect(runDrawer.getByTestId('workflow-node-run-row-prepare')).toContainText('成功');
    await expect(runDrawer.getByTestId('workflow-node-run-row-route')).toContainText('成功');
    await expect(runDrawer.getByTestId('workflow-node-run-row-std_ship')).toContainText('已跳过');
    await expect(runDrawer.getByTestId('workflow-resume-btn')).toBeVisible();

    // 校验画布节点真实按状态着色（data-node-status 属性覆盖 SUCCEEDED / FAILED / SKIPPED）
    await expect(runDrawer.getByTestId('workflow-node-prepare')).toHaveAttribute(
      'data-node-status',
      'SUCCEEDED',
    );
    await expect(runDrawer.getByTestId('workflow-node-vip_ship')).toHaveAttribute(
      'data-node-status',
      'FAILED',
    );
    await expect(runDrawer.getByTestId('workflow-node-std_ship')).toHaveAttribute(
      'data-node-status',
      'SKIPPED',
    );

    // 点击 TASK 节点 prepare 查看结构化 output_json 并一键打开实时 SSE 日志抽屉
    await runDrawer.getByTestId('workflow-node-run-row-prepare').click();
    const nodeDetailCard = runDrawer.getByTestId('workflow-run-node-detail');
    await expect(nodeDetailCard).toContainText('"tier": "VIP"');
    await expect(nodeDetailCard).toContainText('"orderNo": "ORD-WF-2026"');

    await runDrawer.getByTestId('workflow-node-open-logs-btn').click();
    const execDrawer = page.getByRole('dialog', { name: /执行详情/ });
    await expect(execDrawer).toBeVisible({ timeout: 10_000 });
    await expect(execDrawer).toContainText('E2E_WF_PREPARE_OK orderNo=ORD-WF-2026', {
      timeout: 15_000,
    });
    await execDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    await expect(execDrawer).toBeHidden();

    // 触发一键「断点续跑」派生全新不可变 WorkflowRun
    await runDrawer.getByTestId('workflow-resume-btn').click();
    const resumePanel = runDrawer.getByTestId('workflow-resume-panel');
    await expect(resumePanel).toBeVisible();
    await resumePanel.locator('#wf-resume-bizkey').fill('e2e-wf-run-1-resumed');
    await resumePanel.getByTestId('workflow-resume-submit-btn').click();

    // 抽屉自动切至新派生 WorkflowRun（带「溯源原运行」），并最终全部成功
    await expect(runDrawer.getByRole('button', { name: /溯源原运行/ })).toBeVisible({
      timeout: 15_000,
    });
    await expect(runDrawer.getByTestId('workflow-node-run-row-notify')).toContainText('成功', {
      timeout: 20_000,
    });
    await expect(runDrawer.getByTestId('workflow-node-run-row-vip_ship')).toContainText('成功');
    await expect(runDrawer.getByTestId('workflow-node-run-row-std_ship')).toContainText('已跳过');
    await expect(runDrawer.getByTestId('workflow-node-run-row-prepare')).toContainText('复用快照');
    await expect(runDrawer.getByTestId('workflow-node-reused-prepare')).toBeVisible();

    // 点击续跑后的 vip_ship 节点校验新的追踪输出
    await runDrawer.getByTestId('workflow-node-run-row-vip_ship').click();
    await expect(runDrawer.getByTestId('workflow-run-node-detail')).toContainText('TRK-2026-VIP');

    // ===== 旅程 5：暗色主题无视觉裁切验证 =====
    await runDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    await expect(runDrawer).toBeHidden();

    // 切换至深色主题
    await page.getByRole('button', { name: '切换至深色主题' }).click();
    expect(await page.evaluate(() => document.documentElement.classList.contains('dark'))).toBe(true);

    // 暗色主题下打开运行记录页签与运行态 DAG 画布校验零裁切
    await page.getByRole('tab', { name: '运行记录' }).click();
    const resumedRunRow = page.locator('tbody tr', { hasText: 'e2e-wf-run-1-resumed' });
    await expect(resumedRunRow).toBeVisible();
    await resumedRunRow.getByRole('button', { name: /追踪运行/ }).click();
    await expect(runDrawer).toBeVisible();
    await assertCanvasNotClipped(page, runDrawer.getByTestId('workflow-dag-canvas'));
    await runDrawer.getByRole('button', { name: '关闭弹窗' }).click();
    await expect(runDrawer).toBeHidden();

    // ===== 旅程 6：免登 iframe 嵌入态（dark + sidebar=hidden + initialPath=/workflows）无裁切验收 =====
    await page.goto(`${ALLOWED_HOST_ORIGIN}/embed-workflows`);
    const frameLocator = page.frameLocator('#mount iframe');
    await expect(frameLocator.getByRole('heading', { name: '工作流编排' })).toBeVisible({
      timeout: 15_000,
    });
    const rawFrame = page.frames().find((f) => f.url().includes('ops-job'));
    expect(rawFrame).toBeDefined();
    expect(await rawFrame!.evaluate(() => document.documentElement.classList.contains('dark'))).toBe(
      true,
    );

    const embedWfRow = frameLocator.locator('tbody tr', { hasText: 'e2e-order-wf' });
    await expect(embedWfRow).toBeVisible();
    await embedWfRow.getByRole('button', { name: '编排编辑 e2e-order-wf' }).click();
    const embedEditor = frameLocator.getByRole('dialog');
    await expect(embedEditor).toBeVisible();
    await assertCanvasNotClipped(rawFrame!, embedEditor.getByTestId('workflow-dag-canvas'));

    expect(consoleErrors, `不应存在浏览器 console.error: ${consoleErrors.join('; ')}`).toEqual([]);
    expect(pageErrors, `不应存在未捕获 pageerror: ${pageErrors.join('; ')}`).toEqual([]);
  });
});
