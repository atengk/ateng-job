# 文档截图与非系统图表复现指南

当控制台 UI、架构拓扑或性能基准数据发生更新时，可按以下完整流程重新生成 `website/docs/public/images/` 下的全部 **28 项视觉资产**（17 张真机控制台截图 + 6 张 Draw.io 矢量架构图 + 5 张 ECharts 数据与演进信息图）。

---

## 一、17 张控制台真机截图（PostgreSQL 16 + 仿真数据）

### 1. 前置构建

```bash
pnpm --dir ateng-job-console install --frozen-lockfile
./mvnw -B -Pbuild-ui -Dateng.job.ui.skip-install=true \
  -pl ateng-job-ui,ateng-job-server,samples/sample-host-integration \
  -am package -DskipTests
```

### 2. 启动临时 PostgreSQL 16 并灌入仿真数据

使用仓库配套可复现造数脚本 [`website/scripts/seed-screenshots-pg16.sql`](./seed-screenshots-pg16.sql)（所有时间戳均以 `NOW()` 为基准动态计算，覆盖 `default` / `tenant-alpha` / `global` 租户域与 `orders` / `billing` / `http-egress` 三组）：

```bash
# 1. 拉起临时 PostgreSQL 16 容器
docker run -d --name ateng-job-doc-pg16 \
  -e POSTGRES_DB=ateng_job_demo \
  -e POSTGRES_USER=ateng_job \
  -e POSTGRES_PASSWORD=ateng_job_demo_pwd \
  -p 15432:5432 postgres:16-alpine

# 2. 启动 ateng-job-server 自动完成 V001 + V002 建表（关闭后台调度与自动清理以保持截图数据稳定）
SERVER_PORT=18088 \
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:15432/ateng_job_demo" \
SPRING_DATASOURCE_USERNAME="ateng_job" \
SPRING_DATASOURCE_PASSWORD="ateng_job_demo_pwd" \
ATENG_JOB_SCHEMA_AUTO_MIGRATE="true" \
ATENG_JOB_SCHEDULER_ENABLED="false" \
ATENG_JOB_WORKER_ENABLED="false" \
ATENG_JOB_CONSOLE_ENABLED="true" \
ATENG_JOB_HTTP_JOB_ENABLED="true" \
ATENG_JOB_HTTP_JOB_WORKER_GROUP="http-egress" \
ATENG_JOB_NODE_ID="http-egress-hub-1" \
ATENG_JOB_SERVER_AUTH_MODE="NONE" \
ATENG_JOB_SERVER_MULTI_TENANT_ENABLED="true" \
ATENG_JOB_SERVER_MULTI_TENANT_AVAILABLE_TENANTS="default,tenant-alpha" \
java -jar ateng-job-server/target/ateng-job-server-0.3.0-SNAPSHOT.jar \
  --ateng.job.retention.enabled=false \
  --ateng.job.worker.heartbeat-interval=30m

# 3. 待 /actuator/health/readiness 返回 UP 后灌入仿真数据（6 节点 / 4 日历 / 22 定义 / 5 修订 / 1155+ 执行 / 28 日志）
docker exec -i ateng-job-doc-pg16 psql -U ateng_job -d ateng_job_demo -v ON_ERROR_STOP=1 \
  < website/scripts/seed-screenshots-pg16.sql
```

> 截图阶段可在 Playwright 中拦截 `/ateng-job/api/v1/bootstrap` 将 `version` 规范为对应正式版本号（如 `0.2.0`）、`roles.scheduler` 置为 `true`、`principal.displayName` 置为 `Server Admin`，以便在不改动后端代码的前提下呈现规范生产态控制台画面。切换亮暗主题或宽表页面时建议通过 `?theme=light|dark` 完整重载，避免浏览器局部重绘残影。

### 3. 全量 17 张截图清单与采集来源

| 文件名 | 启动来源（均直连 PG 16） | 视口与路由 / 操作 | 主题 |
| :--- | :--- | :--- | :--- |
| `overview-light.png` | `ateng-job-server` | `1440×900` `/#/overview`（等待 ECharts 6 12 桶趋势渲染完毕） | 亮色 |
| `overview-dark.png` | `ateng-job-server` | `1440×900` `?theme=dark#/overview` | 暗色 |
| `definitions-light.png` | `ateng-job-server` | `1440×900` `?theme=light#/definitions`（含 `BROADCAST`、`HttpJob`、日历徽章与孤儿告警） | 亮色 |
| `definitions-dark.png` | `ateng-job-server` | `1440×900` `?theme=dark#/definitions` | 暗色 |
| `definitions-batch-actions.png` | `ateng-job-server` | `1440×900` `/#/definitions` 勾选 3 条定义展示顶部批量启停栏 | 亮色 |
| `definition-cron-preview.png` | `ateng-job-server` | `1440×900` 打开 `billing-daily-settlement` 编辑抽屉，展示 `cn-statutory-holidays-2026` 联动跳过元旦与周末的未来 5 次 Cron 预演 | 亮色 |
| `definition-schema-trigger.png` | `ateng-job-server` | `1440×900` 打开 `order-timeout-close` 手动触发弹窗展示 Draft 2020-12 JSON Schema 表单 | 亮色 |
| `definition-http-job-form.png` | `ateng-job-server` | `1440×900` 打开 `erp-daily-report-http` 编辑抽屉展示 `HttpJob` 结构化请求头（`${ENV_VAR}`）、Query、SSRF 选项与 JSONPath 断言 | 亮色 |
| `definition-revisions-diff.png` | `ateng-job-server` | `1440×900` 点击 `billing-daily-settlement`「历史」展示 5 条 `DefinitionRevision`、红/绿字段 Diff 与「回滚至此版本」 | 亮色 |
| `calendars-list.png` | `ateng-job-server` | `1440×900` `/#/calendars` 展示 `global` 公共只读日历与租户日历、规则概览、引用计数与导入导出入口 | 亮色 |
| `calendar-form-drawer.png` | `ateng-job-server` | `1440×900` 打开 `billing-month-end-window` 编辑抽屉展示全部 4 类排除规则 | 亮色 |
| `executions-history.png` | `ateng-job-server` | `1440×900` `/#/executions` 展示广播父进度条、6 态全覆盖与 `DateTimeRangePicker` | 亮色 |
| `execution-broadcast-children.png` | `ateng-job-server` | `1440×900` 打开 `orders-cache-broadcast` 详情抽屉展示 3 成功 + 1 `TARGET_NODE_OFFLINE` 失败子节点与「定向重跑」 | 亮色 |
| `execution-sse-logs.png` | `ateng-job-server` | `1440×900` 打开 `billing-daily-settlement` 详情并切换「实时日志」页签，展示 Attempt #1/#2 分级着色流与导出 `.log` | 亮色 |
| `nodes-cluster.png` | `ateng-job-server` | `1440×900` `?theme=light#/nodes` 展示 3 台 `DIRECT_JDBC` + 3 台 `HTTP_PULL` 节点、在线/离线心跳与槽位水位 | 亮色 |
| `host-iframe-embed.png` | `sample-host-integration`（直连同库 PG 16） | `1440×900` `/host/index.html` 切换深色主题，展示 5 项嵌入式导航（含「排除日历」）与 `tenant-alpha` 饱满大盘 | 深色 |
| `standalone-token-unlock.png` | `ateng-job-server`（`STATIC_TOKEN` 模式） | `1440×900` 直接访问 `/ateng-job/` 展示独立态 401 访问令牌解锁页 | 亮色 |

---

## 二、6 张 Draw.io 矢量架构图与 5 张数据/演进图

1. **Draw.io 矢量架构图**：可编辑源文件保存在 `website/assets/diagrams/*.drawio`，使用本地 Draw.io 桌面端 CLI 离线导出至 `website/docs/public/images/diagrams/*.svg`：
   - `architecture-overview.drawio` → `architecture-overview.svg`
   - `deployment-topologies.drawio` → `deployment-topologies.svg`
   - `hot-cold-storage.drawio` → `hot-cold-storage.svg`
   - `execution-state-machine.drawio` → `execution-state-machine.svg`
   - `distributed-pull-and-plugins.drawio` → `distributed-pull-and-plugins.svg`
   - `m2-governance-architecture.drawio` → `m2-governance-architecture.svg`
2. **ECharts 6 性能基准图与演进信息图**：可编辑 HTML 源文件保存在 `website/assets/charts/*.html`（数据源严格对齐 `benchmarks/RESULTS.md`），经本地静态服务托管后由 Playwright 以 2x DPR 截取至 `website/docs/public/images/charts/*.png`：
   - `bench-rdbms-baseline.html` → `bench-rdbms-baseline.png`
   - `bench-redis-wakeup.html` → `bench-redis-wakeup.png`
   - `bench-http-pull-scaling.html` → `bench-http-pull-scaling.png`
   - `bench-log-backends.html` → `bench-log-backends.png`
   - `ateng-job-evolution-card.html` → `ateng-job-evolution-card.png`

---

## 三、实检与环境清理要求

1. 每次重新采集或导出图片后，须逐张目视核查：中文清晰无乱码、无文字重叠或边缘裁切、亮暗对比度可读、画面不含任何本机主机名/真实内网 IP/真实凭据或隐私信息；
2. 执行 `pnpm --dir website run test && pnpm --dir website run check:docs && pnpm --dir website run build` 校验全部 `<DocShot>` / `<DocDiagram>` 引用路径真实存在且零死链；
3. 结束后立即停止临时 Java 进程并执行 `docker rm -f ateng-job-doc-pg16` 清理临时数据库容器。
