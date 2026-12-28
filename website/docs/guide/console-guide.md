# 可视化控制台使用指南

> **场景痛点**：团队在选型时非常关注控制台到底好不好用——日常如何新建/编辑任务、怎么批量启停几十个任务、怎样用动态表单填测试参数、几万行日志浏览器会不会卡死、怎么把日志导出给研发排障、以及独立部署开启令牌后浏览器怎么登录。本页全景呈现 React 19 控制台的 4 大视图与全部交互细节。

## 1. 四大核心视图全景

### 1.1 运行大盘（`/#/overview`）

聚合展示当前 `TenantScope` 下所选时间窗（`近 15m` / `近 1h` / `近 24h` / `近 7d` 或自定义精确到秒区间，上限 31 天）的关键指标：
- **KPI 概览卡片**：总执行次数、成功率、活跃执行数（`PENDING` + `RUNNING`）、失败/超时计数与在线 `WorkerNode` 容量汇总；
- **双轴趋势图**：按需懒加载 **Apache ECharts 6** 渲染时序桶吞吐量柱状图与成功率折线图，自动适配浅色/深色主题与窄宽嵌入容器尺寸。

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 运行大盘视图"
  caption="图 1：运行大盘——KPI 卡片、侧栏折叠按钮与 ECharts 6 双轴趋势图（亮/暗双主题）"
/>

### 1.2 任务定义（`/#/definitions`）

- **多维筛选与孤儿定义告警**：按关键字、工作组、触发类型（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL`）与启停状态筛选；对代码侧已下线处理器的存量定义高亮显示**「处理器未注册」**告警徽标；
- **多选批量启停**：支持跨行勾选与全选/半选，顶部浮出批量操作栏一键「批量启用」或「批量停用」（对接 `POST /definitions/batch-enable` / `batch-disable`），并清晰呈现逐项成功数与失败原因明细；
- **新建与乐观锁编辑抽屉**：内置 **6 位 Cron + IANA 时区未来 5 次实时预演**，携带 `version` 乐观锁提交防止多人同时编辑互相覆盖；
- **DTO JSON Schema 动态表单触发与实时追踪**：点击「手动触发」自动拉取 `GET /definitions/{key}/schema`，按后端 `victools` 推导的 Draft 2020-12 Schema 渲染可视化表单（支持与原始 JSON 双向切换；遇到 `$ref` 深度 > 5、循环引用或 `anyOf`/`oneOf`/`allOf` 自动降级锁定为 JSON 模式并给出原因提示）；提交触发后弹窗内实时轮询新 `executionId` 状态，并支持**一键直达该次执行的实时 SSE 日志抽屉**（深链 `/#/executions?executionId=<id>&tab=logs`）。

<DocShot
  src="/images/screenshots/definitions-light.png"
  dark-src="/images/screenshots/definitions-dark.png"
  alt="任务定义列表与批量操作"
  caption="图 2：任务定义页——多选批量启停、筛选器、触发计划与孤儿定义告警徽标"
/>

<DocShot
  src="/images/screenshots/definitions-batch-actions.png"
  alt="任务定义多选批量启停操作栏"
  caption="图 3：多选勾选后自动展开批量操作栏，支持一键批量启用/停用并返回逐项结果"
/>

### 1.3 执行历史与实时 SSE 日志终端（`/#/executions`）

- **精确到秒 `DateTimeRangePicker`**：支持快捷时间窗（近 `15m` / `1h` / `24h` / `7d`）与自定义精确到秒的起止时间，结合定义键、工作组、6 态状态、`triggerSource`、`bizKey` 与 `traceParent` 精准检索；
- **执行详情抽屉与不可变重跑**：查看入参快照、结果摘要、完整错误码/错误堆栈与尝试次数；点击「人工重跑」可覆写入参 JSON、指定新 `bizKey` 与延迟时间 `delayMs`，派生全新不可变 `executionId`；对 `PENDING`/`RUNNING` 实例支持二次确认协作取消；
- **50,000 行原生 SSE 实时日志终端**：
  - 使用原生 `fetch() + ReadableStream + TextDecoderStream` 携带 `Authorization`、`X-Tenant-Id` 与 `Last-Event-ID` 断点续传；
  - 结合前端环形缓冲（`50,000` 行上限）、`requestAnimationFrame` 微批合帧与 `@tanstack/react-virtual` 虚拟滚动，持续接收数万行日志不掉帧；
  - 支持按 `attempt` 切换、日志级别（`INFO`/`WARN`/`ERROR`/`SYSTEM`）与关键词过滤、暂停/恢复自动追尾、跳至顶部/底部、手动重拉、清屏、以及实时显示心跳时间与当前断点游标；
- **一键导出纯文本 `.log` 文件**：点击「导出日志（.log）」自动分页拉取全部 `1..latestAttempt`（并检测导出期间是否新增重试 Attempt），生成带时间戳、尝试号与日志级别的 UTF-8 LF 纯文本日志文件供离线归档或发给研发排障。

<DocShot
  src="/images/screenshots/executions-history.png"
  alt="执行历史与精确到秒时间窗选择器"
  caption="图 4：执行历史页——精确到秒 DateTimeRangePicker、状态徽标与触发来源追踪"
/>

<DocShot
  src="/images/screenshots/execution-sse-logs.png"
  alt="执行详情抽屉与原生 SSE 实时日志终端"
  caption="图 5：执行详情抽屉——原生 SSE 分级着色虚拟滚动日志终端与一键导出 .log 按钮"
/>

### 1.4 集群节点观测（`/#/nodes`）

- 展示 4 张健康摘要卡（总节点数、在线节点数、在途任务数、总并发槽位）与工作组/状态筛选；
- 支持一键开启/关闭 **10 秒自动刷新**；
- 列表直观展示每个 `WorkerNode` 的节点 ID、所属 `WorkerGroup`、三正交角色徽标（`SCHEDULER`/`WORKER`/`CONSOLE`）、并发槽位占用进度条、最近心跳时间与本节点已注册的 `JobHandler` 清单。

<DocShot
  src="/images/screenshots/nodes-cluster.png"
  alt="集群节点监控视图"
  caption="图 6：集群节点页——多副本 ONLINE 心跳、角色掩码、槽位水位进度条与处理器清单"
/>

## 2. 侧栏三态、外观主题与权限裁剪

- **侧栏三态（`expanded` / `collapsed` / `hidden`）**：
  - 独立打开控制台时，点击左下角折叠按钮可在**完整展开（`expanded`）**与**图标窄栏（`collapsed`）**之间平滑切换（锁死图标垂直中轴线避免视觉跳动）；
  - 嵌入企业宿主门户时，宿主可通过 `@atengk/job-embed` 传入 `sidebar: 'hidden'` 或动态调用 `bridge.setSidebar('hidden')` 完全隐藏控制台自带侧栏，由宿主门户统一左侧导航驱动路由，彻底避免“双侧栏”冗余；
- **三态外观主题（`system` / `light` / `dark`）**：独立态支持跟随系统、亮色、暗色三态循环切换，并通过浏览器的多标签页 `storage` 同步（仅存主题偏好，绝不存任何凭据）；嵌入态则由宿主通过 `theme` / `primaryColor` / `density` 显式托管；
- **按 6 项权限原子实时裁剪**：前端从 `GET /api/v1/bootstrap` 获取当前主体的权限集合与 `TenantScope` 列表——无 `definition:write` 隐藏新建/编辑/启停/批量操作按钮，无 `execution:trigger` 隐藏触发与重跑，无 `log:read` 隐藏日志页签，单租户模式下自动隐藏租户切换下拉框。

## 3. 独立部署 401 访问令牌解锁页

当以独立服务端 `ateng-job-server` 启动并配置 `ATENG_JOB_SERVER_AUTH_MODE=STATIC_TOKEN` 时，直接在浏览器打开控制台（非 `?embed=1` 模式）：

1. 未携带令牌访问 `/api/v1/bootstrap` 返回 `401`，控制台自动展示专用**「访问令牌解锁」**页；
2. 支持直接粘贴裸令牌或带 `Bearer ` 前缀的文本，提供明文显隐开关，校验失败提示具体错误信息；
3. 令牌**默认仅驻留当前页面内存闭包**（绝不写入 `localStorage` 或 URL）；仅当用户主动勾选「仅在当前标签页记住」时才写入 `sessionStorage`；
4. 解锁后顶部栏提供「退出 / 切换令牌」按钮，一键清空内存与 `sessionStorage` 回到锁定状态。

<DocShot
  src="/images/screenshots/standalone-token-unlock.png"
  alt="独立部署 401 访问令牌解锁页"
  caption="图 7：独立服务端 STATIC_TOKEN 模式下的 401 访问令牌解锁页——默认仅存内存闭包，绝不写入 localStorage"
/>
