# 可视化控制台使用指南

> **场景痛点**：团队在选型时非常关注控制台到底好不好用——日常如何新建/编辑任务、怎么维护节假日排除日历与零代码 HTTP 任务、如何编排带条件分支与断点续跑的 DAG 工作流、怎么审计配置变更并一键回滚、广播任务如何逐节点排障重跑、几万行日志浏览器会不会卡死，以及独立部署开启令牌后浏览器怎么登录。本页全景呈现 React 19 控制台的核心视图与全部交互细节。

::: tip 🌐 在线演示环境（纯只读观摩）
官方云端已部署 `ateng-job-server v1.1.0`（开启 `ACCESS_TOKEN` 分级托管鉴权、PostgreSQL 与 S3 实时日志），可直接访问 [`http://103.236.89.156:38180/ateng-job/`](http://103.236.89.156:38180/ateng-job/) 并粘贴以下**纯只读体验令牌**免安装体验：

```text
ajk_p5XJdJlA-1QzFuzJNPH-rpN3zSWmmSNgLuG11JGlDfk
```

- **权限范围**：仅开放 `ateng-job:read` + `ateng-job:log:read`，数据域严格限定 `allowedWorkerGroups = ["demo"]` 且 `canManageTokens = false`；
- **界面表现**：解锁后顶栏将自动显示「只读」与 `demo` 徽标，侧栏隐藏「访问令牌」管理入口，所有写/删/触发/取消操作均在前端收敛并由后端强制返回 `403`，直观呈现独立服务端最小权限隔离机制。
:::

## 1. 核心视图全景

### 1.1 运行大盘（`/#/` 默认首页 / `/#/overview`）

聚合展示当前 `TenantScope` 与顶栏全局 `WorkerGroup` 视角下所选时间窗（`近 15m` / `近 1h` / `近 24h` / `近 7d` 或自定义精确到秒区间，上限 31 天，支持 30 秒自动刷新并自动推进相对滑动时间窗）的关键指标：
- **可下钻 KPI 概览卡片与待处理异常焦点**：总执行次数、有效执行成功率（`SUCCEEDED / (SUCCEEDED + FAILED)`，0 样本明确显示 `—` 避免误导）、活跃执行数（`PENDING` + `RUNNING`）、失败/超时计数与在线 `WorkerNode` 容量汇总均支持一键点击下钻至对应已预填筛选视图；同屏提供**「待处理异常焦点」**面板，聚焦近期失败执行（支持原地打开日志/详情抽屉）与连续失败或缺少在线节点的异常任务定义；
- **可下钻双轴趋势图**：按需懒加载 **Apache ECharts 6** 渲染时序桶吞吐量柱状图与有效成功率折线图（0 有效终态空桶自动断线留空不画虚假 100%，点击任意时间桶柱/折线直接下钻该时段执行明细），自动适配浅色/深色主题与窄宽嵌入容器尺寸。

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 运行大盘视图"
  caption="图 1：运行大盘——「近 24h」高亮时间窗、KPI 卡片、侧栏导航与 ECharts 6 双轴趋势图（亮/暗双主题）"
/>

### 1.2 任务定义（`/#/definitions`）

- **多维筛选与分级健康告警**：按关键字、工作组、触发类型（`CRON` / `FIXED_RATE` / `FIXED_DELAY` / `MANUAL`）与启停状态筛选；精准区分**「无在线执行节点」**（琥珀色，冷启重连期免误报）与**「处理器未注册」**（红色，代码侧已下线）两级告警徽标，并与 `SHARDING` / `BROADCAST` / `HttpJob` 徽标同行紧凑对齐；
- **多选批量启停**：支持跨行勾选与全选/半选，顶部浮出批量操作栏一键「批量启用」或「批量停用」（对接 `POST /definitions/batch-enable` / `batch-disable`），并清晰呈现逐项成功数与失败原因明细；
- **新建与乐观锁编辑抽屉**：支持切换 **`CLUSTER` / `BROADCAST` / `SHARDING` 执行模式**（选择 `SHARDING` 动态切片时可配置 `shardMaxConcurrency` 单父作业并行分片上限、`shardFailFast` 失败快速止损与 `shardReduceOnPartialFailure` 部分失败仍执行汇总）、绑定 **排除日历（`calendarKey`）** 并联动 **6 位 Cron + IANA 时区未来 5 次实时预演**（自动跳过排除窗口），携带 `version` 乐观锁与可选变更原因提交，防止多人同时编辑互相覆盖；
- **零代码 `HttpJob`（`ateng.http`）专属配置表单**：当处理器选择 `ateng.http` 时，自动切换为结构化 HTTP 请求与确定性 JSONPath 断言表单（支持与原始 JSON 一键无损双向切换），并常驻提醒使用 `${ENV_VAR}` 环境变量占位符替代明文密钥；
- **原地三 Tab 任务详情抽屉与任务↔执行闭环**：点击任意任务行即可展开「配置概览 / 最近执行 / 配置修订」三合一抽屉，同屏查阅运行态势（`runningCount`、连续失败数、上次触发时刻）、最近执行历史与 Append-Only 修订时间轴；在「最近执行」页签中点击单条记录可直接原地弹出执行详情与实时 SSE 日志抽屉，无需跳转菜单再手动搜索任务名；
- **变更修订与一键追加式回滚**：明确区隔「执行历史」与「配置修订（`DefinitionRevision`）」入口，支持中文字段级 Diff 高亮与携带乐观锁一键追加式回滚；
- **首帧零闪跳触发弹窗与内置 `HttpJob` 表单**：点击「手动触发」直接复用列表已有 DTO Schema 与默认参数首帧秒开（无二次渲染闪跳），内置 `ateng.http` 自动复用专用结构化 HTTP/断言表单，普通 DTO 表单对含缺失/联合类型的单个字段自动降级为单字段 JSON 输入框而非整表单回退；触发成功后支持弹窗内实时状态追踪、原地查看执行详情/日志、取消或再次触发。

<DocShot
  src="/images/screenshots/definitions-light.png"
  dark-src="/images/screenshots/definitions-dark.png"
  alt="任务定义列表与批量操作"
  caption="图 2：任务定义页——同屏展示 SHARDING（≤4）、BROADCAST、HttpJob 徽标、排除日历徽章与筛选栏（亮/暗双主题）"
/>

<DocShot
  src="/images/screenshots/definitions-batch-actions.png"
  alt="任务定义多选批量启停操作栏"
  caption="图 3：多选勾选后自动展开批量操作栏，支持一键批量启用/停用并返回逐项结果"
/>

<DocShot
  src="/images/screenshots/definition-sharding-form.png"
  alt="任务定义编辑抽屉中的 DynamicSharding 治理参数区"
  caption="图 4：选择 SHARDING 模式后自动呈现动态切片治理参数区（单父并行分片上限、失败快速止损、部分失败仍汇总）与排除日历联动 Cron 预演"
/>

<DocShot
  src="/images/screenshots/definition-http-job-form.png"
  alt="HttpJob 结构化请求与确定性 JSONPath 断言编辑抽屉"
  caption="图 5：选择 ateng.http 后自动切换结构化 HTTP 表单——内置 ${ENV_VAR} 安全提示、Header/Query 编排与 JSONPath 断言"
/>

<DocShot
  src="/images/screenshots/definition-revisions-diff.png"
  alt="任务定义三 Tab 详情抽屉中的配置修订、字段 Diff 与一键回滚"
  caption="图 6：任务定义三 Tab 详情抽屉「配置修订」页签——展示 Append-Only 修订时间轴、红/绿字段级 Diff 高亮与一键追加式回滚"
/>

### 1.3 排除日历（`/#/calendars`）

- **4 类结构化排除规则可视化编排**：支持固定日期（`excludedDates`，如法定节假日）、每周星期（`excludedDaysOfWeek`，快捷勾选周末）、每日排除时段（`excludedDailyWindows`，支持跨午夜维护窗如 `22:00:00~06:00:00`）与精确日期时间区间（`excludedRanges`），配合 IANA `zoneId` 零脚本精确生效；
- **`global` 公共域只读隔离与引用保护**：平台公共 `global` 日历对普通租户清晰标记「只读」并仅允许 `ateng-job:tenant:admin` 维护；删除仍被任务定义引用的日历时直接展示服务端 `409 CALENDAR_IN_USE` 引用保护提示；
- **年度节假日批量 JSON 导入导出**：一键导出当前租户或指定日历为标准 JSON 封套文件，并支持本地文件选择或粘贴 JSON 预校验后批量导入（可选覆盖策略）。

<DocShot
  src="/images/screenshots/calendars-list.png"
  alt="排除日历管理列表视图"
  caption="图 7：排除日历页——同屏展示租户私有日历与 global 平台公共只读日历、4 类规则概览、引用计数与导入导出入口"
/>

<DocShot
  src="/images/screenshots/calendar-form-drawer.png"
  alt="排除日历四类规则可视化编辑抽屉"
  caption="图 8：排除日历编辑抽屉——零脚本可视化编排固定日期、每周星期、跨午夜每日维护时段与精确时间区间"
/>

### 1.4 执行历史与实时 SSE 日志终端（`/#/executions`）

- **精确到秒 `DateTimeRangePicker`、URL 双向同步与按节点筛选**：所有筛选条件与分页支持双向 URL 同步（刷新或分享链接精准复现视图），支持快捷时间窗与精确到秒起止时间，结合定义键、工作组、执行节点（`leaseOwner`）、**执行形态（`executionKind`）**、**「仅看主/父执行」默认防噪音开关**、6 态状态、`triggerSource`、`bizKey`（含按 `bizKey` 快捷取消）与 `traceParent` 精准检索，并支持 5 秒自动刷新与在途耗时实时跳动；
- **广播父子聚合进度与单节点定向重跑**：列表内对 `BROADCAST_PARENT` 实时展示节点完成进度条与成功/失败聚合徽标；详情抽屉内嵌各目标节点（`targetNodeId`）子执行明细，支持一键跳转单节点实时 SSE 日志流、对失败或终态子节点发起单节点定向重跑，并在目标节点已下线时给出清晰 `409 TARGET_NODE_OFFLINE` 冲突反馈；
- **`DynamicSharding` 分段堆叠进度条、快照复用与行内 `output_json` 预览**：列表与详情抽屉均对 `SHARD_PARENT` 展示可访问的分段堆叠着色进度条（绿/红/琥珀/蓝/灰）；抽屉内嵌 0-based 索引（`索引 0 / 共 8 片`）分页分片表，清晰区隔紫色**「复用快照」**（零重算，点击日志直达原分片）与琥珀色**「补跑」**分片，支持行内展开/收起格式化 `output_json` 预览，并提供品牌胶囊样式的「返回父切片实例」「溯源原父实例」与一键**「续跑失败分片」**（完整开发指南见 [动态切片批处理](./dynamic-sharding.md)）；
- **执行详情抽屉与不可变重跑**：查看入参快照、结构化输出 `outputJson`（一键复制）、结果摘要、完整错误码/错误堆栈与尝试次数；点击「人工重跑」可覆写入参 JSON、指定新 `bizKey` 与延迟时间 `delayMs`，派生全新不可变 `executionId`；对 `PENDING`/`RUNNING` 实例支持二次确认协作取消；
- **50,000 行原生 SSE 实时日志终端**：
  - 使用原生 `fetch() + ReadableStream + TextDecoderStream` 携带 `Authorization`、`X-Tenant-Id` 与 `Last-Event-ID` 断点续传；
  - 结合前端环形缓冲（`50,000` 行上限）、`requestAnimationFrame` 微批合帧与 `@tanstack/react-virtual` 动态行高虚拟滚动，持续接收数万行日志不掉帧；
  - 内置默认开启的**「自动换行」**开关、高对比度 Attempt/行号、日志级别筛选、**保留上下文高亮跳转（`上一个 / 下一个` 命中计数）与「仅看命中行」双模检索**、全屏日志模式、单行复制、终态自动隐藏「暂停跟随」、跳至顶部/底部与手动重拉；
- **一键导出纯文本 `.log` 文件**：点击「导出日志（.log）」自动分页拉取全部 `1..latestAttempt`（并检测导出期间是否新增重试 Attempt），生成带时间戳、尝试号与日志级别的 UTF-8 LF 纯文本日志文件供离线归档或发给研发排障。

<DocShot
  src="/images/screenshots/executions-history.png"
  alt="执行历史与精确到秒时间窗选择器"
  caption="图 9：执行历史页——executionKind 与「仅看主/父执行」筛选、切片/广播分段堆叠进度条、6 态状态徽标与触发来源追踪"
/>

<DocShot
  src="/images/screenshots/execution-sharding-failed.png"
  alt="部分失败的 SHARD_PARENT 详情抽屉与分段堆叠进度条"
  caption="图 10：动态切片失败父实例抽屉——75% 绿 + 25% 红分段堆叠进度条、0-based 分片明细与右上角一键「续跑失败分片」"
/>

<DocShot
  src="/images/screenshots/execution-sharding-resumed.png"
  alt="续跑成功的 SHARD_PARENT 详情抽屉与行内 output_json 展开预览"
  caption="图 11：续跑成功父实例抽屉——同屏区分紫色「复用快照」与琥珀色「补跑」分片，并支持行内免跳转展开格式化 output_json 预览"
/>

<DocShot
  src="/images/screenshots/execution-broadcast-children.png"
  alt="广播父执行详情抽屉与目标节点子执行明细"
  caption="图 12：广播父执行详情抽屉——逐节点展示子执行终态、TARGET_NODE_OFFLINE 告警与单节点「子日志」「定向重跑」入口"
/>

<DocShot
  src="/images/screenshots/execution-sse-logs.png"
  alt="执行详情抽屉与原生 SSE 实时日志终端"
  caption="图 13：执行详情抽屉——跨 Attempt #1/#2 原生 SSE 分级着色终端（默认自动换行、高对比度行号与一键导出 .log）"
/>

### 1.5 工作流编排与断点续跑（`/#/workflows`）

> **场景痛点**：跨多步任务的编排流程既需要在控制台可视化拖拽连线、按上游 `output_json` 走条件分支并在失败后从断点续跑，又不能拖慢默认任务定义与执行历史页面的首屏加载体积。

- **按需懒加载 `@xyflow/react` 画布与零依赖自动布局**：仅在打开「工作流编排」画布或运行追踪抽屉时按需加载独立异步 chunk（默认首屏 JS/CSS 零 `@xyflow/react` 代码），并内置纯 TypeScript 分层拓扑自动排版（一键消除节点重叠与交叉）与前端即时 Kahn 环路/条件边校验；
- **三类节点与条件路由可视化编排**：
  - **`TASK` 节点**：绑定同租户已有 `JobDefinition`，自动复用 DTO JSON Schema 表单并提示 `${workflow.input.*}` / `${nodes.<id>.output.*}` 模板变量注入，支持配置 `joinPolicy`（`ALL_SUCCESS` / `ALL_ACTIVE_SUCCESS` / `ALL_DONE`）；
  - **`CONDITION` 节点**：内置可视化 `RULE_TREE` 条件构造器（支持嵌套 `all`/`any`/`not` 与全部 11 种操作符，无需任何脚本引擎），并按 `/bootstrap` 返回的 `capabilities.celExpression` 开关条件解锁 `CEL` 表达式编辑器，且自动维护分支目标与 DAG 出边双向一致；
  - **`DELAY` 节点**：配置正整数延迟时长（上限 366 天），运行至该节点自动进入 `WAITING_DELAY` 定时挂起；
- **服务端预检、修订审计与一键回滚**：保存前可调用 `POST /workflows/validate` 做服务端二次强校验；列表提供 `WorkflowRevisionsDrawer` 展示 Append-Only 变更时间轴、字段与 `dagDiff`（增删改节点与边），支持携带乐观锁 `version` 一键追加式回滚至任意历史版本；
- **运行态 7 态可视化追踪与一键「断点续跑」**：
  - 点击「手动触发」填写工作流 `input` JSON 与可选 `bizKey` 后自动弹出运行追踪抽屉，画布按节点 7 态（`PENDING` / `RUNNING` / `WAITING_DELAY` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `SKIPPED`）实时着色；
  - 点击任意 `TASK` 节点即可预览该节点结构化 `output_json` 与错误详情，并一键打开 `ExecutionDetailDrawer` 查看原生 SSE 实时日志流；
  - 对运行中实例支持受 `ateng-job:execution:cancel` 控制的协作取消；对终态 `FAILED` / `CANCELLED` 实例提供受 `ateng-job:execution:trigger` 控制的一键**「断点续跑」**（默认从失败/未达节点续跑，亦支持多选自定义 `fromNodeIds` 与勾选 `overrideInput` 覆写入参），派生全新不可变 `WorkflowRun`，上游已成功节点直接带「复用快照」徽标跳过重算。

最小可运行 DAG 定义示例（可直接通过控制面 API 或控制台画布编排保存）：

```json
{
  "nodes": [
    { "id": "prepare", "type": "TASK", "definitionKey": "wf-step-prepare" },
    {
      "id": "route",
      "type": "CONDITION",
      "matchMode": "FIRST_MATCH",
      "branches": [
        {
          "name": "VIP 通道",
          "expressionType": "RULE_TREE",
          "expression": "{\"path\":\"$.nodes.prepare.output.tier\",\"op\":\"==\",\"value\":\"VIP\"}",
          "targetNodeId": "vip_ship"
        }
      ],
      "defaultTargetNodeId": "std_ship"
    },
    { "id": "vip_ship", "type": "TASK", "definitionKey": "wf-step-vip-ship" },
    { "id": "std_ship", "type": "TASK", "definitionKey": "wf-step-standard-ship" },
    { "id": "notify", "type": "TASK", "definitionKey": "wf-step-notify", "joinPolicy": "ALL_ACTIVE_SUCCESS" }
  ],
  "edges": [
    { "from": "prepare", "to": "route" },
    { "from": "route", "to": "vip_ship" },
    { "from": "route", "to": "std_ship" },
    { "from": "vip_ship", "to": "notify" },
    { "from": "std_ship", "to": "notify" }
  ]
}
```

预期结果：触发运行后 `prepare` 产出 `{"tier":"VIP"}`，`route` 命中 VIP 通道并将 `std_ship` 标记为 `SKIPPED`；若 `vip_ship` 首次失败，点击「断点续跑」派生新 `WorkflowRun` 时 `prepare` 显示「复用快照」徽标、`route` 沿用历史成功路由结果跳过重算、`vip_ship` 重跑成功并触发 `notify` 经 `ALL_ACTIVE_SUCCESS` 汇聚收口为 `SUCCEEDED`（完整编程模型与跨组权限规则见 [轻量工作流 DAG 与断点续跑](./workflow-dag.md)）。

<DocShot
  src="/images/screenshots/workflow-editor-light.png"
  dark-src="/images/screenshots/workflow-editor-dark.png"
  alt="工作流可视化编排画布与双引擎条件检查器（亮/暗双主题）"
  caption="图 14：@xyflow/react 工作流编排画布——一键自动排版、可按需展开的紧凑小地图、服务端预检与右侧 CEL / RULE_TREE 条件检查器（亮/暗双主题）"
/>

<DocShot
  src="/images/screenshots/workflow-run-resumed-light.png"
  dark-src="/images/screenshots/workflow-run-failed-dark.png"
  alt="工作流 7 态运行追踪与不可变断点续跑画面（亮/暗双主题）"
  caption="图 15：工作流运行追踪抽屉——7 态节点实时着色、紫色「复用快照」零重算标识、结构化 outputJson 预览与底部 DAG 拓扑序明细表（亮/暗双主题）"
/>

### 1.6 条件「日志检索」（`/#/log-search`）

- **按需零侵入挂载**：仅当后端装配支持 `SearchableJobLogStore` 的外部日志存储插件（如 `ateng-job-plugin-log-es` 或 `ateng-job-plugin-log-clickhouse`）且 `GET /api/v1/bootstrap` 返回 `capabilities.logSearch = true` 时，侧边栏才自动展示**「日志检索」**菜单；默认纯数据库部署自动隐藏该入口，直访路由亦给出清晰的降级引导；
- **多维全文检索、自动换行与安全关键词高亮**：支持按关键词（空格分词）、`definitionKey`、`workerGroup`、日志级别（`INFO` / `WARN` / `ERROR` / `SYSTEM`）与精确到秒的 `DateTimeRangePicker` 时间窗分页检索（强受 `ateng-job:log:read`、租户域与 `allowedWorkerGroups` 隔离约束）；默认开启**「自动换行」**防止长 JSON/URL 裁切右侧列，并以纯文本高对比度 `<mark>` 高亮命中词段；
- **点击命中直达执行上下文**：点击任意命中行或「查看上下文」即可携 `executionId`、`attempt` 与 `seq` 深链直达 `/#/executions` 展开该执行实例的实时日志终端并自动滚动高亮定位到目标日志行。

<DocShot
  src="/images/screenshots/log-search-light.png"
  dark-src="/images/screenshots/log-search-dark.png"
  alt="跨工作组全局全文日志检索与关键词高亮（亮/暗双主题）"
  caption="图 16：全局日志检索页——按批次关键字一次性跨越 settlement / risk / etl 多个工作组命中并 <mark> 高亮，支持默认自动换行防裁切与一键回溯 SSE 上下文（亮/暗双主题）"
/>

### 1.7 集群节点观测与离线治理（`/#/nodes`）

- **默认聚焦在线与全局摘要卡**：列表默认选中「在线（`ONLINE`）」快速筛选胶囊并可一键切至「全部 / 离线」，顶部 4 张摘要卡始终反映所选工作组维度的全集群真实统计（点击卡片即可快速切换在线/离线视角）；
- **服务端统一时钟校准**：借助 `GET /api/v1/bootstrap` 与 `GET /api/v1/nodes` 返回的 `serverTimeMs` 自动校准浏览器时钟偏移，确保心跳距今、启动时长与在途耗时准确无误；
- **节点详情抽屉与排障下钻**：点击任意 `WorkerNode` 行即可展开详情抽屉，查看下线原因（明确区分 `GRACEFUL_SHUTDOWN` 优雅停机与 `HEARTBEAT_TIMEOUT` 心跳超时）、只读进程运行环境元数据（`appName`/`appVersion`/`sdkVersion`/`pid`/`port`/`javaVersion`/`osName`/`virtualThreadsActive`）、可搜索的已注册 `JobHandler` 清单、当前在途执行与近期历史执行（原地预览日志或一键跳往执行历史按 `leaseOwner` 筛选）；
- **受控离线节点清理**：具备 `ateng-job:definition:write` 权限（且受 `allowedWorkerGroups` 约束）的操作员可在节点详情或列表页手工删除单个离线节点或一键「清理全部离线节点」，在线节点受服务端 `409 Conflict` 硬保护不可删除。

<DocShot
  src="/images/screenshots/nodes-cluster.png"
  alt="集群节点监控与离线治理视图"
  caption="图 17：集群节点页——顶部全局摘要卡与在线/全部/离线切换胶囊，同屏观测纯控制面节点、DIRECT_JDBC / HTTP_PULL 节点、优雅停机/心跳超时区分与一键「清理全部离线节点」"
/>

<DocShot
  src="/images/screenshots/node-detail-drawer.png"
  alt="集群节点 V004 详情抽屉与进程运行环境元数据"
  caption="图 18：节点详情抽屉（V004）——展示进程运行环境元数据（appName / sdkVersion / port / pid / Java / 虚拟线程）、可检索已注册 JobHandler 清单与近期关联执行下钻"
/>

### 1.8 条件「访问令牌」管理（`/#/access-tokens`，仅独立服务端 `ACCESS_TOKEN` 非嵌入态）

- **严格条件挂载与零侵入隔离**：仅当独立服务端 `ateng-job-server` 开启 `ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN`、控制台处于**非 `?embed=1` 独立访问态**且当前凭据为环境变量引导根令牌或具备 `canManageTokens=true` 的全局管理员令牌（`/bootstrap` 返回 `capabilities.accessTokens = true`）时，左侧「基础设施」分组才会挂载第 8 视图**「访问令牌」**；嵌入式业务宿主、嵌入 `iframe` 与普通托管令牌自动隐藏且前端直访自动拦截；
- **环境变量引导根令牌只读保护卡**：页面顶部醒目展示由 `ATENG_JOB_SERVER_STATIC_TOKEN` 注入的引导根令牌状态与主体标识，系统硬保护不可在界面编辑、降权或吊销，确保多副本集群永不锁死；
- **免重启签发、快捷预设与防越权守卫**：点击「签发访问令牌」抽屉可一键套用「只读体验」「值班触发」「全权运维」快捷预设、细粒度勾选 6 项权限原子、限定 `allowedWorkerGroups` 数据域与有效期；仅当同时勾选全部 6 项权限且不限工作组时才允许开启 `canManageTokens`（防越权提权）；
- **一次性 `ajk_` 明文弹窗与多副本 0 秒吊销**：签发成功后以居中模态弹窗展示**唯一一次可见**的 `ajk_` 高熵明文令牌与 `Authorization: Bearer` 示例（数据库仅存前 12 位公开前缀与 `UNIQUE(token_hash)` SHA-256 哈希）；列表中支持在线编辑元数据（不改 `principalId` 与密钥值）及二次确认永久吊销，全集群副本 0 秒即时生效并保留审计留痕。

<DocShot
  src="/images/screenshots/access-tokens-light.png"
  dark-src="/images/screenshots/access-tokens-dark.png"
  alt="独立服务端托管访问令牌管理视图（亮/暗双主题）"
  caption="图 19：独立服务端 ACCESS_TOKEN 访问令牌管理页——顶部引导根令牌保护卡、多态筛选与涵盖全权管理员/值班触发/只读受限组/已吊销留痕的完整明细表（亮/暗双主题）"
/>

<DocShot
  src="/images/screenshots/access-token-reveal-dialog.png"
  alt="签发访问令牌后的一次性明文展示与复制弹窗"
  caption="图 20：签发访问令牌成功弹窗——仅展示这一次 ajk_ 明文令牌与 Authorization Header 示例（数据库仅落盘 SHA-256 哈希）"
/>

## 2. 侧栏三态、外观主题、权限裁剪与顶栏只读/工作组徽标

- **侧栏三态（`expanded` / `collapsed` / `hidden`）**：
  - 独立打开控制台时，点击左下角折叠按钮可在**完整展开（`expanded`）**与**图标窄栏（`collapsed`）**之间平滑切换（锁死图标垂直中轴线避免视觉跳动）；
  - 嵌入企业宿主门户时，宿主可通过 `@atengk/job-embed` 传入 `sidebar: 'hidden'` 或动态调用 `bridge.setSidebar('hidden')` 完全隐藏控制台自带侧栏，由宿主门户统一左侧导航驱动路由，彻底避免“双侧栏”冗余；
- **三态外观主题（`system` / `light` / `dark`）**：独立态支持跟随系统、亮色、暗色三态循环切换，并通过浏览器的多标签页 `storage` 同步（仅存主题偏好，绝不存任何凭据）；嵌入态则由宿主通过 `theme` / `primaryColor` / `density` 显式托管；
- **全局 `WorkerGroup` 视角、`Cmd/Ctrl+K` 命令面板与可点击权限详情**：顶栏新增全局工作组切换器（自动联动运行大盘、任务定义、执行历史、工作流、集群节点与日志检索），支持 `Cmd/Ctrl+K` 全局快捷跳转任意页面或直搜任务定义；点击顶栏身份胶囊可展开完整中文权限明细弹窗（含已授权与缺失权限及允许工作组范围），切换到非默认租户时自动展示醒目租户提示条；
- **按 6 项权限原子实时裁剪与全模式顶栏范围徽标**：前端从 `GET /api/v1/bootstrap` 获取当前主体的权限集合、`allowedWorkerGroups` 与 `TenantScope` 列表——无 `definition:write` 隐藏新建/编辑/启停/批量操作按钮并展示只读锁提示条，无 `execution:trigger` 隐藏触发与重跑，无 `log:read` 隐藏日志页签，单租户模式下自动隐藏租户切换下拉框；在**嵌入式与独立态全部鉴权模式**下，若主体仅含只读权限（`read` / `log:read`），顶栏身份胶囊自动点亮琥珀色**「只读」**徽标；若绑定了工作组数据域白名单，同步展示 **`组: <group>`** 范围徽标（多组自动紧凑折叠并支持悬浮查看全量）。

<DocShot
  src="/images/screenshots/readonly-scoped-topbar.png"
  alt="只读且限定 demo 工作组凭据的控制台顶栏徽标与权限裁剪画面"
  caption="图 21：受限只读凭据视图——顶栏清晰标识「只读」与「组: demo」徽标，侧栏自动隐藏「访问令牌」，任务定义页仅呈现授权工作组并锁定全部写入口"
/>

## 3. 独立部署访问令牌解锁页（`STATIC_TOKEN` / `ACCESS_TOKEN` / 复合模式）

当以独立服务端 `ateng-job-server` 启动并配置 `ATENG_JOB_SERVER_AUTH_MODE=STATIC_TOKEN`、`ACCESS_TOKEN` 或 `TRUSTED_HEADER_OR_ACCESS_TOKEN`（直连访问通道）时，直接在浏览器打开控制台（非 `?embed=1` 模式）：

1. 未携带令牌访问控制台时，服务端自动在页面 `<meta name="ateng-job-auth-mode" content="server-static-token" />` 或 `server-access-token` 声明认证模式，前端直接渲染专用**「访问令牌解锁」**页，实现 **0 次 `/api/v1/bootstrap` 401 探测红错**；
2. 支持直接粘贴引导根令牌或受限托管 `ajk_` 令牌（兼容带 `Bearer ` 前缀文本），提供明文显隐开关，校验失败提示具体错误信息；
3. 令牌**默认仅驻留当前页面内存闭包**（绝不写入 `localStorage` 或 URL）；仅当用户主动勾选「仅在当前标签页记住」时才写入 `sessionStorage`；
4. 解锁后顶部栏提供「退出/切换令牌」按钮，一键清空内存与 `sessionStorage` 回到锁定状态；在 `ACCESS_TOKEN` 模式下，若当前会话凭据在后台被吊销或到达过期时间，任意控制面请求返回 `401 UNAUTHORIZED` 后前端会立即清空本地凭据并平滑回落解锁页提示重新输入。

<DocShot
  src="/images/screenshots/standalone-token-unlock.png"
  alt="独立部署 STATIC_TOKEN / ACCESS_TOKEN 访问令牌解锁页"
  caption="图 22：独立服务端 STATIC_TOKEN / ACCESS_TOKEN / 复合模式直连通道下的访问令牌解锁页——零 401 预探测直达，支持引导根令牌与托管 ajk_ 令牌，默认仅存内存闭包"
/>
