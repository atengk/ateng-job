# 控制台截图复现指南

当控制台 UI 或交互发生重大改版后，可按以下步骤连接真实 **PostgreSQL 16** 数据库并注入生产级仿真业务数据，在固定桌面视口（`1440×900`，`scale: "css"`）重新采集 `website/docs/public/images/screenshots/` 下的 12 张真机截图：

## 前置构建

```bash
pnpm --dir ateng-job-console install --frozen-lockfile
./mvnw -B -Pbuild-ui -Dateng.job.ui.skip-install=true \
  -pl ateng-job-ui,ateng-job-server,samples/sample-host-integration \
  -am package -DskipTests
```

## 截图清单与采集来源（PostgreSQL 16 + 生产级仿真数据）

| 文件名 | 启动来源（均直连 PostgreSQL 16） | 路由 / 操作 | 主题 |
| :--- | :--- | :--- | :--- |
| `overview-light.png` | `ateng-job-server`（`NONE` 模式 + PG 16 24h 12 桶数据） | `/#/overview`（等待 ECharts 6 趋势与 4 态构成渲染完毕） | 亮色 |
| `overview-dark.png` | `ateng-job-server`（PG 16） | 切换至深色主题后 `/#/overview` | 暗色 |
| `definitions-light.png` | `ateng-job-server`（PG 16，12 条跨组业务定义） | `/#/definitions`（含 CRON / FIXED_RATE / FIXED_DELAY / MANUAL 与孤儿告警） | 亮色 |
| `definitions-dark.png` | `ateng-job-server`（PG 16） | `/#/definitions` | 暗色 |
| `definitions-batch-actions.png` | `ateng-job-server`（PG 16） | `/#/definitions` 勾选 3 条定义展示批量启用/停用操作条 | 亮色 |
| `definition-cron-preview.png` | `ateng-job-server`（PG 16） | 打开 `billing-daily-settlement` 编辑抽屉并预演 `0 0 9 * * MON-FRI` (`Asia/Shanghai`) | 亮色 |
| `definition-schema-trigger.png` | `ateng-job-server`（PG 16） | 对 `order-timeout-close` 点击触发展示 Draft 2020-12 JSON Schema 动态表单（文本/枚举/布尔预填） | 亮色 |
| `executions-history.png` | `ateng-job-server`（PG 16，635+ 条多态执行历史） | `/#/executions` 展示 6 态全覆盖、多 Attempt 重试与 `DateTimeRangePicker` | 亮色 |
| `execution-sse-logs.png` | `ateng-job-server`（PG 16） | 打开跨 2 次 Attempt 的 `billing-daily-settlement` 详情抽屉，展示 19 行分级着色 SSE 实时日志与导出 `.log` | 亮色 |
| `nodes-cluster.png` | `ateng-job-server`（PG 16，多工作组集群） | `/#/nodes` 展示 4 个 `ONLINE` + 1 个优雅停机 `OFFLINE` 节点、实时并发槽位与处理器清单 | 亮色 |
| `host-iframe-embed.png` | `sample-host-integration`（直连同库 PG 16 `tenant-alpha`） | `/host/index.html` 展示企业模拟门户免登 `iframe`（`sidebar=hidden`）与饱满大盘 | 深色 |
| `standalone-token-unlock.png` | `ateng-job-server`（`STATIC_TOKEN` 模式 + PG 16） | 直接访问 `/ateng-job/` 展示独立态 401 访问令牌解锁页 | 亮色 |

## 实检要求

每次重采后逐张人工/视觉检查：中文清晰无乱码、无重叠裁切、亮暗对比度可读、画面不包含任何本机主机名/真实内网 IP/真实凭据或个人隐私，结束后清理临时 PG 容器与后台 Java 进程。
