---
status: accepted
date: 2026-12-27
---

# ADR-0005：前端核心技术栈、单 Jar 静态 SPA 与免登 `iframe` 交付形态

为兑现 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) 确立的“嵌入式极简起步 + 旗舰云原生调度控制台”定位并严守零杂牌工具包与单人 + AI Agent 长期可持续维护红线，基于两项一手前端技术调研（[embedded-console-frontend.md](https://github.com/atengk/ateng-job/blob/research/embedded-console-frontend/docs/research/embedded-console-frontend.md) 与 [frontend-vue-vs-react.md](https://github.com/atengk/ateng-job/blob/research/frontend-vue-vs-react/docs/research/frontend-vue-vs-react.md)），我们正式确立以下前端架构与三方宿主交付方案：

- **三方系统控制台主交付形态（一套代码两用）**：采用 **单 Jar 内置静态 SPA**（Vite `base: './'` + Hash 路由打包至 `classpath:/META-INF/resources/ateng-job/`，零 Nginx 开箱即用，且天然支持独立前后端分离托管）+ **轻薄免登通信 `iframe` 桥接 SDK**（<150 行 TypeScript）。宿主无论使用 Vue、React、Angular 或传统服务端渲染，均可零依赖冲突嵌入内容区，且控制台升级随后端 JAR 原子生效、宿主零发版耦合。
- **前端核心框架与 UI 底座**：采用 **React 19 + TypeScript（严格模式）+ Vite + pnpm**；UI 底座采用 **Tailwind CSS v4 + `shadcn/ui`（单包 `@base-ui/react` 无头原语，源码落仓完全受控）+ `lucide-react` + TanStack Table / TanStack Virtual / TanStack Query + React Router + 按需 Apache ECharts 6**；M3 可视化 DAG 画布采用 **`@xyflow/react`** 并通过动态 `import()` 按需懒加载隔离首屏包体。
- **零杂牌工具包与浏览器原生能力优先**：明确禁止引入 `axios`、`lodash`、`moment`/`dayjs`、`Redux`/`Zustand`、`Formily`/`RJSF`；实时 SSE 日志流统一使用浏览器原生 `fetch()` + `ReadableStream` + `TextDecoderStream` + `AbortController`（原生支持 `Authorization: Bearer` 与多租户 `X-Tenant-Id` 请求头，规避原生 `EventSource` 无法携带自定义请求头的限制）；DTO 参数表单自建约 250 行轻薄 JSON Schema 递归渲染器；日期时间展示基于原生 `Intl.DateTimeFormat`，并一次性自封精确到秒的 `DateTimeRangePicker` 控件。
- **同仓分治联编**：Maven 默认构建跳过前端编译（纯 Java 开发与单测零 Node 依赖），仅在显式激活 `-Pbuild-ui` 或 CI 发版时编译前端产物并封装入静态资源壳模块。

## Considered Options

- **跨框架 Shadow DOM Web Component（`<ateng-job-console>`）**：已被否决。一手源码核查证实，截至 2026-12，Naive UI、Element Plus、Arco Design Vue、Ant Design 与 Reka UI 的浮层系统全部仍基于 `<Teleport>` / Portal + `z-index`，并未迁移至原生 `Popover API` Top Layer，强行套壳 Shadow DOM 会面临弹窗样式丢失/裁切、Event Retargeting 导致 `clickoutside` 失效与主题变量错配等长尾维护黑洞；而纯 Lit 生态（Web Awesome）将 DataTable、DatePicker、Combobox 锁在商业 Pro 墙内。
- **Vue 3.5（Element Plus / `shadcn-vue` + `@xyflow/vue`）**：经严格评估后暂未采用。在免登 `iframe` 成为跨框架嵌入主力后，两端对任意宿主框架的集成能力已完全拉平；本机 `esbuild` 实测整站打包体积中 `React 19 + Base UI`（~460 kB gzip）反轻于 `Vue 3 + Naive UI`（~487 kB gzip）；鉴于全球一线现代调度台 8/11 均站队 React（含 Prefect 从 Vue 迁回 React）、`@xyflow/react` 拥有官方 `React Flow UI` 模板与 600 倍生态厚度，且 React 19 + `shadcn/ui` 在单人 + AI Agent 生成顶级运维大盘方面上限更高，最终选择 React 19。
- **React 19 + Ant Design v6**：暂未作为主 UI 底座。虽开箱控件齐全，但默认包体更重（~655 kB gzip）且视觉偏向传统后台风格；采用 Tailwind v4 + `shadcn/ui`（`@base-ui/react` 单包仅 5 直接依赖）既消除了过往 Radix 多包碎片化问题，又能对齐现代云原生旗舰控制台审美与极致明暗/主色变量同步。
- **M1 同期发布同生态宿主原生 NPM 组件包**：已被否决。重度绑定宿主框架主版本并导致后端升级倒逼宿主重新发版，综合 ROI 远低于免登 `iframe`。

## Consequences

- **免登 `iframe` 安全与交互硬规范（纳入 M1 规格与 Playwright E2E 强制验收门禁）**：
  1. **严禁依赖第三方 Cookie**：统一通过 `postMessage` 握手将短期 Access Token 注入内存态变量（不落 `localStorage`），过期时向宿主发起 `AUTH_REFRESH_REQUEST` 静默续期；
  2. **严格安全防线**：后端输出 `Content-Security-Policy: frame-ancestors` 白名单授权嵌入；`postMessage` 监听必须精确校验 `(scheme, host, port)` 并拒绝不透明 `"null"` 起源；
  3. **跨引擎主题与布局规范**：通过初始 URL `?theme=` 参数叠加 `postMessage` 显式同步亮/暗主题与主色 CSS 变量（规避 Safari `iframe` 不继承外层 `color-scheme` 的差异）；采用视口 `100%` 铺满 + 内部自滚动布局，并通过轻量桥接协议将子路由同步至宿主 URL Query；
  4. **非根路径与大数据压测门禁**：M1 E2E 必须实测非根 `server.servlet.context-path` 反向代理路径前缀、免登续期闭环以及 50,000 行高频 SSE 实时日志虚拟滚动流畅度（不另设架构期一次性 Prototype 工单）。
- **诚实接受的体验折中**：在 `iframe` 嵌入态下，模态弹窗半透明遮罩限于内容区域（不覆盖宿主侧边菜单栏），可通过宿主全屏按钮辅助缓解。
- **精准时间范围选择器前置封装义务**：因 `shadcn/ui` 原生不含精确到秒的日期时间范围选择器，M1 前端骨架阶段需一次性封装约 200 行受控 `DateTimeRangePicker` 供任务历史检索与延迟触发复用。
