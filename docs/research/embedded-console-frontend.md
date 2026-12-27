# 嵌入式管理控制台前端技术栈与跨框架集成方案调研

> **调研基准日期**：2026-12-26  
> **关联工单**：[`atengk/ateng-job#3`](https://github.com/atengk/ateng-job/issues/3)  
> **核心约束**：
> 1. 控制台需支持独立运行或无感嵌入三方管理后台（共用宿主鉴权、多租户上下文与视觉主题）；
> 2. 严守“不引入零散杂牌工具包，仅依赖浏览器原生能力与经过验证的成熟框架底座”红线；
> 3. 满足“单人 + AI Agent 长期可持续维护”的高投入产出比（ROI）目标。

---

## 1. 核心结论速览

1. **框架底座**：在“复杂中后台交互 + 零杂牌工具包 + 单人/AI 长期维护”三重约束下，**Vue 3（TypeScript + Vite）** 综合工程性价比最高。其运行期仅约 `~16 kB`（runtime-only，min+gzip），在中文企业级后台生态重合度、成熟中后台组件库完备度、AI 代码生成稳定度以及原生 Web Component 导出能力（Vue 3.5 `defineCustomElement`）上均无明显短板；**Lit** 在纯组件封装和体积极限上最优，但开源免费中后台复杂组件（数据表、日期/范围选择器、高级组合框）存在严重生态断层，会迫使单人维护者陷入自造复杂交互控件的泥潭。
2. **UI 组件库与中后台重能力**：
   - 成熟 Vue 3 组件库中，**Naive UI**（CSS-in-JS 架构、`styleMountTarget`、`clsPrefix`、`preflightStyleDisabled`、内置虚拟滚动 `n-data-table`）在嵌入隔离与样式洁净度上最具优势；**Element Plus** 社区最活跃（内置 `el-table-v2`），但其预编译样式与全局弹窗挂载点在 Shadow DOM 场景仍存在长期未闭环缺陷；**Arco Design Vue** 社区规模与更新频次明显落后且存在同等 Shadow DOM 变量失效问题；**Reka UI** 等无头原语虽设计先进，但 Shadow DOM 兼容未闭环且需自建全套视觉与表单/表格体系。
   - **关键生态变动实证**：原 `bcakmakoglu/vue-flow` 仓库已归档，官方继任已整合入 `xyflow/xyflow` 并发布 **`@xyflow/vue@2.1.0`**；原 `shoelace-style/shoelace` 亦已归档，继任 **`Web Awesome`（v3.16.0）** 采用开放核心模式，日期选择器与组合框等企业高频组件归属商业 **Web Awesome Pro**。
   - **原生替代工具包**：SSE 实时日志鉴权流无需三方客户端，可直接使用浏览器原生 `fetch()` + `ReadableStream` + `TextDecoderStream` 配合虚拟滚动实现；动态参数表单无需引入 Formily 等重型引擎，可基于成熟 UI 表单原语构建约 200~350 行受控 JSON Schema 渲染器。
3. **现代 Web 标准 vs 跨框架 Web Component 的残酷现实**：经核查 MDN Browser Compat Data、W3C/WHATWG 规范与 Modern Web Guidance，`<dialog>`、`@layer`、`adoptedStyleSheets`、`::part()`、Container Queries 及 Form-Associated Custom Elements 均已达到 **Baseline Widely available**，`Popover API` 已于 2025-01-27 达到 **Baseline Newly available**，核心 CSS Anchor Positioning 属性也已推进至 Chrome 125–129 / Safari 26 / Firefox 147（高级特性跨引擎细节仍在收口）。**从浏览器标准原理看，Shadow DOM 内元素直接调用原生 `showPopover()` 升入 Top Layer 即可在不脱离 Shadow Root 的前提下避免裁切与样式丢失**（Web Awesome 的 `popup.ts` 已实证此路径）。**但现实是：截至 2026 年底，所有主流 Vue/React 企业级 UI 库（Naive UI、Element Plus、Arco Design Vue、Ant Design、Reka UI）的浮层系统仍基于 `<Teleport>` / Portal + `z-index`，并未迁移至原生 Popover API Top Layer。** 因此，直接将重型企业 UI 库套壳为 Shadow DOM Web Component 仍需承受高昂的弹窗逃逸、事件重定向与焦点陷阱维护税。
4. **宿主嵌入形态工程 ROI 裁决**：**“单 Jar 内置静态 SPA 底座 + 免登通信 `iframe` 桥接协议”** 具有压倒性的工程投入产出比——仅维护一套前端代码与一个随后端 JAR 同版本发布的静态构建产物，零 Nginx 独立部署，零宿主 NPM 版本锁死，100% 兼容 Vue 2/3、React、Angular 与传统多页宿主，且通过 `postMessage` 内存态注入短期 Token 彻底绕开第三方 Cookie / CHIPS 运维陷阱。同生态 Vue 3 组件包（如 `@ateng/job-ui`）适合作为高阶可选形态（需正视宿主版本耦合成本）；跨框架 Shadow DOM Web Component 在重表单/重弹窗控制台场景 ROI 最低，不宜作为 V1 主交付形态。

---

## 2. 成熟前端框架底座横评

本节围绕 `Vue 3`、`Lit`、`Preact`、`React 19`、`Svelte 5` 五大成熟框架底座，结合 2026-12-26 实时拉取的官方仓库活跃度、官方 Web Components 文档源码及打包体积数据进行客观横评。

### 2.1 框架核心指标与生态活跃度对比

> 下表仓库活跃度与最新版本均于 2026-12-26 通过 GitHub REST API 实测核验。

| 评估维度 | Vue 3 | Lit | Preact | React 19 | Svelte 5 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **官方仓库与实测版本** | [`vuejs/core`](https://github.com/vuejs/core) `v3.5.48`（55.5k★，MIT） | [`lit/lit`](https://github.com/lit/lit) `3.x`（21.9k★，BSD-3） | [`preactjs/preact`](https://github.com/preactjs/preact) `v11.3.0`（39.1k★，MIT） | [`facebook/react`](https://github.com/facebook/react) `v19.3.1`（251.7k★，MIT） | [`sveltejs/svelte`](https://github.com/sveltejs/svelte) `v5.63.0`（90.4k★，MIT） |
| **纯框架运行时体积（min+gzip）** | Runtime-only 约 `~16 kB`[^vue-wc-size]；完整构建约 `35~45 kB` | 核心 `lit` 约 `~5.9 kB`[^lit-docs] | 核心 `preact` 约 `~4.0 kB`；加 `@preact/signals` 约 `+1.6 kB`[^preact-signals] | `react` + `react-dom` 约 `42~45 kB` | 编译器模式，基础运行时 `~2~4 kB`，随组件数线性增长 |
| **典型中后台首屏体积（含路由+UI库按需）** | 约 `120~220 kB`（按需引入 Naive UI / Element Plus） | 约 `40~110 kB`（但缺表格/日期/表单，自补逻辑后体积快速攀升） | 约 `80~180 kB`（若借 `preact/compat` 复用 React UI 库，易抵消轻量优势并埋兼容坑） | 约 `180~320 kB`（含 Ant Design v6 / 路由 / 状态库） | 约 `90~180 kB`（配合 Bits UI / shadcn-svelte） |
| **原生 Web Component 导出能力** | **强（官方一等 API）**：`defineCustomElement`（Vue 3.5+ 支持子组件样式自动注入、`shadowRoot: false`、`configureApp`、`nonce`）[^vue-wc-guide] | **原生极致**：组件本身即标准 `HTMLElement` 子类，零包装开销，`createRenderRoot()` 可切 Light DOM[^lit-shadow] | **较薄封装**：[`preact-custom-element`](https://github.com/preactjs/preact-custom-element)（404★，`v4.6.0`），体量小但社区生态极薄 | **消费强、导出弱**：React 19 在“消费”CE 达 100% 兼容[^react19-ce]，但官方不提供轻量 CE 导出，须手动挂 `createRoot` + `StyleProvider` | **编译器支持、局限显著**：`<svelte:options customElement>` 支持 `shadow: "open"\|"none"` 与 `extend`，但官方明列跨 CE Context/全局样式/属性命名限制[^svelte-ce] |
| **中文企业级后台宿主重合度** | **极高**（国内企业后台 / Spring Boot 生态主流前端栈） | 低（多见于设计系统底层或跨厂小部件） | 低（中后台罕见，多用于轻量嵌入挂件） | **高**（中大型互联网 / 国际化 SaaS 后台主流） | 较低（国内企业级中后台极少作为宿主栈） |
| **单人 + AI 长期维护性** | **极高**：SFC 结构规范、组合式 API 清晰、AI 语料与中文排错资料极其丰富 | **中低**：基础组件简洁，但涉及复杂状态/表单校验/虚拟表格时模板与状态胶水代码显著增多 | **中等**：AI 易按 React 19 心智生成代码，混用 `preact/compat` 与三方 React 组件易出现细微事件/Ref 差异 | **高**：AI 语料最多，但生态碎片化（状态、表单、请求、CSS 方案分支过多，易偏离“克制依赖”约束） | **中等**：Svelte 5 Runes 语法演进较快，AI 在 Svelte 4/5 语法间偶发混写，中文后台案例较少 |

[^vue-wc-size]: Vue 官方文档《Vue and Web Components》明确给出自定义元素基准运行时开销约 `~16kb`：<https://vuejs.org/guide/extras/web-components.html#tips-for-a-vue-custom-elements-library>
[^lit-docs]: Lit 官方文档首页与包说明：<https://lit.dev/>
[^preact-signals]: Preact 官方文档 Signals 与 Web Components 说明：<https://preactjs.com/guide/v10/signals/>、<https://preactjs.com/guide/v10/web-components/>
[^vue-wc-guide]: Vue 官方 Web Components 指南与 `apiCustomElement.ts` 源码：<https://vuejs.org/guide/extras/web-components.html>、<https://github.com/vuejs/core/blob/main/packages/runtime-dom/src/apiCustomElement.ts>
[^lit-shadow]: Lit 官方 Shadow DOM 与 `createRenderRoot` 文档：<https://lit.dev/docs/components/shadow-dom/>
[^react19-ce]: React 19 发布公告关于 Custom Elements 完整支持：<https://react.dev/blog/2024/12/05/react-19#support-for-custom-elements>
[^svelte-ce]: Svelte 5 官方 Custom Elements 文档与局限清单：<https://svelte.dev/docs/svelte/custom-elements>

### 2.2 Vue 3.5 `defineCustomElement` 与 Svelte 5 / Lit / React 的导出机制核查

通过直接阅读官方仓库源码与文档，以下关键工程事实对选型具有决定性影响：

1. **Vue 3.5 `defineCustomElement` 的进展与真实边界**：
   - **已解决的历史痛点**：Vue 3.5 修复了长期存在的嵌套子组件样式丢弃问题（[`vuejs/core#4662`](https://github.com/vuejs/core/issues/4662)，2024-08 关闭），并在 `CustomElementOptions` 中正式提供 `shadowRoot?: boolean`、`shadowRootOptions?: Omit<ShadowRootInit, 'mode'>`、`nonce?: string`、`configureApp?: (app: App) => void` 以及 `useHost()` / `useShadowRoot()` 组合式 API（源码实证：[`apiCustomElement.ts`](https://github.com/vuejs/core/blob/main/packages/runtime-dom/src/apiCustomElement.ts)）。
   - **仍存在的固有限制**：
     - Vue 官方文档明确指出：原生 Custom Elements 不支持 Scoped Slots、原生 Slot 为急切求值（eager）、`provide/inject` 无法跨越非 CE 的 Vue 组件与 Vue CE 之间（[`web-components.md`](https://github.com/vuejs/docs/blob/main/src/guide/extras/web-components.md)）；
     - 启用 `shadowRoot: false`（Light DOM）并搭配 `<Teleport>` 时曾出现多起边界回归（如 [`vuejs/core#13899`](https://github.com/vuejs/core/issues/13899)、[`vuejs/core#13955`](https://github.com/vuejs/core/issues/13955)，均于 2025 年底修复，说明该组合属于框架边缘路径）；
     - 第三方 UI 组件库的外部 `.css` 不会自动注入 Shadow Root，必须依赖组件库自身的挂载点能力或手动 `adoptedStyleSheets`。
2. **Svelte 5 `<svelte:options customElement>` 的官方局限**：
   - Svelte 5 官方文档 [`04-custom-elements.md`](https://github.com/sveltejs/svelte/blob/main/documentation/docs/07-misc/04-custom-elements.md) 明确列出多条约束：所有非组件内样式（包括 `global.css` 及 `:global(...)`）在 Shadow DOM 模式下均失效；跨 Custom Element 边界无法传递 `setContext`/`getContext`；以 `on` 开头的属性会被解析为事件监听器（如 `oneworld` 被误当事件 `eworld`）；`shadow: "none"` 时无法使用 `<slot>`；且 `extend` 钩子内 TypeScript 仅允许 erasable syntax。
3. **React 19 与 Preact 的现实落差**：
   - React 19 通过了 Custom Elements Everywhere 100% 测试，解决的是“**React 宿主消费 Web Component**”的问题，而非“将 React 应用导出为轻量 Web Component”。若将 React + Ant Design 封装进 Shadow DOM，必须手动维护 `createRoot` 挂载壳、`@ant-design/cssinjs` 的 `<StyleProvider container={shadowRoot}>` 以及 `<ConfigProvider getPopupContainer={...}>`（[`ant.design` CSS-in-JS 文档](https://ant.design/docs/react/compatible-style)），单运行时 + UI 库体积偏重。
   - Preact 核心仅 `~4 kB`，但官方封装包 `preact-custom-element` 活跃度有限（最后发布于 2025-10），且生态缺少成熟企业级中后台重组件库。

---

## 3. 中后台复杂能力与成熟 UI 组件生态核查

任务调度管理控制台并非展示型小挂件，其高频重交互集中在四大能力：**高密度大数据表格**、**SSE 实时日志流与虚拟滚动**、**元数据驱动的动态 JSON Schema 表单**、以及**可选 DAG 工作流画布**。

### 3.1 成熟 UI 组件库实测横评（含源码级 Shadow DOM 核验）

| 组件库 | 适用框架 | 活跃度与版本（2026-12-26 实测） | 样式机制与隔离能力 | 大数据表 / 日期 / 表单完备度 | Shadow DOM 真实兼容现状（源码 & Issue 实证） |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Naive UI** | Vue 3 | [`tusen-ai/naive-ui`](https://github.com/tusen-ai/naive-ui) `v2.45.3`（18.7k★，MIT；2026 年 100+ commits） | CSS-in-JS（`css-render`），支持 `clsPrefix`、`preflightStyleDisabled` 与 JS 主题覆盖对象 `themeOverrides` | **极高**：内置 `n-data-table`（原生支持 `virtual-scroll` + `max-height`）[^naive-table]、完整 Date/Time Picker、Form 校验 | **主流 Vue 库中最佳，但仍有浮层缺口**：源码 [`use-style.ts`](https://github.com/tusen-ai/naive-ui/blob/main/src/_mixins/use-style.ts) 与 [`ConfigProvider.ts`](https://github.com/tusen-ai/naive-ui/blob/main/src/config-provider/src/ConfigProvider.ts) 证实已支持 `NConfigProvider.styleMountTarget`（可将样式直接注入 `shadowRoot`）；但 [`use-adjusted-to.ts`](https://github.com/tusen-ai/naive-ui/blob/main/src/_utils/composable/use-adjusted-to.ts) 证实 `NConfigProvider` **无全局弹窗挂载目标**，未嵌套在 Modal/Drawer 内的浮层默认仍 Teleport 至 `'body'`，需逐组件指定 `:to`。 |
| **Element Plus** | Vue 3 | [`element-plus/element-plus`](https://github.com/element-plus/element-plus) `v2.14.10`（27.9k★，MIT；近 30 天 58 commits） | Sass + CSS 变量（支持 `namespace` 改类名前缀） | **极高**：独立高性能虚拟表 `el-table-v2`[^ep-table]、完整中文企业级表单与选择器生态 | **Shadow DOM 坑多且未闭环**：全局弹窗挂载容器需求 [`#4462`](https://github.com/element-plus/element-plus/issues/4462) 自 2021-11 至今 **OPEN**；[`theme.scss`](https://github.com/element-plus/element-plus/blob/dev/packages/theme-chalk/src/mixins/theme.scss) 默认 `$root-selector: ':root'` 与 `$dark-selector: 'html.dark'`，导致预编译 CSS 在 Shadow DOM 中变量失效（[`#23654`](https://github.com/element-plus/element-plus/issues/23654) 仍 **OPEN**，需重编译 Sass 覆盖）；曾曝 Shadow DOM 下 `el-select` 点击一次即自动关闭（[`#22688`](https://github.com/element-plus/element-plus/issues/22688)）。 |
| **Arco Design Vue** | Vue 3 | [`arco-design/arco-design-vue`](https://github.com/arco-design/arco-design-vue) `v2.59.0`（3.1k★，MIT；2026 全年仅 60 commits） | Less + CSS 变量（`body {}` 挂载变量，支持 `prefixCls`） | **高**：表格、表单、选择器齐全，支持 `popup-container` | **社区体量偏小 + 样式变量缺陷**：[`config-provider.vue`](https://github.com/arco-design/arco-design-vue/blob/main/packages/web-vue/components/config-provider/config-provider.vue) 无全局 `popupContainer`；[`#2860`](https://github.com/arco-design/arco-design-vue/issues/2860)（CSS 变量定义在 `body {}` 导致 Shadow DOM 内全失效）自 2023-12 至今 **OPEN**。 |
| **Web Awesome**（原 Shoelace） | Lit / 跨框架 | [`shoelace-style/webawesome`](https://github.com/shoelace-style/webawesome) `v3.16.0`（1.4k★，MIT 核心 + 商业 Pro；原 [`shoelace`](https://github.com/shoelace-style/shoelace) 已归档） | 原生 Shadow DOM + CSS 变量 + `::part()` | **严重缺口**：开源 MIT 目录实测仅含基础控件，**无 DataTable、无 DatePicker/DateInput、无 Combobox**（日期选择器与组合框归属商业 **Web Awesome Pro**[^wa-pro]） | **Shadow DOM 浮层标杆**：源码 [`popup.ts`](https://github.com/shoelace-style/webawesome/blob/main/packages/webawesome/src/components/popup/popup.ts) 采用原生 `<div popover="manual">`（升入 Top Layer）+ `@floating-ui/dom` + `composed-offset-position`，彻底解决 Shadow DOM 浮层逃逸与裁切。 |
| **Reka UI / 无头原语** | Vue 3（另有 Svelte `Bits UI`） | [`unovue/reka-ui`](https://github.com/unovue/reka-ui) `v2.13.1`（7.0k★，MIT；日更活跃） | 完全无样式，需配 Tailwind CSS 或自写 CSS | **中**：仅提供无障碍交互原语，不含现成企业级 DataTable 与复杂日期范围器，视觉与校验样式全需自维护 | **Shadow DOM 尚不完善**：[`#1667`](https://github.com/unovue/reka-ui/issues/1667)（Shadow DOM 下 Dialog 内嵌 Popover 误关闭与焦点反复跳回）仍 **OPEN**。 |
| **Ant Design** | React 19 | [`ant-design/ant-design`](https://github.com/ant-design/ant-design) `v6.7.5`（100.8k★，MIT） | CSS-in-JS（`@ant-design/cssinjs`），支持 `StyleProvider` | **极高**：企业级中后台最完备生态之一 | 相对成熟：`StyleProvider container={shadowRoot}` + `ConfigProvider getPopupContainer` 可将样式与浮层约束在 Shadow Root 内，但须承担 React 19 + Ant Design 较重包体与事件边界适配成本。 |

[^naive-table]: Naive UI `n-data-table` 官方文档：<https://www.naiveui.com/en-US/os-theme/components/data-table>
[^ep-table]: Element Plus `el-table-v2` 虚拟化表格官方文档：<https://element-plus.org/en-US/component/table-v2.html>
[^wa-pro]: Web Awesome 开源仓库组件目录与官方定价/Pro 组件说明：<https://github.com/shoelace-style/webawesome/tree/next/packages/webawesome/src/components>、<https://webawesome.com/docs/components/date-picker>

### 3.2 四大核心中后台能力实现路径评估（严守零杂牌工具包原则）

| 核心业务能力 | 推荐标准/成熟底座方案 | 关键技术事实与避坑要点 |
| :--- | :--- | :--- |
| **大数据表格与虚拟滚动** | **首选**：UI 库内置虚拟表（Naive UI `n-data-table` 开启 `virtual-scroll` + `max-height`，或 Element Plus `el-table-v2`）<br>**备选**：[`@tanstack/vue-table@9.3.8`](https://github.com/TanStack/table) + [`@tanstack/vue-virtual@3.14.4`](https://github.com/TanStack/virtual) | 任务列表/调度历史通常单页 50~500 行、分片进度可达数千行；UI 库内置虚拟表可避免额外维护表头固定、排序、列宽与选择态样式。仅在需要高度自定义虚拟表格或选择 Lit/无头路线时，再引入框架无关的 TanStack Table + Virtual。 |
| **SSE 实时日志流与长日志渲染** | **浏览器原生 `fetch()` + `ReadableStream` + `TextDecoderStream`** + 轻量虚拟滚动（`@tanstack/vue-virtual` 或 Naive UI `n-virtual-list` / `n-log`） | **重要标准限制**：MDN 明确指出原生 [`EventSource`](https://developer.mozilla.org/en-US/docs/Web/API/EventSource) **不支持自定义 HTTP 请求头**（无法携带 `Authorization: Bearer <token>` 或自定义多租户头 `X-Tenant-Id`），若把 Token 拼入 QueryString 会导致代理日志与浏览器历史泄露凭据。使用原生 `fetch()` + `response.body.pipeThrough(new TextDecoderStream())`[^mdn-streams] + `AbortController` 仅需约 60~80 行代码即可实现带鉴权头、手动重连与 `Last-Event-ID` 续传的零依赖 SSE 客户端；日志容器内同时限制内存中滚动窗口上限（如环形缓冲保留最近 1 万~5 万行），防止长跑任务 OOM。 |
| **动态 JSON Schema 参数表单** | **自建轻薄 Schema 渲染器（约 200~350 行）**，直接映射成熟 UI 库表单控件 | 严守“不引入零散工具包”与“单人 + AI 可维护”原则，**不建议**引入 Formily / JSON Forms / RJSF 等重型表单引擎（学习曲线陡、包体大、与组件库版本绑定深）。任务参数本质为有限类型集合（`string` / `number` / `boolean` / `enum` / `date-time` / 嵌套对象 / 简单数组），基于标准 JSON Schema 子集编写纯 TypeScript 递归渲染组件，与宿主题及表单校验天然一体。 |
| **可选 DAG 工作流画布** | **Vue 3**：[`@xyflow/vue@2.1.0`](https://github.com/xyflow/xyflow)（MIT，39.5k★，替代已归档的 `bcakmakoglu/vue-flow`）<br>**React / Svelte**：同源 `@xyflow/react` / `@xyflow/svelte` | `bcakmakoglu/vue-flow` 已正式归档（`archived: true`，止步 `v1.48.2`），官方已全面整合至 `xyflow/xyflow` 统一仓库并共享底层引擎 `@xyflow/system`（[`xyflow.com`](https://xyflow.com/)）。若 V1 仅做只读 DAG 拓扑展示或极简串并行编排，亦可通过动态按需懒加载（`defineAsyncComponent` / dynamic `import()`）隔离画布包体，避免拖慢常规页面首屏；**Lit / Preact 缺少官方 XYFlow 封装**，若选型 Lit 需直接对接 `@xyflow/system` 或原生 SVG 自研交互。 |

[^mdn-streams]: MDN `ReadableStream` 与 `TextDecoderStream` 规范文档：<https://developer.mozilla.org/en-US/docs/Web/API/Streams_API/Using_readable_streams>、<https://developer.mozilla.org/en-US/docs/Web/API/TextDecoderStream>

---

## 4. 现代 Web 标准对跨框架嵌入的实际效力核查

本节基于 MDN Browser Compat Data（[`mdn/browser-compat-data`](https://github.com/mdn/browser-compat-data)）、W3C/WHATWG 规范、[`web-platform-dx/web-features`](https://github.com/web-platform-dx/web-features) 与 **Modern Web Guidance** 标准指引，逐项核查常被寄予厚望的现代浏览器原语，厘清“标准能解决什么”与“组件库生态还卡在哪里”。

### 4.1 关键现代 Web 平台特性支持度清单（截至 2026-12）

| Web 平台特性 | Baseline 状态与生效日期 | Chrome / Edge | Firefox | Safari / iOS | 在嵌入式控制台中的真实作用 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **CSS Cascade Layers (`@layer`)** | **Widely available**（2022-03-14）[^w3c-layer] | 99+ | 97+ | 15.4+ | 在 Light DOM 嵌入时声明确定性样式优先级（如 `@layer ateng-job-base, ateng-job-ui;`），**在 Shadow Root 内部同样独立按树生效**；消除选择器权重战争。 |
| **原生 `<dialog>` + Top Layer** | **Widely available**（2022-03）[^mdn-dialog] | 37+ | 98+ | 15.4+ | `showModal()` 原生提供 Top Layer、页面 `inert`、焦点管理与 `Esc` 关闭；在 Shadow DOM 内打开时直接升入全局 Top Layer，不丢失 Shadow 样式。*(注：`closedby` 属性仍为 Limited availability，Safari 未支持)*。 |
| **Constructable Stylesheets (`adoptedStyleSheets`)** | **Widely available**（2023-03）[^mdn-adopted] | 73+ | 101+ | 16.4+ | 多实例 Web Component 零拷贝共享解析后的 `CSSStyleSheet` 对象，避免重复插入 `<style>` 标签膨胀 DOM。 |
| **Shadow Parts (`::part()` / `exportparts`)** | **Widely available**（2020-07-28） | 73+ / 79+ | 72+ | 13.1+ | 允许宿主有选择地覆盖 Shadow DOM 内部显式暴露的语义部件样式，保持封装边界可控。 |
| **Container Queries（尺寸查询）** | **Widely available**（2023-02-14） | 105+ | 110+ | 16+ | 嵌入式面板响应**宿主容器宽度**而非整页视口宽度，是窄侧栏/多页签自适应布局的关键标准。 |
| **Form-Associated Custom Elements (`ElementInternals`)** | **Widely available**（2023-03-27） | 77+ / 79+ | 98+ | 16.4+ | 让自定义控件原生参与外层 `<form>` 提交与约束校验（不适合作为整个控制台的集成机制，仅适用于原子表单控件）。 |
| **Popover API (`popover` / `showPopover()`)** | **Newly available**（2025-01-27）[^mdn-popover] | 114+（116+ 完整） | 125+ | 17+（iOS 18.3 修复点击外部关闭缺陷） | **革命性 Top Layer 原语**：Shadow DOM 内元素调用 `showPopover()` 直接浮升至页面最顶层，绕开祖先 `overflow: hidden` 与 `z-index` 陷阱，同时**DOM 仍留在 Shadow Tree 内保持样式封装**。 |
| **CSS Anchor Positioning**（`anchor-name` / `position-area` / `position-try-fallbacks`） | 核心属性跨三引擎落地；完整生态与老旧内核仍需降级策略[^mdn-anchor] | 125–129+（部分新特性 157+） | 147+（核心属性已支持，部分组合行为与 Modern Web Guidance 严格基线仍存缺口） | 26+（部分细节 27+） | 规范定义 `anchor-name` 为 `tree-scoped`[^w3c-anchor]，支持同 Shadow Root 内元素锚定 Top Layer 浮层；**但**国内政企内网仍大量存在旧版 Chrome/Edge 内核，短期内生产级浮层定位仍需 `@supports` 渐进增强或 `@floating-ui/dom` 兜底。 |
| **`:host-context()`** | **Limited availability（切勿采用）** | 54+ / 79+ | **拒绝实现** | **拒绝实现** | Firefox 与 Safari 明确拒绝实现，属于 Chromium 独占死路；主题感知必须改用可穿透 Shadow 边界的 **CSS 自定义属性（`--*`）**。 |
| **现代 `Origin` API (`Origin.from(event)`)** | **Limited availability** | 145+ | 未支持 | 26.5+ | 用于 `postMessage` 防绕过起源校验与区分沙箱不透明 `"null"` 起源；现阶段须做特性检测并降级至 `new URL(event.origin)` 严格比对 + 拒绝 `"null"`。 |

[^w3c-layer]: CSS Cascade Layers 规范与 MDN 文档：<https://drafts.csswg.org/css-cascade-5/>、<https://developer.mozilla.org/en-US/docs/Web/CSS/@layer>
[^mdn-dialog]: MDN `<dialog>` 文档：<https://developer.mozilla.org/en-US/docs/Web/HTML/Element/dialog>
[^mdn-adopted]: MDN `ShadowRoot.adoptedStyleSheets` 文档：<https://developer.mozilla.org/en-US/docs/Web/API/ShadowRoot/adoptedStyleSheets>
[^mdn-popover]: WHATWG Popover 规范与 MDN 文档：<https://html.spec.whatwg.org/multipage/popover.html>、<https://developer.mozilla.org/en-US/docs/Web/API/Popover_API>
[^mdn-anchor]: MDN Browser Compat Data 源码实证 `anchor-name` / `position-area` / `position-try-fallbacks`：<https://github.com/mdn/browser-compat-data/blob/main/css/properties/anchor-name.json>、<https://github.com/mdn/browser-compat-data/blob/main/css/properties/position-area.json>
[^w3c-anchor]: W3C CSS Anchor Positioning Level 1 规范（`tree-scoped` 锚点名称查找规则）：<https://drafts.csswg.org/css-anchor-position-1/#anchoring>

### 4.2 关键解惑：Popover API + Anchor Positioning 能否真正化解组件库浮层逃逸？

**答案是“标准层面已可解，但主流 Vue/React 企业级组件库层面尚未接通”**：

- **平台原语层面（已打通）**：将下拉菜单/弹窗留在 Shadow DOM 内部并附加 `popover="manual"`（或模态使用 `<dialog>.showModal()`），触发时元素升入浏览器全局 Top Layer，既不会被宿主容器 `overflow: hidden` 裁切或 `z-index` 遮盖，又无需 Teleport 逃离 Shadow Root，样式封装 100% 完整。Web Awesome 的 [`popup.ts`](https://github.com/shoelace-style/webawesome/blob/main/packages/webawesome/src/components/popup/popup.ts) 正是用 **`popover="manual"` + `@floating-ui/dom` + `composed-offset-position`** 验证了这一混合架构。
- **主流企业级组件库现实（未打通）**：Naive UI、Element Plus、Arco Design Vue、Ant Design 与 Reka UI 的底层浮层（Select、DatePicker、Cascader、Tooltip、Dropdown、Modal）目前均基于框架 `<Teleport>` / `createPortal` 挂载至 `document.body` + JavaScript 计算坐标 + `z-index` 层叠管理，**均未切换至原生 HTML `popover` Top Layer**。
- **工程推论**：若控制台采用成熟 Vue/React 企业级组件库并强行套入 Shadow DOM，依然会正面撞上三大暗坑：
  1. **逃逸丢样式 vs 禁逃逸被裁切**：默认 Teleport 到 `body` 后脱离 Shadow Root 导致样式彻底丢失；若改回 Shadow Root 内普通容器（或 `teleported="false"`），一旦宿主外层内容区存在 `overflow: hidden` 或更低 `z-index` 层叠上下文，表格内下拉框与日期面板立即被裁切。
  2. **Event Retargeting 导致 `clickoutside` 与焦点陷阱失灵**：Shadow DOM 规范规定事件冒泡出 Shadow Root 后 `event.target` 会被重定向为 Host 元素（[`MDN Event.composedPath()`](https://developer.mozilla.org/en-US/docs/Web/API/Event/composedPath)）。凡未严格基于 `composedPath()` 实现外部点击判定的组件，都会出现“点击下拉选项瞬间被误判为外部点击而关闭”（如 `element-plus#22688`）或弹窗内焦点反复被抢回（如 `reka-ui#1667`）。
  3. **主题变量作用域错配**：传统静态 CSS 组件库将变量挂在 `:root` 或 `body` 下，无法在 Shadow Root 内生效（如 `element-plus#23654`、`arco-design-vue#2860`）；同时表单控件（`<input>` / `<button>` / `<select>`）受 UA 样式表约束不会自动继承字体，且 ARIA `id` 引用不能跨 Shadow 边界。

---

## 5. 四种三方宿主嵌入形态的真实工程代价对比

下图展示了四种形态与后端服务、三方宿主之间的边界与耦合结构：

```mermaid
flowchart LR
  Backend["ateng-job 后端服务 (Spring Boot)"] --> Jar["单 Jar 内置静态 SPA"]
  Jar -->|"直连访问 (零 Nginx)"| Browser1["独立控制台页签"]
  Jar -->|"复用作源站 + postMessage 桥"| Iframe["免登通信 iframe"]
  Host["三方业务管理后台 (任意技术栈)"] --> Iframe
  HostVue["三方管理后台 (仅限 Vue 3 宿主)"] --> Pkg["同生态组件包 @ateng/job-ui"]
  Host --> WC["跨框架 Web Component"]
  Pkg -.->|"共享宿主 Vue / Router / CSS 环境"| HostVue
  WC -.->|"共享 Window / 隔离 Shadow DOM"| Host
```

### 5.1 单 Jar 内置静态单页（类 Swagger UI / SpringDoc / Knife4j / Spring Boot Admin）

- **典型实现**：前端经 Vite 打包输出至后端模块 `classpath:/META-INF/resources/ateng-job/`（Spring Boot 默认静态资源查找首位路径[^sb-static]），配合相对路径构建（`base: './'`）与 Hash 路由（`createWebHashHistory()`），彻底消除非根 `server.servlet.context-path` 与反向代理 `X-Forwarded-Prefix` 下的 SPA 刷新 404 问题。后端仅需一个轻量配置端点（或注入 HTML `<meta>` / `window.__ATENG_JOB_CONFIG__`）下发当前 `contextPath`、API 前缀与开启特性。
- **真实优势**：
  - **部署零摩擦**：引入 Maven 依赖即开箱可用，零 Nginx 配置、零独立前端容器、前后端版本永远 100% 原子同步；
  - **鉴权极简**：与宿主同源同域部署时天然复用浏览器 Session Cookie 或既有网关登录态，零 CORS 配置；
  - **可复用作基座**：同一套构建产物无需任何重构，即可同时服务独立打开和 `iframe` 嵌入。
- **真实代价与边界**：
  - **非宿主菜单内同屏融合**：独立访问时脱离宿主左侧导航栏与面包屑（可通过顶部“返回宿主”链接缓解，但视觉仍是跳转模式）；
  - **安全白名单与网关透传**：宿主接入 Spring Security / Sa-Token 时需放行静态资源路径（如 `/ateng-job/**`），网关改写前缀时需开启 `server.forward-headers-strategy=framework`[^springdoc-ctx]；
  - **Jar 体积微增**：静态压缩产物（含按需 UI 库与字体/图标精简）通常增加 `0.5~1.8 MB`，对服务端 fat JAR 完全可接受。

[^sb-static]: Spring Boot 官方静态内容映射规范（`META-INF/resources` 优先级）：<https://docs.spring.io/spring-boot/reference/web/servlet.html#web.servlet.spring-mvc.static-content>
[^springdoc-ctx]: SpringDoc OpenAPI 关于反向代理与 `X-Forwarded-Prefix` 官方配置说明：<https://springdoc.org/#how-can-i-deploy-springdoc-openapi-ui-behind-a-reverse-proxy>

### 5.2 同生态组件包（Vue 3 宿主直接引入 `@ateng/job-ui` 挂载路由页签）

- **典型实现**：发布 NPM 包 `@ateng/job-ui`，导出 Vue 3 路由表或顶层组件 `<AtengJobConsole :api-base="..." :get-token="..." :tenant-id="..." :theme="..." />`，通过 `peerDependencies` 复用宿主 Vue 实例。
- **真实优势**：
  - **极致原生融合体验**：共享宿主多页签（KeepAlive）、浏览器地址栏、全局弹窗遮罩（可覆盖宿主侧边栏与顶栏）、全局快捷键与零首开白屏；
  - **请求与主题直连**：可直接传入宿主的 `fetch` / `axios` 实例或 Token 获取回调，无需跨文档序列化通信。
- **真实工程代价（容易被低估）**：
  - **技术栈强锁定**：直接将 React、Angular、Vue 2、JSP/Thymeleaf、低代码平台宿主拒之门外；
  - **依赖版本地狱与发布强耦合**：后端升级 `ateng-job` JAR 新增字段或接口时，三方宿主必须同步升级 NPM 包并重新打包发版；若宿主与 `@ateng/job-ui` 依赖不同主/次版本的 UI 库（如宿主用 Element Plus 而控制台用 Naive UI，或双方都用 Element Plus 但版本/自定义主题变量冲突），极易引发打包冲突或样式污染；
  - **样式隔离仍需防御**：即便同为 Vue 3，宿主的 Tailwind Preflight / 全局 CSS Reset（如 `* { box-sizing }`、`button { background: transparent }`）仍会破坏控制台样式，必须强制配合 CSS `@layer` + 自定义类名前缀（如 Naive UI `clsPrefix="aj"` + `preflightStyleDisabled`）。

### 5.3 跨框架 Web Component（`<ateng-job-console>`）

- **典型实现**：基于 Vue 3.5 `defineCustomElement`（内置运行时）或 Lit 构建独立 ESM/UMD 脚本（可直接由后端 Jar 提供 `/ateng-job/wc.js` 避免宿主发版耦合），宿主页面只需插入 `<ateng-job-console>` 并绑定属性/事件。
- **真实优势**：
  - **跨框架同屏渲染**：无需 `iframe` 矩形视口硬隔离，支持通过 CSS 变量（`--aj-primary-color` 等）自然穿透 Shadow DOM 实现主题同步；可通过 CustomEvent（设 `bubbles: true, composed: true`）直接传递 JS 对象。
- **真实工程代价（本调研核心高风险区）**：
  - **Shadow DOM 模式（`shadowRoot: true`）的组件库修补黑洞**：如第 3、4 节源码实证，套壳 Element Plus / Arco / Reka UI 面临预编译 `:root`/`body` 失效、无全局弹窗挂载目标、事件重定向与焦点陷阱失效等顽疾；即便选用支持 `styleMountTarget` 的 Naive UI，仍需接管所有顶级浮层的 `:to` 容器，并在复杂宿主布局中承担 `overflow: hidden` 裁切风险。
  - **Light DOM 模式（`shadowRoot: false`）退化为弱隔离**：放弃 Shadow DOM 虽可规避浮层样式丢失与事件重定向，但立刻失去样式防护——宿主的全局 CSS / Tailwind 规则会双向互相污染，且仍存在 Vue 3.5 Light DOM + Teleport 边缘路径维护风险，同时自带一份 Vue 运行时导致宿主内存与包体重复。
  - **改走纯 Lit + 原生/Web Awesome 路线的隐性成本**：虽可彻底根治 Shadow DOM 浮层问题，但开源免费版缺失 DataTable、DatePicker、Combobox 与中文表单体系，单人维护者需自研或拼装大量高频企业级控件，严重背离“高 ROI + 单人可持续维护”原则。
  - **路由接管限制**：无法直接接管宿主 `window.history`，必须运行在受控内存路由或属性驱动模式下，深链与浏览器前进/后退仍需手动桥接。

### 5.4 免登通信 `iframe`（`postMessage` 鉴权桥接 + 静态控制台底座复用）

- **典型实现**：直接复用单 Jar 内置静态控制台作为源站（如 `/ateng-job/index.html?embed=1`），宿主页面在内容区铺满 `<iframe src="..." style="width:100%;height:100%;border:0;">`，通过一套极简（<150 行 TS）的 `postMessage` 桥接协议同步鉴权、租户、主题与深链路由。
- **真实优势**：
  - **100% 物理级隔离与零技术栈约束**：独立 JS 全局上下文、独立 CSS 渲染树、独立路由栈、零 `peerDependencies` 冲突；宿主无论使用 Vue 2/3、React 18/19、Angular 还是传统服务端渲染均可 10 分钟内接入；
  - **前后端版本天然解耦**：静态控制台直接由 `ateng-job` 后端 JAR 托管，控制台升级随服务端发布即时生效，**三方宿主零改代码、零重发前端包**；
  - **极低单人研发与测试成本**：开发与测试始终围绕标准单页应用展开，成熟 Vue 3 UI 库（Naive UI / Element Plus）的所有弹窗、日期选择器、虚拟表格、DAG 画布 100% 处于标准 Light DOM 环境中零魔改运行。
- **关键工程规范与真实体验折中**：
  - **鉴权桥接与 Cookie 陷阱规避**：**切忌依赖跨域第三方的 Cookie 传递登录态**（受 Safari ITP、浏览器第三方 Cookie 限制以及 `SameSite=None; Secure; Partitioned` / CHIPS 强制 HTTPS 约束[^mdn-chips]，在企业内网 HTTP 环境极易失效）。推荐采用 **“一次性短效换票（Ticket）或宿主 `postMessage` 握手注入短期 Access Token（仅存内存变量，不落 `localStorage`）+ Token 过期时向宿主发起 `AUTH_REFRESH_REQUEST` 请求续期”**，所有 API 与 SSE `fetch` 流均走标准 `Authorization: Bearer <token>` 与 `X-Tenant-Id` 请求头。
  - **安全头与起源校验**：
    - 控制台响应头配置 `Content-Security-Policy: frame-ancestors 'self' https://host-admin.example.com` 精确白名单授权嵌入（取代已废弃的 `X-Frame-Options`[^mdn-csp]）；
    - `postMessage` 监听器严禁使用 `startsWith()` / `includes()` 模糊匹配，必须严格校验精确 `(scheme, host, port)` 并拒绝对 `"null"` 不透明起源做等值比较（支持 `Origin.from(event)` 特性检测并回退 `new URL(event.origin)` 校验，或握手后转为独占 `MessageChannel` 通信）。
  - **布局与高度同步策略**：**强烈推荐采用“固定填满宿主内容区视口（`100%` 高度）+ 控制台内部自滚动”**，而非基于 `ResizeObserver` 动态撑高 `iframe`。原因：高密度表格、固定表头、日志滚动视口与分页栏在内部自滚动模式下体验远优于整页双滚，且彻底消除高度同步抖动与 `position: sticky` 失效。
  - **诚实的体验折中（物理不可消除边界）**：
    1. **模态框遮罩范围受限**：确认弹窗与抽屉的半透明遮罩仅覆盖 `iframe` 内容区，无法覆盖宿主左侧菜单栏与顶部导航条（行业内 Grafana、Kibana、Jenkins、企业中台微应用普遍接受该折中；极少数全屏需求可由宿主提供全屏按钮）；
    2. **地址栏与深链同步**：默认刷新页面会回到 `iframe` 初始地址，需通过约 30 行 `postMessage` 协议将子路由路径同步到宿主 URL 的 query/hash（如 `?jobPath=/tasks/123`），并在控制台内提供一键“复制当前任务链接”；
    3. **焦点与全局快捷键**：焦点在 `iframe` 内时宿主全局快捷键（如 `Ctrl+K` 全局搜索）不会自动触发，需按需在桥接协议中转发特定快捷键。

[^mdn-chips]: MDN CHIPS（`Partitioned` Cookie）与 `SameSite` 规范文档：<https://developer.mozilla.org/en-US/docs/Web/Privacy/Guides/Privacy_sandbox/Partitioned_cookies>
[^mdn-csp]: MDN `CSP: frame-ancestors` 指令文档：<https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Content-Security-Policy/frame-ancestors>

### 5.5 四种嵌入形态工程复杂度与 ROI 总览矩阵

| 评估维度 | 单 Jar 静态 SPA | 同生态组件包 (`@ateng/job-ui`) | 跨框架 Web Component | 免登通信 `iframe`（复用静态 SPA） |
| :--- | :--- | :--- | :--- | :--- |
| **宿主技术栈覆盖面** | 100%（独立打开/链接跳转） | 仅限同主版本框架（如 Vue 3） | 理论上 100%（含任意框架/原生页） | **100%**（Vue 2/3、React、Angular、多页） |
| **宿主同屏融合体验** | 低（独立页签，无宿主菜单） | **极高**（共享菜单、遮罩、KeepAlive） | 高（同屏渲染，遮罩可覆盖全页） | **中高**（同屏嵌入宿主内容区；遮罩限于框内） |
| **样式与运行时隔离度** | 完全隔离 | 弱（易受宿主 Reset/Tailwind/UI 版本冲突） | 中（Shadow DOM 隔样式但共 Window；浮层坑深） | **100% 完全隔离**（CSS / JS / 路由全独立） |
| **成熟 UI 库兼容度** | **100% 原生无痛** | 中高（需 `@layer` + 前缀防冲突） | **低~中**（Teleport 逃逸/变量/`:root`/点击外部关闭坑多） | **100% 原生无痛** |
| **前后端版本解耦度** | **极高**（随 Jar 原子升级） | **低**（后端升级常倒逼宿主发版升 NPM） | 高（后端托管 JS 脚本可随 Jar 升级） | **极高**（直接复用单 Jar 静态产物，宿主零发版） |
| **单人 + AI 研发与维护成本** | **极低（基线 1x）** | 中高（1.6~2.2x，多宿主版本矩阵回归） | **极高（2.5~4x，Shadow DOM/浮层长尾 Bug）** | **低（1.1~1.25x，仅增量维护桥接 SDK）** |
| **综合投入产出比（ROI）** | ⭐⭐⭐⭐⭐（必备基线底座） | ⭐⭐⭐（仅适合强绑定同构宿主的高阶扩展） | ⭐~⭐⭐（重表单/重表格后台极不划算） | ⭐⭐⭐⭐⭐（与单 Jar 静态 SPA 组合形成最优跨栈嵌入解） |

---

## 6. 拍板前建议执行的轻量 Prototype 验证清单

在正式锁死前端技术栈与嵌入形态 ADR 前，针对调研中识别出的高风险假设，建议按决策倾向有选择地执行以下 1~2 小时级轻量 Prototype 验证（不涉及任何生产代码）：

1. **单 Jar 静态 SPA 与免登 `iframe` 桥接验证原型（最高优先级）**：
   - **验证目标**：
     - Spring Boot `classpath:/META-INF/resources/ateng-job/` 在非根 `server.servlet.context-path=/erp` 与反向代理前缀改写下，Vite `base: './'` + Hash 路由的静态资源、API 前缀、动态主题（明暗切换 + 主色 Token 注入）与 `postMessage` 内存态 Token 鉴权续期闭环；
     - `fetch()` + `ReadableStream` + `TextDecoderStream` 携带 `Authorization` / `X-Tenant-Id` 请求头消费高频 SSE 日志，配合虚拟滚动压测 50,000 行日志的内存占用与 60fps 滚动流畅度；
     - `CSP frame-ancestors` + 严格 `Origin` 校验及 URL Query 深链双向同步在刷新/后退时的边界表现。
2. **Vue 3.5 + Naive UI Shadow DOM 浮层兼容验证原型（仅当意向跨框架 Web Component 时必做）**：
   - **验证目标**：使用 Vue 3.5 `defineCustomElement` 包装 **Naive UI（开启 `styleMountTarget`）**，挂载进带 `overflow: hidden` 且含 Tailwind 全局 Reset 的异构宿主页面（如 React 宿主），实测以下 5 项高危用例：
     1. 表格滚动容器内展开 `n-select` / `n-date-picker` / `n-dropdown` 是否被裁切或坐标偏移；
     2. 打开 `n-modal` / `n-drawer` 并在其内部操作下拉选择框时，`clickoutside` 与 `Esc` 键关闭顺序是否正常；
     3. 宿主根元素切换暗黑模式或修改 `--aj-primary-color` CSS 变量时，Shadow DOM 内外组件及弹窗主题是否同步生效；
     4. 打包产物开启 Gzip 后的实际首屏传输体积；
     5. 连续挂载/卸载 Web Component 实例 20 次后，检查内存与 `shadowRoot` 样式节点是否泄露。
3. **同生态 Vue 3 组件包样式与依赖隔离验证原型（仅当意向 `@ateng/job-ui` NPM 包时必做）**：
   - **验证目标**：构建最小 `@ateng/job-ui`（含 Naive UI `clsPrefix="aj"` + `preflightStyleDisabled` + `@layer` 包装），安装至一个已集成 **Element Plus + Tailwind CSS** 的真实 Vue 3 宿主工程中，验证按钮/输入框/表格/弹窗零样式串扰、Vue Router 动态路由挂载及打包去重（`vue` 单例共享）是否稳定。

---

## 7. 一手权威引用清单

- **Web 平台标准与兼容性**
  - W3C CSS Cascade Layers Level 5: <https://drafts.csswg.org/css-cascade-5/>
  - W3C CSS Anchor Positioning Level 1: <https://drafts.csswg.org/css-anchor-position-1/#anchoring>
  - WHATWG HTML Living Standard — Popover API: <https://html.spec.whatwg.org/multipage/popover.html>
  - WHATWG HTML Living Standard — Form-Associated Custom Elements: <https://html.spec.whatwg.org/multipage/custom-elements.html#form-associated-custom-elements>
  - MDN Browser Compat Data（源码仓库）: <https://github.com/mdn/browser-compat-data>
  - W3C / WebDX `web-features` Baseline 规范库: <https://github.com/web-platform-dx/web-features>
  - MDN `<dialog>`: <https://developer.mozilla.org/en-US/docs/Web/HTML/Element/dialog>
  - MDN `ShadowRoot.adoptedStyleSheets`: <https://developer.mozilla.org/en-US/docs/Web/API/ShadowRoot/adoptedStyleSheets>
  - MDN `Event.composedPath()`: <https://developer.mozilla.org/en-US/docs/Web/API/Event/composedPath>
  - MDN `EventSource` 与 Streams API: <https://developer.mozilla.org/en-US/docs/Web/API/EventSource>、<https://developer.mozilla.org/en-US/docs/Web/API/Streams_API/Using_readable_streams>
  - MDN `CSP: frame-ancestors` 与 CHIPS Partitioned Cookies: <https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Content-Security-Policy/frame-ancestors>、<https://developer.mozilla.org/en-US/docs/Web/Privacy/Guides/Privacy_sandbox/Partitioned_cookies>
- **前端框架官方规范与源码**
  - Vue 3 Web Components 官方文档与源码: <https://vuejs.org/guide/extras/web-components.html>、<https://github.com/vuejs/core/blob/main/packages/runtime-dom/src/apiCustomElement.ts>
  - Vue 3 Custom Elements 关键 Issue 追踪: [`#4662`](https://github.com/vuejs/core/issues/4662)、[`#13899`](https://github.com/vuejs/core/issues/13899)、[`#13955`](https://github.com/vuejs/core/issues/13955)
  - Lit 官方文档: <https://lit.dev/docs/components/shadow-dom/>
  - Preact 官方文档与 Custom Elements: <https://preactjs.com/guide/v10/web-components/>、<https://preactjs.com/guide/v10/signals/>、<https://github.com/preactjs/preact-custom-element>
  - React 19 Custom Elements 官方发布说明: <https://react.dev/blog/2024/12/05/react-19#support-for-custom-elements>
  - Svelte 5 Custom Elements 官方文档: <https://svelte.dev/docs/svelte/custom-elements>
- **UI 组件生态、DAG 画布与 Spring Boot 静态托管**
  - Naive UI 源码实证: [`use-style.ts`](https://github.com/tusen-ai/naive-ui/blob/main/src/_mixins/use-style.ts)、[`ConfigProvider.ts`](https://github.com/tusen-ai/naive-ui/blob/main/src/config-provider/src/ConfigProvider.ts)、[`use-adjusted-to.ts`](https://github.com/tusen-ai/naive-ui/blob/main/src/_utils/composable/use-adjusted-to.ts)
  - Element Plus 源码与 Shadow DOM Issue: [`theme.scss`](https://github.com/element-plus/element-plus/blob/dev/packages/theme-chalk/src/mixins/theme.scss)、[`#4462`](https://github.com/element-plus/element-plus/issues/4462)、[`#22688`](https://github.com/element-plus/element-plus/issues/22688)、[`#23654`](https://github.com/element-plus/element-plus/issues/23654)
  - Arco Design Vue 源码与 Shadow DOM Issue: [`config-provider.vue`](https://github.com/arco-design/arco-design-vue/blob/main/packages/web-vue/components/config-provider/config-provider.vue)、[`#2860`](https://github.com/arco-design/arco-design-vue/issues/2860)
  - Reka UI Shadow DOM Issue: [`#1667`](https://github.com/unovue/reka-ui/issues/1667)
  - Web Awesome（Shoelace 继任）弹窗源码与组件列表: [`popup.ts`](https://github.com/shoelace-style/webawesome/blob/main/packages/webawesome/src/components/popup/popup.ts)、<https://webawesome.com/docs/components/date-picker>
  - Ant Design CSS-in-JS Shadow DOM 兼容文档: <https://ant.design/docs/react/compatible-style>
  - XYFlow（含 `@xyflow/vue`）与 TanStack Table / Virtual: <https://github.com/xyflow/xyflow>、<https://github.com/TanStack/table>、<https://github.com/TanStack/virtual>
  - Spring Boot 静态资源与反向代理托管文档: <https://docs.spring.io/spring-boot/reference/web/servlet.html#web.servlet.spring-mvc.static-content>、<https://springdoc.org/#how-can-i-deploy-springdoc-openapi-ui-behind-a-reverse-proxy>
