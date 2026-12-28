# 控制台截图复现指南

当控制台 UI 或交互发生重大改版后，可按以下步骤在固定桌面视口（`1440×900`，`scale: "css"`）重新采集 `website/docs/public/images/screenshots/` 下的 12 张真机截图：

## 前置构建

```bash
pnpm --dir ateng-job-console install --frozen-lockfile
./mvnw -B -Pbuild-ui -Dateng.job.ui.skip-install=true \
  -pl ateng-job-ui,ateng-job-server,samples/sample-embedded-quickstart,samples/sample-host-integration,samples/sample-embedded-cluster \
  -am package -DskipTests
```

## 截图清单与采集来源

| 文件名 | 启动来源 | 路由 / 操作 | 主题 |
| :--- | :--- | :--- | :--- |
| `overview-light.png` | `sample-embedded-quickstart` (`:8080`) | `/#/overview`（等待 ECharts 动画完成，含侧栏折叠控件） | 亮色 |
| `overview-dark.png` | `sample-embedded-quickstart` (`:8080`) | 点击顶栏深色切换按钮后 `/#/overview` | 暗色 |
| `definitions-light.png` | `sample-embedded-quickstart` (`:8080`) | `/#/definitions`（含 CRON / 暂停 / 孤儿告警徽标与多选复选框） | 亮色 |
| `definitions-dark.png` | `sample-embedded-quickstart` (`:8080`) | `/#/definitions` | 暗色 |
| `definitions-batch-actions.png` | `sample-embedded-quickstart` (`:8080`) | `/#/definitions` 勾选多条任务展示批量启用/停用操作条 | 亮色 |
| `definition-cron-preview.png` | `sample-embedded-quickstart` (`:8080`) | 打开定义编辑抽屉并预演 `0 0 9 * * MON-FRI` (`Asia/Shanghai`) | 亮色 |
| `definition-schema-trigger.png` | `sample-embedded-quickstart` (`:8080`) | 对 `quickstart-order-timeout` 点击触发展示 DTO JSON Schema 表单 | 亮色 |
| `executions-history.png` | `sample-embedded-quickstart` (`:8080`) | `/#/executions` 展示 `DateTimeRangePicker` 与多状态执行记录 | 亮色 |
| `execution-sse-logs.png` | `sample-embedded-quickstart` (`:8080`) | 打开含多条日志的执行详情抽屉，展示 SSE 实时日志终端与导出 `.log` 按钮 | 亮色 |
| `nodes-cluster.png` | `samples/sample-embedded-cluster/docker-compose.yml` (`:18101`) | `/#/nodes` 展示 3 个 `ONLINE` 集群节点与并发槽位 | 亮色 |
| `host-iframe-embed.png` | `sample-host-integration` (`:8081`) | `/host/index.html` 展示企业模拟门户免登 `iframe`（默认 `sidebar=hidden`） | 亮色 |
| `standalone-token-unlock.png` | `ateng-job-server` (`STATIC_TOKEN` 模式) | 直接访问 `/ateng-job/` 展示独立态 401 访问令牌解锁页 | 亮色 |

## 实检要求

每次重采后逐张人工/视觉检查：中文清晰无乱码、无重叠裁切、亮暗对比度可读、画面不包含任何真实凭据或个人隐私，结束后清理临时容器与后台 Java 进程。
