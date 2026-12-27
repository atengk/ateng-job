# 旗舰调度控制台前端框架对决：Vue 3 vs React 19 深度评估

> **调研基准日期**：2026-12-27  
> **关联工单**：[`atengk/ateng-job#10`](https://github.com/atengk/ateng-job/issues/10)（承接 [`#3`](https://github.com/atengk/ateng-job/issues/3) 跨框架嵌入结论，直接支撑 [`#8`](https://github.com/atengk/ateng-job/issues/8) 前端技术栈与交付形态拍板）  
> **评估背景**：`ateng-job` 已确立“嵌入式极简起步 + 插件化云原生升维”的 Apache-2.0 全开源融合定位，并以“单 Jar 内置静态 SPA + 免登通信 `iframe`”作为跨框架嵌入主力形态。在此前提下，本文跳出早期“Web Component 导出优先”的单一视角，基于 2026 年底一手仓库源码、npm 生态指标与真实生产构建包体实测，对 **Vue 3（3.5.x）** 与 **React 19（19.3.x）** 展开无预设偏见的正面评估。

---

## 1. 核心结论速览

1. **全球顶级调度平台选型高度向 React 收敛，但 Vue 3 同样跑通了 3 万星级旗舰标杆**：一手查证 12 个主流调度/编排平台源码仓库 `package.json` 显示，欧美一线现代调度台中 **8 个采用 React**（`Airflow 3`、`Prefect ui-v2`、`Trigger.dev`、`Hatchet`、`Inngest`、`Dagu`、`BullBoard`、`RiverUI`），其中 **`Prefect` 已于 2026-07-29 正式完成从 Vue 3 到 React 19 的全面切换**（[`PrefectHQ/prefect#15512`](https://github.com/PrefectHQ/prefect/issues/15512)）；但 **`Kestra`（30.6k ★）** 以 `Vue 3.5 + Element Plus + @xyflow/vue + ECharts 6` 稳定运行大型云原生编排台，证明框架本身并非旗舰体验的硬天花板。
2. **`@xyflow/vue` 已于 2026-11-16 正式合入 `xyflow/xyflow` 成为内核对等成员，但周边生态与成品模板仍落后 `@xyflow/react` 一个数量级**：源码实查证实 `@xyflow/vue@2.1.0`（135 文件）与 `@xyflow/react@13.1.0`（131 文件）共用 `@xyflow/system@1.0.2` 内核，Sub Flows、MiniMap、NodeResizer、NodeToolbar、EdgeToolbar、dagre/elk 布局等核心能力均已齐备（对 M3 轻量 JSON DAG 画布“功能够用”）；但两者 npm 周下载量相差 **600 倍**（2,378 万 vs 3.96 万），且官方 **React Flow UI（`reactflow.dev/ui`）** 现成节点/工具条模板 **100% 仅限 React**。
3. **单 Jar 压缩包体不再是淘汰 React 19 的否决项，真正决定体量与依赖树洁净度的是 UI 底座选型**：本机基于 `esbuild 0.28.2` 对 2026-12 最新正式版实测显示，整站完整控制台骨架（框架 + 路由 + 状态 + UI 核心 9 件套 + `@xyflow` + 虚拟滚动 + `ECharts 6` 按需引入）打包后，`React 19 + Base UI (shadcn/ui)` 为 **`459.6 kB gzip`**，反而比 `Vue 3 + Naive UI`（`487.3 kB gzip`）还轻 28 kB；即便最重的 `React 19 + Ant Design v6`（`655.0 kB gzip`）也仅比 `Vue 3 + Reka UI`（`346.0 kB gzip`）多出约 309 kB，对 Spring Boot 单 Jar 而言占比极微。更关键的生态演进是：**`@base-ui/react@1.10.0`**（单包仅 5 个直接依赖，现已成 `shadcn/ui` 新项目默认无头底座）彻底终结了过往 React 侧动辄引入 17~22 个零散 `@radix-ui/*` 依赖的碎片化顽疾。
4. **`iframe` 主形态下两端跨框架嵌入能力完全拉平，真正分水岭在于“是否保留国内 Vue 3 原生组件包战略期权”**：在“单 Jar 静态 SPA + `postMessage` 免登与主题同步 `iframe`”架构下，Vue 3 与 React 19 对任意宿主（Vue / React / Angular / 传统后端模板）的交付体验完全等价。**选 Vue 3** 保留未来面向国内 Spring Boot + Vue 3（含 `ateng-vue`、`RuoYi-Vue3`、`SoybeanAdmin` 等）宿主发布同生态原生组件包的期权；**选 React 19** 则放弃 Vue 原生组件包期权，换取全球最强调度台生态同源度、原生 TSX 零中间层类型推导、最高 AI 一次性生成高审美界面直出率与 `React Flow UI` 现成资产红利。
5. **不存在“绝对唯一正确答案”，决策应按两条清晰优先级落锤**：
   - 若定位 **“对标全球旗舰现代调度台 + 坚定以单 Jar SPA & 免登 `iframe` 一统跨框架嵌入 + 最大化 AI Agent 编码上限与 M3 DAG 生态红利”**，**React 19** 是综合上限更高的选择；
   - 若定位 **“深度贴合国内 Java + Vue 3 生态 + 保留未来输出 Vue 原生组件包期权 + 追求官方全家桶（Vue + Router + Pinia）零碎片化的单人维护舒适度”**，**Vue 3.5** 是综合风险更低、人效极佳的选择。

---

## 2. 全球顶级现代调度与工作流控制台前端栈一手实证

为跳出主观臆断，本节直接读取 12 个全球及国内代表性调度/工作流平台官方开源仓库的 `package.json`（采样基准日 `2026-12-27`），还原一线生产项目的真实选择。

### 2.1 一线开源调度控制台技术栈全景表

| 平台名称 | GitHub Stars（2026-12） | 前端主框架 | UI 组件 / 样式底座 | DAG / 拓扑画布 | 表格 / 虚拟滚动 | 图表与代码查看 | 一手源码依据 |
| :--- | :---: | :--- | :--- | :--- | :--- | :--- | :--- |
| **Apache Airflow 3** | 48,093 | **React 19.3.1**（含 React Compiler 1.0） | Chakra UI v3 (`~3.38.0`) + Emotion | **`@xyflow/react@^13.0.3`** + `elkjs@^0.12.2` | `@tanstack/react-table@9` + `@tanstack/react-virtual@3` | Chart.js 4 + Monaco 0.58 | [`airflow/ui/package.json`](https://github.com/apache/airflow/blob/main/airflow-core/src/airflow/ui/package.json) |
| **Kestra** | 30,614 | **Vue 3.5.44**（Pinia 4 + Vue Router 5） | 自研 Design System（底层 **`element-plus>=2.13.5`**） | **`@xyflow/vue@^2.0.3`** + `dagre` | `vue-virtual-scroller@3` | **`echarts@^6.1.0`** + Monaco 0.58 | [`kestra/ui/package.json`](https://github.com/kestra-io/kestra/blob/develop/ui/package.json)、[`design-system/package.json`](https://github.com/kestra-io/kestra/blob/develop/ui/packages/design-system/package.json) |
| **Prefect（V2 默认 UI）** | 24,386 | **React 19.3.1**（自 Vue 3 迁移完成） | Tailwind CSS v4 + **shadcn/ui**（22 个 `@radix-ui/*`） | 自定义 Canvas/Graph + 依赖视图 | `@tanstack/react-table@9` + `@tanstack/react-virtual@3` | Recharts 3 + CodeMirror 6 | [`prefect/ui-v2/package.json`](https://github.com/PrefectHQ/prefect/blob/main/ui-v2/package.json)、[`#15512`](https://github.com/PrefectHQ/prefect/issues/15512) |
| **Windmill** | 19,272 | Svelte 5.55 + SvelteKit | Tailwind CSS v3 + Melt UI | `@xyflow/svelte@^1.0.0` | `@tanstack/svelte-table` + `svelte-tiny-virtual-list` | AG Charts + Chart.js + Monaco/xterm | [`windmill/frontend/package.json`](https://github.com/windmill-labs/windmill/blob/main/frontend/package.json) |
| **Trigger.dev** | 17,020 | **React 18.2** + Remix v2 | Tailwind CSS v4 + **4 套无头库混用**（Radix / Ariakit / Headless UI / React Aria） | 时间线 Trace 树为主 | `@tanstack/react-table@8` + `@tanstack/react-virtual@3` | Recharts 2 + CodeMirror 6 | [`trigger.dev/apps/webapp/package.json`](https://github.com/triggerdotdev/trigger.dev/blob/main/apps/webapp/package.json) |
| **Hatchet** | 8,510 | **React 18.3** + TanStack Router | Tailwind CSS v3 + **shadcn/ui**（17 个 `@radix-ui/*`） | `reactflow@^11.11.4` + `dagre` | `@tanstack/react-table@8` | Recharts 2 + Monaco 0.52 | [`hatchet/frontend/app/package.json`](https://github.com/hatchet-dev/hatchet/blob/main/frontend/app/package.json) |
| **Inngest** | 6,156 | **React 18.2** + TanStack Start/Router | Tailwind CSS v3 + Radix + Headless UI | 执行步骤时间线 | `@tanstack/react-table@8` | ECharts 5 + Recharts 2 + Monaco | [`inngest/ui/apps/dashboard/package.json`](https://github.com/inngest/inngest/blob/main/ui/apps/dashboard/package.json)、[`components/package.json`](https://github.com/inngest/inngest/blob/main/ui/packages/components/package.json) |
| **Dagu** | 4,949 | **React 19.1** + React Router v7 | Tailwind CSS v4 + **shadcn/ui**（10 个 `@radix-ui/*`） | 内置 DAG 图 + 树视图 | `@tanstack/react-table@8` | Recharts 3 + `@rjsf/shadcn` + xterm + Monaco | [`dagu/ui/package.json`](https://github.com/dagu-org/dagu/blob/main/ui/package.json) |
| **BullBoard** | 3,550 | **React 19.3.1** + Rsbuild | **`@base-ui/react@^1.10.0`**（单包无头原语） | **`@xyflow/react@^12.12.1`** | 分页列表 | Recharts 3 + CodeMirror 6 | [`bull-board/packages/ui/package.json`](https://github.com/felixmosh/bull-board/blob/master/packages/ui/package.json) |
| **Temporal UI** | 456（独立 UI 仓） | Svelte 5.56 + SvelteKit | Tailwind CSS v3 + 自研组件库 | 事件历史时间线 / 紧凑视图 | 虚拟滚动 + 事件表格 | CodeMirror 6 | [`temporalio/ui/package.json`](https://github.com/temporalio/ui/blob/main/package.json) |
| **RiverUI** | 242（Go 队列官方 UI） | **React 19.3.1** + TanStack Router | Tailwind CSS v4 + Headless UI v2 | **`@xyflow/react@^13.0.3`** + `@dagrejs/dagre` | 实时队列状态流表 | 轻量化状态指示（无重图表库） | [`riverui/package.json`](https://github.com/riverqueue/riverui/blob/master/package.json) |
| **国内对照：SnailJob / PowerJob** | 831 / 206 | **Vue 3**（SnailJob）/ Vue 2.6（PowerJob） | **Naive UI** + UnoCSS（SoybeanAdmin）/ Element UI 2 | 自研简易流程编排 / `power-workflow` | 组件库内置表格 | ECharts / Monaco | [`aizuda/snail-job`](https://github.com/aizuda/snail-job)、[`PowerJob-console/package.json`](https://github.com/PowerJob/PowerJob-console/blob/master/package.json) |

### 2.2 三条极具启发意义的一手工程观察

1. **Prefect 从 Vue 3 迁移至 React 19 的真实动因（而非情绪站队）**：  
   在 [`PrefectHQ/prefect#15512`](https://github.com/PrefectHQ/prefect/issues/15512)（2024-09-27 立项，**2026-07-29 正式将 V2 设为自托管默认 UI 并关单**）中，Prefect 团队坦诚复盘迁离旧版 Vue UI 的三大根因：**① 过度自研的跨包组件/状态体系维护沉重**；**② 缺乏测试导致重构恐惧**；**③ 社区贡献门槛高**。迁往 React 19 后，他们并非靠 React 魔法取胜，而是全面换装标准化工业件：`shadcn/ui` + `TanStack Query / Router / Table v9 / Virtual` + `React Hook Form` + `Zod` + `openapi-fetch` + `Vitest / Playwright`。这给 `ateng-job` 的核心警示是：**无论选 Vue 还是 React，绝对不要自研一整套底层组件库与数据缓存轮子，必须站在标准底座之上。**
2. **Kestra（30.6k ★）与 Trigger.dev（17.0k ★）构成的“正反双镜”**：  
   - **正镜（Kestra）**：证明 `Vue 3.5 + Element Plus + @xyflow/vue + ECharts 6` 能够做出全球一流水准的深色极客云原生编排台，且 2026 年底已率先在生产升级至 `@xyflow/vue@2.0.3` 与 `echarts@6.1.0`。  
   - **反镜（Trigger.dev / Hatchet / Prefect）**：React 生态若缺乏严格的依赖白名单纪律，极易滑向**依赖碎片化**——`Trigger.dev` 在同一个应用中混用了 `@radix-ui/*`、`@ariakit/react`、`@headlessui/react`、`@react-aria/datepicker` 4 套无头原语；`Prefect ui-v2` 与 `Hatchet` 分别在 `package.json` 塞入了 22 个和 17 个 `@radix-ui/react-*` 子包。相比之下，`BullBoard` 率先迁移到单一聚合包 **`@base-ui/react@^1.10.0`**，展示了 2026 年 React 生态收敛依赖的新范式。
3. **全球一线调度控制台共性的界面信息架构（框架无关，可直接吸收）**：  
   - **低眩光暗黑优先 + 语义状态色**：Airflow 3（AIP-38 重写）、Hatchet、Trigger.dev、Kestra 均采用深炭底色配高对比语义状态色（翠绿成功、琥珀重试/延迟、绯红失败、电蓝运行中），适配长时间运维排障；
   - **“时间窗 + 分面筛选 + 全局 `Cmd+K`”顶栏**：将 `JobDefinition`、`JobExecution`、`WorkerGroup` 与时间区间联动过滤做到一屏直达；
   - **抽屉式上下文下钻**：列表行点击在右侧抽屉/分栏即时展开执行时间线（Timeline/Gantt）、入参快照与实时 SSE 日志流，避免频繁整页跳转丢失筛选上下文；
   - **OpenAPI 强类型契约驱动**：Airflow 3（`@7nohe/openapi-react-query-codegen`）与 Prefect V2（`openapi-fetch`）均由后端 OpenAPI 规范自动生成前端类型与请求函数，消灭前后端字段漂移。

---

## 3. 五维硬碰硬深度评估（Vue 3.5 vs React 19.3）

截至 2026-12-27，两大框架核心版本与生态体量一手核查如下（数据源：npm registry API 与 GitHub REST API）：

| 指标维度 | Vue 3 生态基准 | React 19 生态基准 |
| :--- | :--- | :--- |
| **最新稳定版本与发布日** | `vue@3.5.48`（2026-12-18）；`v3.6.0-rc.21`（Vapor Mode RC，2026-12-25） | `react@19.3.1` / `react-dom@19.3.1`（2026-10-14）；`babel-plugin-react-compiler@1.0.0`（2025-10-07 稳定） |
| **GitHub Stars / 活跃度** | [`vuejs/core`](https://github.com/vuejs/core)：55,540 ★（推送 2026-12-26） | [`facebook/react`](https://github.com/facebook/react)：251,655 ★（推送 2026-12-25） |
| **核心包 npm 周下载量** | `26,868,075` / 周 | `287,473,146` / 周（约为 Vue 的 **10.7 倍**） |
| **构建与测试基础工具链** | Vite 8.4 + Vitest 5 + Playwright + `vue-tsc@3.4.5` | Vite 8.4 + Vitest 5 + Playwright + 原生 `tsc` |

---

### 3.1 维度一：UI 组件底座、审美上限与动态主题同步

#### A. 候选组件底座一手体检（截至 2026-12-27）

| 组件体系 | 所属栈 | 最新版本 | GitHub Stars | 最近推送 | npm 周下载量 | 直接依赖数与构成特征 |
| :--- | :--- | :--- | :---: | :---: | :---: | :--- |
| **`shadcn/ui` + `@base-ui/react`** | React 19 | `base-ui@1.10.0` | 131,702 ★ / 11,747 ★ | 2026-12-26 / 12-27 | **35,113,633**（Base UI） | 仅 **5 个**直接依赖（`@floating-ui/*`、`@base-ui/utils` 等），组件源码落仓（64 Base UI / 63 Radix UI 组件），原生 Tailwind v4 |
| **`Ant Design v6`** | React 19 | `antd@6.7.5` | 100,783 ★ | 2026-12-27 | **5,187,034** | 47 个直接依赖（90%+ 为 Ant 官方统一发版的 `@rc-component/*` 与 `@ant-design/*`，另含 `dayjs`/`clsx`，非杂牌小包） |
| **`Element Plus`** | Vue 3 | `element-plus@2.14.10` | 27,910 ★ | 2026-12-24 | 954,486 | 15 个直接依赖（含 `lodash` + `lodash-es` + `@floating-ui/dom` + `@popperjs/core` 历史双份依赖） |
| **`Naive UI`** | Vue 3 | `naive-ui@2.45.3` | 18,653 ★ | **2026-11-14** | **207,315** | 18 个直接依赖（含 `css-render`、`date-fns`/`date-fns-tz`、`lodash`/`lodash-es`、`highlight.js`）；近期维护节奏显著放缓 |
| **`shadcn-vue` + `Reka UI`** | Vue 3 | `reka-ui@2.13.1` | 10,938 ★ / 7,023 ★ | 2026-12-16 / 12-26 | 3,509,039（Reka UI） | 仅 **9 个**直接依赖（`@floating-ui/vue`、`@internationalized/date`、`@tanstack/vue-virtual`、`@vueuse/core`），68 个源码落仓组件 |

#### B. 旗舰调度控制台四大关键 UX 能力正面对比

1. **现代极简暗黑/亮色大盘审美上限**：  
   - **无头原语 + Tailwind CSS v4 路线（`shadcn/ui` vs `shadcn-vue`）**：在打造接近 Vercel / Linear / Hatchet / Trigger.dev 质感的现代极简运维大盘上，两者均采用 OKLCH 色彩系统、`data-slot` 结构与 Tailwind CSS v4 `@theme` 令牌（[`ui.shadcn.com/docs/tailwind-v4`](https://ui.shadcn.com/docs/tailwind-v4)、[`shadcn-vue.com`](https://www.shadcn-vue.com/docs/introduction)），视觉天花板极高且完全可控。不同之处在于 **`shadcn/ui` 已默认主推 MUI 团队的单一包 `@base-ui/react`**（同步保留 Radix UI 双底座），社区现成 Dashboard 区块、图表卡片与运维模板数量比 `shadcn-vue` 高出一个量级。
   - **企业全套开箱组件库路线（`Ant Design v6` vs `Naive UI` / `Element Plus`）**：Ant Design v6（2025-11-22 发布 6.0，已迭代至 `6.7.5`）默认全面切换纯 CSS 变量、去除 IE 历史包袱、全组件暴露语义化 `classNames`/`styles` 插槽，并通过 `<StyleProvider layer>` 优雅兼容 Tailwind CSS v4 `@layer theme, base, antd, components, utilities;` 级联层序（[`ant.design/docs/react/migration-v6`](https://ant.design/docs/react/migration-v6)、[`ant.design/docs/react/compatible-style`](https://ant.design/docs/react/compatible-style)）；Vue 侧的 **Naive UI** 自带极简清冷观感，默认颜值最接近现代开发者工具，但其社区下载量（20.7 万/周）与更新频次已显著落后于 `Element Plus`（95.4 万/周）和 `Ant Design v6`（518.7 万/周）。
2. **高密度运维数据表格**：  
   - **开箱组件库**：`Ant Design v6 Table` 原生支持 `virtual?: boolean`（底层直切 `RcVirtualTable`，源码实证 [`InternalTable.tsx`](https://github.com/ant-design/ant-design/blob/master/components/table/InternalTable.tsx)），搭配固定列、列筛选、树形子任务展开零胶水代码；`Naive UI` 的 `n-data-table` 原生支持 `virtual-scroll`；`Element Plus` 提供独立 `el-table-v2`（但与普通 `el-table` API 分裂）。
   - **无头路线**：两端统一基于 **`@tanstack/react-table@9.3.8`**（3,728 万/周）与 **`@tanstack/vue-table@9.3.8`**（178 万/周）配同源 `@tanstack/*-virtual`。能力上限一致，但需要一次封装列显隐、密度切换、行选中与排序栏（约 200~300 行可复用 `<DataTable>` 组件）。
3. **日期时间范围（精确到秒）与 Cron 交互**：  
   - **这是 `shadcn` 双端必须正视的现实短板！** `shadcn/ui`（基于 `react-day-picker`）与 `shadcn-vue`（基于 `Reka UI Calendar`）均**只提供纯日期/日期区间日历面板，不内置“精确到时分秒的 `DateTimeRangePicker` + 快捷时间窗（近 15m / 1h / 24h / 7d）”**。调度控制台高频需要按“起止精确时间戳”排查 `JobExecution` 与日志，若选 `shadcn/ui` 或 `shadcn-vue`，必须自行基于 Popover + Calendar + 原生 `<input type="time" step="1">` 或组合输入封装一套时间窗选择器（约 150~250 行自研组件，严禁乱装杂牌旧日期包）。
   - 反观 **`Ant Design v6`（`DatePicker.RangePicker showTime`）**、**`Naive UI`（`n-date-picker type="datetimerange"`）** 与 **`Element Plus`（`el-date-picker type="datetimerange"`）**，均为开箱即用的企业级完整形态。
   - **Cron 交互**：两端生态均不应引入老旧杂牌可视化 Cron 生成器组件，最佳实践是自研轻薄 Cron 构建器（快捷预设 + 6 位字段编辑器 + 调用后端 `/api/cron/next-triggers` 实时预览未来 5 次触发时间，保证与后端自研 6 位 Cron 解析器口径 100% 一致）。
4. **宿主免登 `iframe` 动态主题色、暗黑模式与紧凑密度同步**：  
   - 结合 **Modern Web Guidance**（`dark-mode` 规范）核查出一个极易踩坑的跨浏览器事实：**Chrome 与 Firefox 在 `iframe` 中会继承并同步嵌入上下文的 `color-scheme` 与 `prefers-color-scheme`，但 Safari 不会（仍回退操作系统设置）**。因此无论选 Vue 还是 React，免登 `iframe` 都必须通过 **初始化 URL 参数（`?theme=dark`）+ 运行时 `postMessage({ type: 'ateng-job:theme', mode, primaryColor, density })`** 显式驱动内部 `<html class="dark">` 与 `:root { color-scheme: dark; }`。
   - **动态同步体验对比**：
     - **`shadcn/ui` / `shadcn-vue`（Tailwind CSS v4）**：最优。直接通过 `document.documentElement.style.setProperty('--primary', hostColor)` 与切换 `.dark` 类实现零 JS 重渲染瞬时换肤，且支持现代 CSS `color-mix()` / `light-dark()`（Baseline Widely available）自动派生悬停色与边框色。
     - **`Ant Design v6`**：极佳。得益于 v6 纯 CSS 变量模式（[`ant.design/docs/react/customize-theme`](https://ant.design/docs/react/customize-theme)），通过 `<ConfigProvider theme={{ algorithm: isDark ? [darkAlgorithm, compactAlgorithm] : [defaultAlgorithm], token: { colorPrimary } }}>` 可同步切换暗黑、品牌主色与紧凑密度，且通过 `cssVar` 映射同步给 Tailwind v4 `@theme`。
     - **`Naive UI`**：极佳。通过 `<n-config-provider :theme="isDark ? darkTheme : null" :theme-overrides="{ common: { primaryColor } }">` 运行时热切换，CSS-in-JS 自动重算悬停/按压态衍生色（[`customize-theme/enUS/index.md`](https://github.com/tusen-ai/naive-ui/blob/main/demo/pages/docs/customize-theme/enUS/index.md)）。
     - **`Element Plus`**：良好。通过 `<html class="dark">` 与覆盖 `--el-color-primary` 及其 9 阶明暗变量实现换肤（[`element-plus.org/en-US/guide/theming.html`](https://element-plus.org/en-US/guide/theming.html)），但需自行计算 `--el-color-primary-light-*` 衍生色阶（可用现代 CSS `color-mix(in srgb, var(--el-color-primary), white 20%)` 零依赖解决）。

---

### 3.2 维度二：M3 可视化 DAG 编排画布深度对决（`@xyflow/react` vs `@xyflow/vue`）

针对本工单最核心的疑虑——“`@xyflow/vue` 究竟是完全足够，还是存在显著二等公民落差？”——我们直接对 [`xyflow/xyflow`](https://github.com/xyflow/xyflow)（39,499 ★）官方 Monorepo 源码、发布记录、示例目录、npm 下载量与周边组件体系做了全面一手核查。

#### A. 关键里程碑事实还原
- 2026-11-16，原由社区作者独立维护的 `bcakmakoglu/vue-flow`（6,921 ★，已于 2026-11-17 正式归档）并入 `xyflow/xyflow` 主仓，同步发布 **`@xyflow/vue@2.0.0`**、**`@xyflow/react@13.0.0`**、**`@xyflow/svelte@2.0.0`** 与共享引擎 **`@xyflow/system@1.0.0`**（官方公告：[`xyflow.com/blog/vue-flow-joins-xyflow`](https://xyflow.com/blog/vue-flow-joins-xyflow)）。
- 2026-12-10，三端再度同步发版至 **`@xyflow/react@13.1.0`**、**`@xyflow/vue@2.1.0`**、**`@xyflow/svelte@2.1.0`** 与 **`@xyflow/system@1.0.2`**。

#### B. 源码与生态逐项硬碰硬对照表

| 评估项 | `@xyflow/react@13.1.0` | `@xyflow/vue@2.1.0` | 落差性质与工程影响 |
| :--- | :--- | :--- | :--- |
| **底层核心引擎** | 共用 `@xyflow/system@1.0.2`（d3-zoom/drag/selection、坐标变换、贝塞尔/折线路径与拓扑工具） | 共用 `@xyflow/system@1.0.2` | **完全对等**：平移、缩放、吸附、连接线、碰撞检测数学内核一致 |
| **框架层源码与依赖** | 131 文件；依赖 `zustand@5`、`classcat`、`react-compiler-runtime@1.0.0` | 135 文件；依赖 `@vueuse/core@14.3`（peer 要求 `vue >= 3.5.27`） | **架构对等**：Vue 端原生接入 Vue 响应式，React 端已接入 React Compiler 1.0 |
| **核心内置组件对等度** | `Background`、`Controls`、`MiniMap`、`Panel`、`Handle`、`NodeResizer`、`NodeToolbar`、`EdgeToolbar`、`EdgeLabelRenderer`、`ViewportPortal` | 除 **`ViewportPortal`** 外，上述组件已 **100% 全部提供**（源码实证 [`packages/vue/src/index.ts`](https://github.com/xyflow/xyflow/blob/main/packages/vue/src/index.ts)） | **基础能力几乎打平**：M3 DAG 编排所需节点、边、缩略图、浮层工具条全齐 |
| **Sub Flows（子流分组）** | 原生支持父子嵌套节点（`parentId` / `extent: 'parent'`） | 原生支持（含 `GroupNode` 与 `Nesting` 官方示例） | **完全对等** |
| **高阶实验/扩展 API** | 额外提供 `ViewportPortal`、`experimental_useOnNodesChangeMiddleware`、`experimental_useOnEdgesChangeMiddleware`、`useOnViewportChange`、`useOnSelectionChange` | 源码实查确认 `ViewportPortal`（0 文件）与 `ChangeMiddleware`（0 文件）尚未同步；事件通过组件 Emits / Composable 暴露 | **React 端首发领先**，但 M3 轻量 JSON DAG 非强依赖这些实验钩子 |
| **自动布局（dagre / elkjs）** | 官方文档与大量社区模板详述 `dagre`、`elkjs`、`d3-hierarchy`（[`reactflow.dev/learn/layouting/layouting`](https://reactflow.dev/learn/layouting/layouting)） | 官方仓内置 `examples/vue/src/Layouting`（dagre + 运行态流程演示），`elkjs` 为纯 JS 算法库可同等接入 | **算法层框架无关**，但 React 端复杂分层/子流布局范例更全 |
| **仓库内官方示例厚度** | **69 个示例**（含 `DevTools`、`Subflow`、`Middlewares`、`SetNodesBatching`、`MeasurementRace`、`Figma`、`Stress`） | **38 个示例**（含 `Nesting`、`Layouting`、`NodeResizer`、`NodeToolbar`、`ShadowDom`、`Stress`、`Pinia`、`Validation`） | React 示例覆盖边界场景更深（近 1.8 倍） |
| **npm 周下载量（2026-12）** | **`23,783,886` / 周** | **`39,605` / 周**（加上已归档旧包 `@vue-flow/core` 98.6 万，合计仅占 React 端的 **4.3%**） | **断崖级生态体量差（600 倍）**：排错资料、Stack Overflow 与 AI 语料厚度悬殊 |
| **Monorepo 治理成熟度** | 成熟多年，具备 `react` 标签与大量闭环历史 | 合并仅 1 个多月，仓库 `labels` 尚只有 `react` / `svelte`（未单独建 `vue` 标签），2.0 刚经历 `--vf-*` → `--xy-*` 破坏性重构 | Vue 2.x 处于**合并早期磨合期**，前半年可能伴随小幅补丁迭代 |
| **官方高阶成品组件库** | **React Flow UI（[`reactflow.dev/ui`](https://reactflow.dev/ui)）**：基于 `shadcn` CLI 免费分发状态节点、缩放滑块、节点搜索、DevTools、数据库 Schema 节点等生产级组件 | **无对应官方组件库**，所有 DAG 业务节点、状态徽章与工具栏均需在 Vue 内自行编写 | **显著差异化红利**：React + shadcn 路线在 M3 可直接省去大量高颜值节点精雕工时 |

#### C. 客观结论
`@xyflow/vue@2.1.0` **绝非无法落地的“残废二等品”**——它已纳入官方统一发版轨道，共用同一内核，且 30.6k ★ 的 Kestra 已在生产运行 `@xyflow/vue@^2.0.3`；对于 `ateng-job` M3 定位的“轻量 JSON DAG 断点续跑编排画布”（典型规模 5~150 节点、自定义任务状态节点、边条件流转、一键自动布局与状态染色），**`@xyflow/vue` 内核能力完全够用**。  
但必须诚实承认：**在周边成品模板（React Flow UI）、边界疑难排错语料以及 AI Agent 一次性生成复杂交互画布的准确度上，`@xyflow/react@13.1.0` 仍拥有不可替代的一等公民优势**。

---

### 3.3 维度三：实时日志、图表、动态表单与单 Jar 包体实测（零杂牌依赖红线）

#### A. 万行级 SSE 实时日志流渲染
按照 [`#3`](https://github.com/atengk/ateng-job/issues/3) 与 `ADR-0003` 架构，执行日志经 `JobLogStore` 通过带 `Authorization` / `TenantScope` 请求头的 SSE 流式推送，两端均可**零第三方客户端依赖**使用浏览器原生 `fetch()` + `ReadableStream` + `TextDecoderStream` 消费，并配合同源 `@tanstack/virtual-core` 实现 5 万~10 万行虚拟滚动：
- **Vue 3 路径**：`@tanstack/vue-virtual@3.14.4`（749 万/周，或 Naive UI 内置 `n-virtual-list`）+ `shallowRef<LogLine[]>` 承接日志环形缓冲 + `requestAnimationFrame` 每帧批量提交一次 `triggerRef()`。由于 `shallowRef` 不对数万条日志对象做深度 Proxy 代理，内存占用极低且代码极其直观。
- **React 19 路径**：`@tanstack/react-virtual@3.15.4`（4,509 万/周）+ 外部环形缓冲区配合 `useSyncExternalStore`（或 `rAF` 节流触发轻量版本号更新），并可借助 **React 19.2 原生 `<Activity mode="hidden">` 组件**（[`react.dev/blog/2025/10/01/react-19-2`](https://react.dev/blog/2025/10/01/react-19-2)）在切换日志 / 执行详情 / 入参 Tab 时保留虚拟滚动位置与日志流状态而不销毁 DOM。
- **判定**：**技术能力与万行流畅度完全打平**，两端均不引入杂牌包。

#### B. 成熟图表底座与时间线/甘特视图
调度控制台典型可视化需求包括：首页执行吞吐/成功率趋势图、延迟分位图（P50/P95/P99）以及单次 DAG/切片执行的甘特时间线。
- **`Apache ECharts 6.1.0`**（1,152 万/周，仅 2 个直接依赖，按需导入 `echarts/core` + `LineChart` + `BarChart` + `CustomChart` + `CanvasRenderer`）：**完全框架无关**，Vue（`onMounted` + `ResizeObserver`）与 React（`useEffect` + `ResizeObserver`）均只需 ~40 行薄封装即可原生挂载，无需引入额外框架包装包，且 Canvas 渲染高密度执行趋势与自定义甘特条形图性能极佳。
- **`uPlot 1.6.32`**（122 万/周，**0 依赖**，仅 `22.6 kB gzip`）：Grafana 御用极速 Canvas 时序图表引擎，完全框架无关；若只做轻量监控折线/柱状图，体量仅为 ECharts 按需包的 **1/8**。
- **`Recharts 3.11.3`**（React 专属，6,835 万/周，10 依赖，`133.8 kB gzip`）：React + `shadcn/ui` 社区默认图表搭配（`shadcn Charts` 直接提供开箱暗黑/Tooltip 模板），AI 审美直出率最高；但其底层基于 SVG，面对数千数据点时序图或自定义甘特时间线时性能弱于 Canvas 方案（ECharts / uPlot）。
- **判定**：**若两端均采用框架无关的 `ECharts 6`（按需）或 `uPlot`，此项完全打平**；React 额外拥有 `shadcn/ui + Recharts 3` 的快速高颜值模板选项。

#### C. 自研轻薄 JSON Schema 动态参数表单
`ateng-job` 的 Code-First 机制要求前端根据 `JobHandler` 暴露的 DTO JSON Schema 自动渲染手动触发与 `JobDefinition` 默认参数表单（支持 string / number / boolean / enum / array / 嵌套 object 与必填校验），同时严守不引入重型表单黑盒引擎的红线：
- **Vue 3 方案**：递归 SFC 组件（`<SchemaField v-model="modelValue[key]" :schema="propSchema" />`）配合 Vue 3.4+ `defineModel()` 与组件库表单校验原语，约 200~300 行代码结构清晰紧凑。
- **React 19 方案**：递归 TSX 函数组件配合受控状态或单一成熟底座 `react-hook-form`（7.x），得益于 TSX 单文件内自由拆分小渲染函数（如 `renderStringField` / `renderObjectGroup`），在处理多层嵌套与条件显隐分支时无需拆成零碎 `.vue` 文件，且 TS 泛型推导零损耗。
- **判定**：**两端开发工作量接近（均约 200~350 行）**，React 在单文件递归组合与严格类型推导上略清爽，Vue 在双向绑定样板代码上略少。

#### D. 真实生产产物 `min / gzip / brotli` 体积实测（单 Jar `META-INF/resources` 增量）

为消除二手估测水分，本次在本地 `Node v22.19.0` 环境下拉取 2026-12-27 最新 npm 正式版，使用 **`esbuild 0.28.2`**（ESM + `minify: true` + `treeShaking: true` + `NODE_ENV=production` + Vue 关闭 Options API / DevTools + `gzip -9` + `brotli -11`）进行了真实生产打包实测（JS 产物，不含独立静态 CSS 与图标字体）：

| 实测组合（2026-12-27 最新正式版） | Minified (kB) | **Gzip -9 (kB)** | **Brotli -11 (kB)** | 关键解读 |
| :--- | :---: | :---: | :---: | :--- |
| **① 核心运行时** | | | | |
| `Vue 3.5.48`（runtime-only, Options API off） | 56.0 | **22.2** | 20.2 | 极轻运行时基线 |
| `React 19.3.1 + react-dom` | 217.5 | **67.3** | 58.0 | 纯运行时为 Vue 的 3.0 倍（多 ~45 kB gzip） |
| `Vue 3.5 + vue-router + pinia` | 89.9 | **35.6** | 32.3 | Vue 官方全家桶核心骨架 |
| `React 19.3 + react-router + zustand` | 318.5 | **100.6** | 87.3 | React 精简核心骨架 |
| `React 19.3 + router + zustand + TanStack Query` | 351.9 | **110.1** | 95.7 | 加入服务端状态缓存仅增 9.5 kB gzip |
| **② 核心 9 类控制台 UI 控件**（Provider/Button/Input/Select/Dialog/Table/DatePicker/Tabs/Drawer/Tooltip） | | | | |
| `Vue 3 + Reka UI (5 无头原语) + TanStack Virtual` | 231.4 | **77.8** | 68.4 | 最轻无头底座（另需少量自研封装与 Tailwind CSS） |
| `React 19 + Base UI (5 无头原语) + TanStack Virtual` | 478.8 | **153.7** | 132.6 | 比 AntD v6 轻 54%，单包聚合零碎片依赖 |
| `Vue 3 + Naive UI`（核心 9 件套） | 729.9 | **205.4** | 168.0 | 全套开箱企业组件库中最轻（含 CSS-in-JS 样式引擎） |
| `Vue 3 + Element Plus`（核心 9 件套，仅 JS） | 988.9 | **325.3** | 268.1 | 与 AntD v6 JS 体积相近，且尚不含外置 CSS |
| `React 19 + Ant Design v6`（核心 9 件套） | 1,036.0 | **335.3** | 279.1 | 已含 CSS-in-JS 变量样式引擎，全套企业能力最厚 |
| **③ 专项重组件（均按路由懒加载）** | | | | |
| `@xyflow/vue@2.1.0 + vue` | 251.9 | **84.1** | 72.7 | 与 React 端几乎一致 |
| `@xyflow/react@13.1.0 + react` | 260.4 | **89.6** | 73.6 | 仅差 5.5 kB gzip（共用 `@xyflow/system`） |
| `uPlot@1.6.32`（纯时序 Canvas） | 50.8 | **22.6** | 20.4 | 极客级轻量监控图表（0 依赖） |
| `Recharts@3.11.3`（Line+Bar+Tooltip, 含 React） | 462.4 | **133.8** | 111.6 | React 专属 SVG 图表 |
| `ECharts@6.1.0`（`echarts/core` + Line/Bar + Canvas） | 543.1 | **185.7** | 157.2 | 跨框架旗舰图表底座（可懒加载） |
| **④ 整站完整调度控制台基准**（核心 + 路由 + 状态 + UI + `@xyflow` + 虚拟滚动 + `ECharts 6`） | | | | |
| **`Vue 3 + Reka UI (shadcn-vue) + @xyflow/vue + ECharts 6`** | 1,021.2 | **346.0** | **292.8** | 最轻整站方案（Jar 增量 ~0.4 MB 含 CSS） |
| **`React 19 + Base UI (shadcn/ui) + @xyflow/react + ECharts 6`** | 1,375.4 | **459.6** | **385.7** | **比 Vue + Naive UI 更轻 28 kB**（Jar 增量 ~0.5 MB） |
| **`Vue 3 + Naive UI + @xyflow/vue + ECharts 6`** | 1,570.2 | **487.3** | **403.7** | Vue 开箱组件库最优平衡点（Jar 增量 ~0.55 MB） |
| **`React 19 + Ant Design v6 + @xyflow/react + ECharts 6`** | 1,981.5 | **655.0** | **542.1** | 全套重组件最厚方案（Jar 增量 ~0.75 MB） |

> **关键颠覆性洞察**：  
> 1. Spring Boot Jar 采用 ZIP（Deflate）压缩，上述 Gzip 体积直接近似等于打入 `ateng-job-console` Jar 的磁盘增量。即使包含全部组件、DAG 画布与 ECharts 6（且真实 Vite 生产构建还会把 DAG 画布与 ECharts 拆为异步 Chunk 懒加载，首屏仅需加载 ~120~260 kB gzip），**React 19 + Base UI 整站比 Vue 3 + Reka UI 仅多 113.6 kB，甚至比 Vue 3 + Naive UI 反而轻 27.7 kB**；  
> 2. 面对动辄 25~60 MB 的 Spring Boot 业务 Fat Jar，**110~170 kB 的差异占比不足 0.5%**，因此“单 Jar 包体控制”已不再是 React 19 的短板；真正需要严防的是 React 生态“无节制混装多套无头库与杂牌小包”——只要在架构纪律中**强制锁定单一 `@base-ui/react`（或单一 `antd`）底座**，React 19 的依赖树同样可以做到极致克制、干净可控。

---

### 3.4 维度四：多生态宿主嵌入适配成本与战略期权取舍

结合 [`#3`](https://github.com/atengk/ateng-job/issues/3) 的已验证结论（主流企业 UI 库浮层均仍走 Portal/`<Teleport>` + `z-index`，跨框架 Shadow DOM Web Component 在重表单/表格后台维护黑洞过大），当 **`单 Jar 内置静态 SPA（相对路径 + Hash 路由） + 免登通信 iframe`** 确立为跨框架嵌入主交付形态后，框架之争发生了根本格局变化：

1. **在 `iframe` 主交付形态下，Vue 3 与 React 19 的宿主适配成本 100% 拉平**：  
   - 宿主系统无论是 Vue 2/3（`ateng-vue`、`RuoYi`、`Vben`、`SoybeanAdmin`）、React（`Ant Design Pro`、`Next.js`、`Umi`）、Angular 还是传统 Thymeleaf/JSP，接入方式完全一致——仅需嵌入 `<iframe src="/ateng-job/#/" />` 并对接约 50 行框架无关的 `@ateng-job/embed-bridge` 纯 JS 协议（内存态注入短期 Token 与刷新续期、同步 `TenantScope`/主题/暗黑/密度、双向路由深链同步，辅以 `CSP frame-ancestors` 防劫持）。
   - `iframe` 内部是完全隔离的浏览器文档上下文，**彻底免疫宿主与控制台之间的 CSS Reset/Tailwind 冲突、Vue/React 版本冲突、路由冲突与弹窗定位冲突**。
2. **唯一不可拉平的差异：未来“同生态原生组件包”战略期权**：

| 战略期权维度 | 选择 Vue 3 | 选择 React 19 |
| :--- | :--- | :--- |
| **对接国内主流 Spring Boot + Vue 3 后台（含 `ateng-vue`）** | 保留未来推出原生 Vue 组件包 `@ateng/job-ui` 的可能性（可与宿主共享全屏弹窗遮罩与顶栏面包屑） | **彻底放弃 Vue 原生组件包**；所有 Vue 宿主永久统一走免登 `iframe` 形态 |
| **对接中大型互联网 / 国际化 React 后台（Next.js / AntD Pro）** | 无法提供 React 原生组件包，统一走免登 `iframe` | 保留未来推出 React 原生组件包的可能性 |
| **现实工程提醒（避坑警示）** | 即使选了 Vue 3，发布同生态原生组件包也绝非“免费午餐”：组件包会与宿主发生 **Vue 小版本、Pinia/Router 实例、Tailwind v3/v4、Naive UI / Element Plus 样式与弹窗层叠冲突**的强耦合；若宿主用 Element Plus 而你用 Naive UI/shadcn-vue，仍会引入两套 UI 库与样式碰撞，导致绝大多数第三方团队最终仍会优先选择免登 `iframe`。 | 放弃 Vue 原生组件包看似损失一个选项，实则倒逼团队把 **`iframe` 桥接协议与体验打磨到极致**（含无闪白加载、自动主题融合、键盘快捷键透传、通知/确认框体验优化），避免陷入“维护 SPA + Vue 组件包双构建与多宿主版本矩阵”的长期内耗。 |

---

### 3.5 维度五：单人 + AI Agent 长期可持续维护性

#### 1. 架构演进稳定性与破坏性变更风险
- **Vue 3（极稳、公式化收拢）**：从 Vue 3.0 到 `3.5.48` 保持了极高的向后兼容性，官方团队统一维护 `vue` + `vue-router` + `pinia` + `vue-tsc`，几乎不存在生态路线分裂。正在推进的 **Vue 3.6（`3.6.0-rc.21`，2026-12-25）** 虽重构了 `@vue/reactivity`（基于 `alien-signals`）并引入无虚拟 DOM 的 **Vapor Mode**，但 Vapor 采用完全渐进式的按组件 opt-in（`<script setup vapor>`）且提供 `vaporInteropPlugin` 互操作，不会强制存量 SFC 重写。
- **React 19（已过 18→19 阵痛期，纯 SPA 规避 RSC 复杂度）**：React 18 → 19 升级初期曾因移除遗留 API、调整 `ref` prop 与生态 `peerDependencies` 滞后引发半年阵痛；但截至 2026 年底，**React 19.3.1** 与 **React Compiler 1.0**（自动消除手工 `useMemo`/`useCallback`/`React.memo` 心智负担，[`react.dev/blog/2025/10/07/react-compiler-1`](https://react.dev/blog/2025/10/07/react-compiler-1)）已全面稳定，主流调度库（`antd@6`、`@base-ui/react@1`、`@xyflow/react@13`、`@tanstack/*`）均已原生支持 React 19（Airflow 3 甚至已在生产启用 `babel-plugin-react-compiler`）。此外，`ateng-job` 控制台是纯静态客户端 SPA（打进单 Jar），**完全不涉及 React Server Components（RSC）与 Next.js 服务端缓存复杂度**，绕开了 React 社区争议最大的复杂区。

#### 2. TypeScript 严格类型推导体验
- **React 19（TSX 原生直通 `tsc`）**：组件就是标准 TypeScript 函数，泛型表格（`<DataTable<JobExecution> />`）、JSON Schema 递归表单渲染器、事件回调与 Props 透传全部由原生 `tsc` 直接推导，零虚拟编译转换层，IDE 重构与 CI 类型检查速度快且报错行号 100% 精准。
- **Vue 3.5（Volar / `vue-tsc@3.4.5`）**：`defineProps<T>()`、`defineModel<T>()` 与 `<script setup lang="ts" generic="T">` 在过去两年进步巨大；但由于 `.vue` 单文件必须经由 Volar 生成虚拟 TS 代码再送交 `tsc`，在高度复杂的嵌套泛型组件与作用域插槽场景下，CI `vue-tsc` 耗时仍慢于纯 `tsc`，且偶发虚拟代码映射错误提示不够直观。

#### 3. 自动化测试生态
- 两端在现代测试基础设施上已完全对齐：**`Vitest 5`**（单元/组件测试 + Browser Mode）+ **`Playwright`**（端到端浏览器测试）。
- 组件测试层：`@testing-library/react`（16.3.x）与 `@vue/test-utils`（2.5.x）均已极为成熟，React Testing Library 的“面向用户可见角色与文本查询”范式在行业内与 AI 生成测试用语中普及度略高。

#### 4. AI Agent 一次性生成高质量中后台代码的稳定度
在“单人 + AI Agent 长期主力开发”模式下，这是一个真实影响研发吞吐量的关键乘数：
- **React 19 + Tailwind CSS v4 + `shadcn/ui`**：具备全球最高密度的公开代码与高质量 Dashboard 训练语料（npm 周下载量 10 倍级差距）。由于组件就是纯 TSX 函数且 `shadcn/ui` 源码直接落仓在 `src/components/ui/`，AI Agent 可直接读取本地组件真实实现，极少凭空捏造不存在的 Props；在生成现代极简暗黑大盘、复杂分栏抽屉、TanStack Table 交互和 `@xyflow/react` 节点时，**首次编译通过率与视觉完成度显著占优**。
- **Vue 3 `<script setup lang="ts">`**：SFC 将模板、逻辑、样式物理分层，非常利于人类开发者单人快速通读与评审；但在 AI Agent 辅助编码中存在两类已知漂移风险：**① 历史范式泄漏**（偶尔混写 Options API、Vue 2 `v-model` 或误解 `reactive` 解构失去响应性）；**② 生态组合语料较薄**（`shadcn-vue` / `Reka UI` / `@xyflow/vue@2` 的最新 API 在模型语料中仍偏新，易退回旧版 `radix-vue` 或 `@vue-flow/core` 1.x API）。上述风险并非不可控——通过在 `AGENTS.md` 固化严格范式禁令 + 强制校验最新文档/类型 + `vue-tsc` 门禁可大幅收敛，但确实多出一层提示词与规则守护成本。

---

## 4. 综合评估矩阵与无偏见决策树（直接赋能工单 `#8`）

### 4.1 五维加权对照总表

| 评估维度 | Vue 3.5 表现 | React 19.3 表现 | 客观胜出方 |
| :--- | :--- | :--- | :--- |
| **1. 现代旗舰运维审美上限** | `shadcn-vue` 上限很高但模板少；`Naive UI` 默认清冷高颜值但社区维护放缓；`Element Plus` 稳健但需深度定制摆脱传统后台感 | `shadcn/ui + Base UI + Tailwind v4` 是全球一线现代调度台（Prefect / Hatchet / Dagu）事实审美标杆；`AntD v6` 兼具企业深度与 Tailwind v4 兼容 | **React 19 占优** |
| **2. 企业中后台开箱即用提速**（表格/日期时间范围/表单） | `Naive UI` / `Element Plus` 极其省心，日期时间范围与中文习惯开箱即用 | `Ant Design v6` 同样开箱即用且最全；若选 `shadcn/ui` 则需自封日期时间范围与数据表模板 | **平手**（取决于选全套组件库还是无头底座） |
| **3. M3 DAG 编排画布（`@xyflow`）** | `@xyflow/vue@2.1.0` 内核对等、Kestra 已投产，轻量 DAG 够用；但无官方 UI 模板且合并尚处早期 | `@xyflow/react@13.1.0` 600 倍周下载体量、69 个官方示例、独占 `React Flow UI` 成品节点与工具条生态 | **React 19 明显占优** |
| **4. 实时日志、图表与单 Jar 包体** | `fetch` SSE + `@tanstack/vue-virtual` + `ECharts 6 / uPlot`；整站最轻 `346 kB gzip`（Reka UI） | `fetch` SSE + `@tanstack/react-virtual` + `ECharts 6 / uPlot`；`Base UI` 整站 `459.6 kB gzip`，差距仅 ~114 kB | **基本打平**（Vue 略轻，但对单 Jar 无实质差别） |
| **5. 宿主嵌入适配 & 原生包期权** | `iframe` 主形态完全等价；**独有未来输出国内 Vue 3 / `ateng-vue` 原生组件包期权** | `iframe` 主形态完全等价；彻底放弃 Vue 原生组件包，聚焦单一高质 `iframe` 桥接交付 | **取决于是否要 Vue 原生包期权** |
| **6. 单人 + AI Agent 长期维护性** | 官方全家桶统一极稳、SFC 人类可读性强；但 `vue-tsc` 略慢且需防范 AI 混写 Vue 旧 API / `@vue-flow` 1.x | 19.3 + Compiler 1.0 已稳、纯 SPA 零 RSC 负担、原生 `tsc` 极快、AI 一次生成高审美代码与测试稳定度最高；需靠架构纪律锁定单一底座防碎片化 | **React 19 略优**（AI 乘数高）；**Vue 3 生态治理更省心** |

### 4.2 无偏见拍板决策树

```mermaid
flowchart TD
    Q1{"核心分水岭 1：是否需要保留未来面向国内 Vue 3 / ateng-vue 宿主交付“同生态原生 Vue 组件包”的战略期权？"}
    Q1 -->|"是（刚需或高权重期权）"| V_PATH["锁定 Vue 3.5 主线"]
    Q1 -->|"否（坚定以单 Jar SPA + 免登 iframe 一统跨框架嵌入）"| Q2{"核心分水岭 2：更看重“全球旗舰调度台审美 + React Flow UI 资产 + 最大化 AI 直出上限”，还是更看重“人类单人阅读 Vue SFC 的熟悉度与零生态分叉”？"}
    
    Q2 -->|"对标全球旗舰台 + AI 乘数 + M3 DAG 生态"| R_PATH["锁定 React 19.3 主线"]
    Q2 -->|"团队/维护者深度偏好 Vue SFC 与官方全家桶舒适区"| V_PATH

    R_PATH --> R_Q{"UI 底座取舍（React 侧）"}
    R_Q -->|"追求现代极简大盘审美 + 最简依赖树（自封 DateTimeRange 与 DataTable）"| R_OPT1["React 旗舰审美组合：React 19.3 + Vite 8 + Tailwind v4 + shadcn/ui (@base-ui/react) + TanStack + @xyflow/react + ECharts 6/uPlot"]
    R_Q -->|"追求最快落地企业级表格与日期时间范围（接受 655 kB gzip）"| R_OPT2["React 企业提速组合：React 19.3 + Vite 8 + Ant Design v6 (StyleProvider layer) + Tailwind v4 + TanStack Query + @xyflow/react + ECharts 6"]

    V_PATH --> V_Q{"UI 底座取舍（Vue 侧）"}
    V_Q -->|"追求现代极简审美 + 最低单 Jar 包体（346 kB gzip）"| V_OPT1["Vue 旗舰审美组合：Vue 3.5 + Vite 8 + Pinia + Tailwind v4 + shadcn-vue (Reka UI) + TanStack + @xyflow/vue + ECharts 6/uPlot"]
    V_Q -->|"追求中文企业组件开箱即用 + 稳健社区活跃度"| V_OPT2["Vue 企业稳健组合：Vue 3.5 + Vite 8 + Pinia + Element Plus (Kestra 同款) 或 Naive UI + @xyflow/vue + ECharts 6"]
```

### 4.3 给工单 `#8`（前端拍板访谈）的 3 个收口问题

本调研已排除所有信息迷雾，进入 [`atengk/ateng-job#8`](https://github.com/atengk/ateng-job/issues/8) 拍板时，只需围绕以下 **3 个价值权衡问题** 做出明确取舍即可一次定音：

1. **交付形态定力**：是否正式确认以 **“单 Jar 内置静态 SPA + 免登通信 `iframe`”** 作为 M1~M3 跨框架宿主集成的**唯一标准嵌入形态**，彻底放弃维护跨框架 Web Component 与同生态 Vue 原生组件包？（一旦确认放弃 Vue 原生组件包，Vue 3 在宿主同构上的最大优势归零，React 19 的综合吸引力大幅抬升；反之若明确计划给 `ateng-vue` 等提供原生组件，则应果断选 Vue 3。）
2. **旗舰颜值 vs 开箱省心**：在 UI 底座层面，愿意在 M1 投入一次性封装高密度 `<DataTable>` 与 `<DateTimeRangePicker>`（约 400~500 行可控源码）以换取 `shadcn`（`@base-ui/react` 或 `Reka UI` + Tailwind v4）的全球顶级运维大盘质感与极致轻量依赖，还是优先选择 `Ant Design v6` / `Element Plus` / `Naive UI` 换取中后台全控件开箱即用？
3. **维护者心智偏好与 AI 协同重心**：面对单人 + AI Agent 长期迭代，主维护者更倾向于把界面编码大量托付给 AI（React 19 + `shadcn/ui` + `@xyflow/react` 享有最高语料密度与直出颜值，配合 React Compiler 1.0 降低手工优化负担），还是更重视自己人工精修业务页面时对 Vue 3 `<script setup>` 与官方全家桶（Router + Pinia）的直觉舒适度？

---

## 5. 一手参考信源索引

- **全球调度平台源码仓库与迁移记录**：
  - Apache Airflow 3 UI（React 19 + Chakra UI v3 + `@xyflow/react` + `elkjs`）：<https://github.com/apache/airflow/blob/main/airflow-core/src/airflow/ui/package.json>
  - Prefect UI V2 迁移专案（Vue 3 → React 19，2026-07-29 默认启用）：<https://github.com/PrefectHQ/prefect/issues/15512>、<https://github.com/PrefectHQ/prefect/blob/main/ui-v2/package.json>
  - Kestra UI 与 Design System（Vue 3.5 + Element Plus + `@xyflow/vue` + ECharts 6）：<https://github.com/kestra-io/kestra/blob/develop/ui/package.json>、<https://github.com/kestra-io/kestra/blob/develop/ui/packages/design-system/package.json>
  - Hatchet Frontend：<https://github.com/hatchet-dev/hatchet/blob/main/frontend/app/package.json>
  - Trigger.dev Webapp：<https://github.com/triggerdotdev/trigger.dev/blob/main/apps/webapp/package.json>
  - Inngest Dashboard & Components：<https://github.com/inngest/inngest/blob/main/ui/apps/dashboard/package.json>
  - RiverUI：<https://github.com/riverqueue/riverui/blob/master/package.json>
  - BullBoard UI（React 19 + `@base-ui/react` + `@xyflow/react`）：<https://github.com/felixmosh/bull-board/blob/master/packages/ui/package.json>
  - Dagu UI：<https://github.com/dagu-org/dagu/blob/main/ui/package.json>
  - Temporal UI & Windmill：<https://github.com/temporalio/ui/blob/main/package.json>、<https://github.com/windmill-labs/windmill/blob/main/frontend/package.json>
  - SnailJob 与 PowerJob-console：<https://github.com/aizuda/snail-job>、<https://github.com/PowerJob/PowerJob-console/blob/master/package.json>
- **核心框架官方发布与演进**：
  - React 19.2（`<Activity>`、`useEffectEvent`）：<https://react.dev/blog/2025/10/01/react-19-2>
  - React Compiler 1.0 稳定版：<https://react.dev/blog/2025/10/07/react-compiler-1>
  - React 19.3（View Transitions、Fragment Refs）：<https://react.dev/blog/2026/09/09/react-19-3>
  - Vue Core 与 Language Tools 发布记录：<https://github.com/vuejs/core/releases>、<https://github.com/vuejs/language-tools/releases>
- **UI 组件底座官方文档与源码**：
  - Ant Design v6 迁移与样式兼容（CSS Variables / Tailwind v4 `@layer` / 虚拟滚动表格）：<https://ant.design/docs/react/migration-v6>、<https://ant.design/docs/react/compatible-style>、<https://ant.design/docs/react/customize-theme>、<https://github.com/ant-design/ant-design/blob/master/components/table/InternalTable.tsx>
  - shadcn/ui（Tailwind v4、Base UI & Radix 双底座、主题系统）：<https://ui.shadcn.com/docs/tailwind-v4>、<https://ui.shadcn.com/docs/theming>、<https://ui.shadcn.com/docs/changelog>
  - MUI Base UI：<https://base-ui.com/react/overview/quick-start>
  - shadcn-vue & Reka UI：<https://www.shadcn-vue.com/docs/introduction>、<https://reka-ui.com/docs/overview/introduction>
  - Naive UI & Element Plus 主题定制：<https://github.com/tusen-ai/naive-ui/blob/main/demo/pages/docs/customize-theme/enUS/index.md>、<https://element-plus.org/en-US/guide/theming.html>
- **DAG 画布（xyflow）源码与官方发布**：
  - Vue Flow 2.0 正式并入 xyflow 公告（2026-11-17）：<https://xyflow.com/blog/vue-flow-joins-xyflow>
  - xyflow Monorepo 双端源码与发版：<https://github.com/xyflow/xyflow/blob/main/packages/react/src/index.ts>、<https://github.com/xyflow/xyflow/blob/main/packages/vue/src/index.ts>、<https://github.com/xyflow/xyflow/releases>
  - React Flow 自动布局指南与 React Flow UI 成品组件库：<https://reactflow.dev/learn/layouting/layouting>、<https://reactflow.dev/ui>
