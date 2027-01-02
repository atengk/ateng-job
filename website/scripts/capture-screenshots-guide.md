# 文档截图与非系统图表复现指南

当控制台 UI、架构拓扑或性能基准数据发生更新时，可按以下完整流程重新生成 `website/docs/public/images/` 下的全部 **45 项视觉资产**（**31 张**真机控制台截图 + **9 张** Draw.io 矢量架构图 + **5 张** ECharts 6 数据与演进信息图，全部对齐 `v1.0 GA / v1.1`、`V004` 12 核心表与独立服务端 `ACCESS_TOKEN` `SERVER_AUTH_V001` 模型）。

---

## 一、31 张控制台真机截图（PostgreSQL 16 + ClickHouse 26.8 & 独立服务端 `ACCESS_TOKEN`）

### 1. 前置构建

```bash
pnpm --dir ateng-job-console install --frozen-lockfile
./mvnw -B -Pbuild-ui -Dateng.job.ui.skip-install=true \
  -pl ateng-job-ui,ateng-job-server,samples/sample-host-integration \
  -am package -DskipTests
```

### 2. 启动临时 PostgreSQL 16 + ClickHouse 并灌入 V004 仿真数据

使用仓库配套可复现造数脚本 [`website/scripts/seed-screenshots-pg16.sql`](./seed-screenshots-pg16.sql)（所有时间戳均以 `NOW()` 为基准动态计算，覆盖 `default` / `tenant-alpha` / `global` 租户域与 `etl` / `risk` / `settlement` / `orders` / `billing` / `http-egress` / `demo` 七个 `WorkerGroup`，包含完整 V004 12 张核心表与 `SERVER_AUTH_V001` 托管令牌仿真数据）：

```bash
# 1. 拉起临时 PostgreSQL 16 与 ClickHouse 26.8 容器（本地临时示例凭据，用完立即销毁）
docker run -d --name ateng-job-doc-pg16 \
  -e POSTGRES_DB=ateng_job_demo \
  -e POSTGRES_USER=YOUR_DEMO_DB_USER \
  -e POSTGRES_PASSWORD=YOUR_DEMO_DB_PASSWORD \
  -p 15432:5432 postgres:16-alpine

docker run -d --name ateng-job-doc-ch \
  -e CLICKHOUSE_DB=ateng_job_logs \
  -e CLICKHOUSE_USER=YOUR_DEMO_CH_USER \
  -e CLICKHOUSE_PASSWORD=YOUR_DEMO_CH_PASSWORD \
  -e CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT=1 \
  -p 18123:8123 clickhouse/clickhouse-server:26.8.77.10

# 2. 启动 ateng-job-server 自动完成 V001..V004 全部 12 核心表 + SERVER_AUTH_V001 建表
#    同时激活 ACCESS_TOKEN、CEL 沙箱与 ClickHouse 日志插件（解锁「日志检索」与「访问令牌」条件视图）
SERVER_PORT=18088 \
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:15432/ateng_job_demo" \
SPRING_DATASOURCE_USERNAME="YOUR_DEMO_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DEMO_DB_PASSWORD" \
ATENG_JOB_SCHEMA_AUTO_MIGRATE="true" \
ATENG_JOB_SCHEDULER_ENABLED="false" \
ATENG_JOB_WORKER_ENABLED="false" \
ATENG_JOB_CONSOLE_ENABLED="true" \
ATENG_JOB_HTTP_JOB_ENABLED="true" \
ATENG_JOB_HTTP_JOB_WORKER_GROUP="http-egress" \
ATENG_JOB_EXPR_CEL_ENABLED="true" \
ATENG_JOB_LOG_CLICKHOUSE_ENABLED="true" \
ATENG_JOB_LOG_CLICKHOUSE_ENDPOINT="http://127.0.0.1:18123" \
ATENG_JOB_LOG_CLICKHOUSE_DATABASE="ateng_job_logs" \
ATENG_JOB_LOG_CLICKHOUSE_TABLE="ateng_job_execution_log" \
ATENG_JOB_LOG_CLICKHOUSE_AUTH_MODE="CLICKHOUSE_KEY" \
ATENG_JOB_LOG_CLICKHOUSE_USERNAME="YOUR_DEMO_CH_USER" \
ATENG_JOB_LOG_CLICKHOUSE_KEY="YOUR_DEMO_CH_PASSWORD" \
ATENG_JOB_NODE_ID="server-m3-hub-1" \
ATENG_JOB_SERVER_AUTH_MODE="ACCESS_TOKEN" \
ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_DEMO_DOC_ROOT_TOKEN_MIN_32_CHARS" \
ATENG_JOB_SERVER_MULTI_TENANT_ENABLED="true" \
ATENG_JOB_SERVER_MULTI_TENANT_AVAILABLE_TENANTS="default,tenant-alpha" \
java -jar ateng-job-server/target/ateng-job-server-1.1.0-SNAPSHOT.jar \
  --ateng.job.retention.enabled=false \
  --ateng.job.worker.heartbeat-interval=30m

# 3. 待 /actuator/health/readiness 返回 UP 后再灌入 PG 16 仿真数据
#    （先启动再灌数，可避免启动期首次心跳将本机真实主机名/IP 覆写进 server-m3-hub-1 节点行）
docker exec -i ateng-job-doc-pg16 psql -U YOUR_DEMO_DB_USER -d ateng_job_demo -v ON_ERROR_STOP=1 \
  < website/scripts/seed-screenshots-pg16.sql

# 4. 在 ClickHouse 建出 ateng_job_execution_log 表并同步 PG 16 中的演示日志行（供「日志检索」与 SSE 详情查询）
#    ClickHouseJobLogStore 仅在首次写入时懒建表，离线造数时需先通过 HTTP 接口建表并导入 JSONEachRow 日志
```

> **采集注意事项**：
> 1. **版本与身份规范化**：在 Playwright 中拦截 `/ateng-job/api/v1/bootstrap` 将 `version` 规范为正式版本号（如 `1.1.0`）、`roles.scheduler` 置为 `true`、`principal.displayName` 置为 `Server Admin`，以呈现干净的生产态画面；
> 2. **脱敏与帧稳定性**：确保 `ateng_job_worker_node` 全部使用脱敏虚拟主机名与 Pod 网段 IP（如 `10.244.*`），切换亮暗主题或路由前先导航 `about:blank` 再通过 `?theme=light|dark#<route>` 完整重载，以 `1440×900 @ 2x DPR` 截取；
> 3. **`sample-host-integration` 接入同库 PG 16**：由于 `sample-host-integration` 默认自带 H2 驱动，启动采集 `host-iframe-embed.png` 时可通过 `org.springframework.boot.loader.launch.PropertiesLauncher` 与 `-Dloader.path=<postgresql-jdbc-jar-dir>` 挂载 PostgreSQL 驱动并传入 `--spring.datasource.driver-class-name=org.postgresql.Driver`。

### 3. 全量 31 张截图清单与采集来源

| 序号 | 文件名 | 启动来源（均直连 PG 16） | 视口与路由 / 操作 | 主题 |
| :---: | :--- | :--- | :--- | :---: |
| 1 | `overview-light.png` | `ateng-job-server` | `1440×900` `?theme=light#/overview`（含 ECharts 6 12 桶趋势与 24h 活跃窗口） | 亮色 |
| 2 | `overview-dark.png` | `ateng-job-server` | `1440×900` `?theme=dark#/overview` | 暗色 |
| 3 | `definitions-light.png` | `ateng-job-server` | `1440×900` `?theme=light#/definitions`（含 `SHARDING`、`BROADCAST`、`HttpJob`、日历徽标与两级告警） | 亮色 |
| 4 | `definitions-dark.png` | `ateng-job-server` | `1440×900` `?theme=dark#/definitions` | 暗色 |
| 5 | `definitions-batch-actions.png` | `ateng-job-server` | `1440×900` `/#/definitions` 勾选 3 条定义展示顶部批量启停栏 | 亮色 |
| 6 | `definition-cron-preview.png` | `ateng-job-server` | `1440×900` 打开 `billing-daily-settlement` 编辑抽屉，展示 `cn-statutory-holidays-2026` 联动未来 5 次 Cron 预演 | 亮色 |
| 7 | `definition-schema-trigger.png` | `ateng-job-server` | `1440×900` 打开 `order-timeout-close` 手动触发弹窗展示 Draft 2020-12 JSON Schema 表单 | 亮色 |
| 8 | `definition-http-job-form.png` | `ateng-job-server` | `1440×900` 打开 `erp-daily-report-http` 编辑抽屉展示 `HttpJob` 请求头（`${ENV_VAR}`）、SSRF 选项与 JSONPath 断言 | 亮色 |
| 9 | `definition-sharding-form.png` | `ateng-job-server` | `1440×900` 打开 `daily-ledger-reconcile` 编辑抽屉展示 `SHARDING` 执行模式与分片公平并发配额配置 | 亮色 |
| 10 | `definition-revisions-diff.png` | `ateng-job-server` | `1440×900` 打开 `billing-daily-settlement` 三 Tab 详情抽屉「配置修订」页签展示 5 条 `DefinitionRevision`、红/绿字段 Diff 与回滚按钮 | 亮色 |
| 11 | `calendars-list.png` | `ateng-job-server` | `1440×900` `/#/calendars` 展示 `global` 公共只读日历与租户日历、规则概览、引用计数与导入导出入口 | 亮色 |
| 12 | `calendar-form-drawer.png` | `ateng-job-server` | `1440×900` 打开 `billing-month-end-window` 编辑抽屉展示全部 4 类排除规则 | 亮色 |
| 13 | `executions-history.png` | `ateng-job-server` | `1440×900` `/#/executions` 展示切片/广播父实例分段进度条、6 态筛选、`executionKind` 与 `DateTimeRangePicker` | 亮色 |
| 14 | `execution-broadcast-children.png` | `ateng-job-server` | `1440×900` 打开 `orders-cache-broadcast` 详情抽屉展示 3 成功 + 1 `TARGET_NODE_OFFLINE` 失败子节点与「定向重跑」 | 亮色 |
| 15 | `execution-sharding-failed.png` | `ateng-job-server` | `1440×900` 打开失败的 `daily-ledger-reconcile` 切片父实例详情，展示 6 成功 / 2 失败分片矩阵与「续跑失败分片」按钮 | 亮色 |
| 16 | `execution-sharding-resumed.png` | `ateng-job-server` | `1440×900` 打开续跑派生的新切片父实例，展示 6 枚「复用快照」+ 2 枚「补跑」徽标、汇总 `SHARD_REDUCE` 与展开 `output_json` | 亮色 |
| 17 | `execution-sse-logs.png` | `ateng-job-server` | `1440×900` 打开 `billing-daily-settlement` 详情「实时日志」页签，展示 Attempt #1/#2 分级着色、自动换行与导出 `.log` | 亮色 |
| 18 | `workflow-editor-light.png` | `ateng-job-server` | `1440×900` `?theme=light#/workflows` 打开 `cross-group-settlement-dag` 画布，选中条件节点展示右侧 `RULE_TREE` / `CEL` 配置面板 | 亮色 |
| 19 | `workflow-editor-dark.png` | `ateng-job-server` | `1440×900` `?theme=dark#/workflows` 暗色模式打开同款 9 节点菱形 DAG 画布与小地图 | 暗色 |
| 20 | `workflow-run-resumed-light.png` | `ateng-job-server` | `1440×900` `?theme=light#/workflows` 切换「运行实例」查看断点续跑成功实例，展示上游「复用快照」徽标与下游补跑时间线 | 亮色 |
| 21 | `workflow-run-failed-dark.png` | `ateng-job-server` | `1440×900` `?theme=dark#/workflows` 暗色模式查看失败 `WorkflowRun`，展示故障节点诊断信息与「断点续跑」入口 | 暗色 |
| 22 | `log-search-light.png` | `ateng-job-server`（ClickHouse 模式） | `1440×900` `?theme=light#/log-search?keyword=BATCH-20261231` 跨工作组（`settlement` / `risk` / `etl`）全文日志检索、自动换行与直达执行详情 | 亮色 |
| 23 | `log-search-dark.png` | `ateng-job-server`（ClickHouse 模式） | `1440×900` `?theme=dark#/log-search?keyword=BATCH-20261231` 暗色模式跨执行全文日志检索视图 | 暗色 |
| 24 | `nodes-cluster.png` | `ateng-job-server` | `1440×900` `?theme=light#/nodes?status=ALL` 展示顶部 4 卡摘要、在线/全部/离线切换、清理离线节点按钮及 12 台混合节点 | 亮色 |
| 25 | `node-detail-drawer.png` | `ateng-job-server` | `1440×900` `?theme=light#/nodes?status=ALL&nodeId=worker-etl-1` 展示 V004 节点详情抽屉、进程运行环境元数据与已注册 Handler 检索 | 亮色 |
| 26 | `host-iframe-embed.png` | `sample-host-integration`（直连同库 PG 16） | `1440×900` `/host/index.html` 切换深色主题，展示免登 `iframe` 嵌入导航与 `tenant-alpha` 饱满运行大盘 | 深色 |
| 27 | `standalone-token-unlock.png` | `ateng-job-server`（`STATIC_TOKEN` / `ACCESS_TOKEN` / 复合模式） | `1440×900` 直接访问 `/ateng-job/` 展示基于 `ateng-job-auth-mode` 元数据零 401 噪音自动唤起的独立态访问令牌解锁页 | 亮色 |
| 28 | `access-tokens-light.png` | `ateng-job-server`（`ACCESS_TOKEN` 模式） | `1440×900` `?theme=light#/access-tokens` 引导根令牌解锁，展示保护卡与 4 条多态托管令牌表（全权管理员/值班触发/只读受限组/已吊销留痕） | 亮色 |
| 29 | `access-tokens-dark.png` | `ateng-job-server`（`ACCESS_TOKEN` 模式） | `1440×900` `?theme=dark#/access-tokens` 暗色主题托管访问令牌管理页同屏 | 暗色 |
| 30 | `access-token-reveal-dialog.png` | `ateng-job-server`（`ACCESS_TOKEN` 模式） | `1440×900` 签发新令牌后拦截响应替换脱敏占位明文 `ajk_DEMO_ONE_TIME_TOKEN_COPY_AND_STORE_SAFELY`，截取一次性明文弹窗 | 亮色 |
| 31 | `readonly-scoped-topbar.png` | `ateng-job-server`（`ACCESS_TOKEN` 模式） | `1440×900` 隔离上下文使用 `demo-viewer` 只读令牌解锁 `?theme=light#/definitions`，展示顶栏「只读」与 `组: demo` 徽标、自动隐藏「访问令牌」与写操作锁定 | 亮色 |

---

## 二、9 张 Draw.io 矢量架构图与 5 张数据/演进图

1. **Draw.io 矢量架构图（9 张）**：可编辑源文件保存在 `website/assets/diagrams/*.drawio`，使用本地 Draw.io 桌面端 CLI 离线导出至 `website/docs/public/images/diagrams/*.svg`：
   - `architecture-overview.drawio` → `architecture-overview.svg`（三层物理隔离、19 项领域模型、V004 12 核心表 + 独立态可选 `SERVER_AUTH_V001` 单表、58 核心 + 5 独立态端点、五态轻鉴权与 10 大官方插件全景）
   - `deployment-topologies.drawio` → `deployment-topologies.svg`（三大生产部署拓扑、V004 12 核心表、五态轻鉴权与多工作组扩展）
   - `hot-cold-storage.drawio` → `hot-cold-storage.svg`（V001..V004 12 核心表热冷分表、节点离线观测列与 `lease_owner` 索引、嵌入式零鉴权表铁律与独立态 `SERVER_AUTH_V001` 单表及四选一外置日志）
   - `execution-state-machine.drawio` → `execution-state-machine.svg`（6 态不可变状态机，含 `SHARD_PARENT` / `BROADCAST_PARENT` 聚合与不可变重跑/续跑）
   - `distributed-pull-and-plugins.drawio` → `distributed-pull-and-plugins.svg`（跨库 `HttpPullTransport` 长轮询、节点 `runtimeMetadata` 心跳上报、人机五态鉴权与 HMAC 机器隔离及 10 大云原生/表达式插件）
   - `m2-governance-architecture.drawio` → `m2-governance-architecture.svg`（M2 四大治理能力架构参考，含 `HttpJob` `ATENG_JOB_HTTP_SECRET_*` 环境变量前缀白名单）
   - `dynamic-sharding-lifecycle.drawio` → `dynamic-sharding-lifecycle.svg`（M3 动态切片三阶段状态机、公平并发配额与不可变失败分片续跑）
   - `workflow-dag-orchestration.drawio` → `workflow-dag-orchestration.svg`（M3 轻量工作流 DAG、`TASK`/`CONDITION`/`DELAY`、`RULE_TREE` + `CEL` 与零重算断点续跑）
   - `v002-to-v003-upgrade-flow.drawio` → `v002-to-v003-upgrade-flow.svg`（M2 `0.2.x` → M3 `0.3.x` 零停机纯增量 `V003` 滚动升级与回退路径）
2. **ECharts 6 性能基准图与演进信息图（5 张）**：可编辑 HTML 源文件保存在 `website/assets/charts/*.html`（性能数据严格对齐 `benchmarks/RESULTS.md`），经本地静态服务托管后由 Playwright 以 2x DPR 截取至 `website/docs/public/images/charts/*.png`：
   - `bench-rdbms-baseline.html` → `bench-rdbms-baseline.png`
   - `bench-redis-wakeup.html` → `bench-redis-wakeup.png`
   - `bench-http-pull-scaling.html` → `bench-http-pull-scaling.png`
   - `bench-log-backends.html` → `bench-log-backends.png`
   - `ateng-job-evolution-card.html` → `ateng-job-evolution-card.png`

---

## 三、实检与环境清理要求

1. 每次重新采集或导出图片后，须逐张目视核查：中文清晰无乱码、无文字重叠或边缘裁切、亮暗对比度可读、画面不含任何本机主机名、真实内网 IP、真实凭据或个人隐私信息；
2. 执行全套自动化文档与站点构建校验，确认全部 `<DocShot>` / `<DocDiagram>` 引用路径存在且零死链：
   ```bash
   pnpm --dir website run test
   pnpm --dir website run check:openapi
   pnpm --dir website run check:docs
   pnpm --dir website run build
   ```
3. 结束后立即停止全部临时 Java / Preview 进程，并执行以下命令彻底清理临时容器：
   ```bash
   docker rm -f ateng-job-doc-pg16 ateng-job-doc-ch
   ```
