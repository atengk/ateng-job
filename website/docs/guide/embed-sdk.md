# 免登 `iframe` 与 `@atengk/job-embed` SDK

> **场景痛点**：跨框架把调度控制台嵌入企业统一门户（Vue 3、React、Angular 或传统服务端页面）时，既不能引入 CSS/JS 全局污染或依赖版本冲突，也不能用容易被第三方 Cookie 拦截或 `localStorage` 泄露的方案，还必须避免宿主与子页出现“双侧栏”和切账号瞬态 403。

AtengJob 交付零运行时依赖的桥接 SDK，并提供**单一源码真源下的双形态分发**：

| 交付形态 | 获取方式 | 适用场景 |
| :--- | :--- | :--- |
| **npm 包 [`@atengk/job-embed`](https://www.npmjs.com/package/@atengk/job-embed)** | `pnpm add @atengk/job-embed`（ESM + CJS + 完整 `.d.ts` + `./iife` 子路径，零运行时依赖） | 现代前端工程（Vite / React / Vue / Angular / TypeScript） |
| **单 Jar 内置 IIFE 脚本** | `<script src="${contextPath}/ateng-job/embed-sdk.js"></script>` | 零构建、传统页面或希望和后端版本自动保持一致的宿主 |

::: code-group

```bash [pnpm（推荐）]
pnpm add @atengk/job-embed
# 抢先体验预发版（next 标签）
pnpm add @atengk/job-embed@next
```

```bash [npm]
npm install @atengk/job-embed
# 抢先体验预发版（next 标签）
npm install @atengk/job-embed@next
```

```bash [yarn]
yarn add @atengk/job-embed
# 抢先体验预发版（next 标签）
yarn add @atengk/job-embed@next
```

:::

> 包产物结构、CJS / `./iife` 入口说明与全量制品坐标见 [下载、安装与官方制品仓库](../reference/packages-and-releases.md)。

## 1. 安全前置配置（后端白名单）

控制台端使用 `AtengJobConsoleSecurityFilter` 输出 `Content-Security-Policy: frame-ancestors`，并向首页注入 `<meta name="ateng-job-allowed-origins">` 作为权威起源白名单（严禁 `*` 或 `"null"`）：

```yaml
ateng:
  job:
    console:
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com"
        # 本地联调提示：Vite 等开发服务器可能监听 127.0.0.1 或 localhost，
        # 因 CSP 严格按精确 (scheme, host, port) 匹配，本地联调建议同时列出两者
        - "http://localhost:5173"
        - "http://127.0.0.1:5173"
```

> 若宿主集成了 Spring Security，务必关闭其默认 `X-Frame-Options: DENY`：`http.headers(h -> h.frameOptions(f -> f.disable()));`。

::: tip 本地联调与跨源 CORS 范围提示
- **`localhost` 与 `127.0.0.1` 属于不同起源**：`ateng.job.console.frame-ancestors` 严格按 `(scheme, host, port)` 精确比对（安全设计），Vite 等前端开发服务器常默认绑定 `http://127.0.0.1:5173`，仅填 `http://localhost:5173` 会导致 `iframe` 被浏览器 CSP 静默拦截。本地联调时建议同时列出两者，生产环境仅保留正式 HTTPS 门户起源。
- **控制面 API 无需额外开放 CORS**：跨源 `iframe` 嵌入模式下，子页内的控制台前端与 `/ateng-job/api/v1/**` 始终**同源于控制台后端**，无需为控制面端点配置 CORS；仅当宿主前端页面本身直接调用宿主业务 `/api/**` 接口时才需要配置业务侧 CORS。
:::

## 2. 9 消息安全握手、能力位透传与内存态静默续期时序

```mermaid
sequenceDiagram
    participant Host as 宿主门户 (@atengk/job-embed)
    participant Frame as AtengJob 控制台 (?embed=1)
    participant API as 控制面 REST / SSE

    Note over Frame: 挂起全部业务请求，防首屏 401 风暴（超时 5s 提示诊断信息）
    Frame->>Host: 1. READY（namespace=ateng-job, version=1）
    Host->>Frame: 2. INIT（accessToken、expiresAt、tenantId、theme、primaryColor、density、sidebar、initialPath）
    Note over Frame: 仅驻留内存闭包（绝不写入 localStorage / sessionStorage / Cookie）
    Frame->>API: 3. 携 Authorization Bearer + X-Tenant-Id 发起 /bootstrap 与业务请求
    API-->>Frame: 4. 返回 200（含 capabilities.logSearch / celExpression）并渲染视图
    Frame->>Host: 5. CAPABILITIES（透出 logSearch / celExpression，供 sidebar=hidden 动态裁剪宿主菜单）
    Frame->>Host: 6. ROUTE_CHANGE（宿主同步地址栏 ?jobPath=）
    Note over Frame: 令牌临期或收到 401 时触发单飞续期
    Frame->>Host: 7. AUTH_REFRESH_REQUEST（带 requestId）
    Host->>Frame: 8. AUTH_TOKEN（注入新内存态令牌，可选带 tenantId 原子切租户）
    Host->>Frame: 9. THEME_CHANGE / TENANT_CHANGE / NAVIGATE（动态联动外观、侧栏三态与子路由）
```

## 3. `EmbedMountOptions` 全部 20 项挂载参数

| 参数名 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `consoleUrl` | `string` | **必填** | 控制台入口地址（如 `https://jobs.example.com/ateng-job/` 或相对路径 `/ateng-job/`），仅允许 HTTP(S) |
| `container` | `HTMLElement` | - | 自动创建 `100% × 100%` 无边框 `iframe` 并追加至该容器（与 `iframe` 二选一必填） |
| `iframe` | `HTMLIFrameElement` | - | 复用宿主已有的 `iframe` 元素 |
| `allowedOrigin` | `string` | 由 `consoleUrl` 推导 | 显式锁定目标精确起源（必须与 `consoleUrl` 起源一致，严禁 `*` 或 `"null"`） |
| `authMode` | `'token' \| 'cookie'` | `'token'` | `'token'` 走内存态令牌握手；同源宿主可选 `'cookie'` 直接复用会话 Cookie |
| `authHeaderName` | `string` | `'Authorization'` | 自定义控制面 REST / SSE 携带内存态令牌的 HTTP 头名（如适配 Sa-Token 的 `'satoken-admin'`）；遵循 RFC 9110 Token 校验并拒绝 `Host`/`Cookie`/`X-Forwarded-*`/`X-Ateng-Job-Proxy-Secret` 等高危保留头 |
| `authHeaderPrefix` | `string` | `'Bearer '` | 认证头值前缀；传 `''` 发送裸令牌（无前导空格），传 `'Token '` 保留尾随空格 |
| `tenantHeaderName` | `string` | `'X-Tenant-Id'` | 自定义控制面 REST / SSE 传递 `TenantScope` 覆盖值的 HTTP 头名（如 `'X-Ateng-Job-Tenant'`），规避宿主网关既有 `X-Tenant-Id` 强校验冲突；嵌入式直挂网关可同步配 `ateng.job.console.tenant-header` |
| `tenantId` | `string` | - | 初始租户域标识（`≤ 64` 字符，不含控制字符） |
| `theme` | `'light' \| 'dark'` | - | 初始外观主题（同步写入 URL Query 防首屏白屏闪烁） |
| `primaryColor` | `string` | - | 初始品牌主色（仅允许安全 Hex 或纯数字 `rgb()`/`hsl()`/`oklch()`，阻断 CSS 注入） |
| `density` | `'default' \| 'compact'` | - | 初始布局密度（`compact` 适合信息密集型企业管理台） |
| `sidebar` | `'expanded' \| 'collapsed' \| 'hidden'` | `'expanded'` | 控制台左侧菜单三态；由宿主左侧菜单接管导航时强烈推荐设为 **`'hidden'`** |
| `initialPath` | `string` | - | 初始子路由（仅放行 `/overview`、`/definitions`、`/calendars`、`/workflows`、`/executions`、`/log-search`、`/nodes` 及单层查询串） |
| `syncHostQuery` | `boolean \| string` | `'jobPath'` | 同步控制台路由到宿主地址栏查询参数名；传 `false` 关闭地址栏同步 |
| `getAccessToken` | `(reason: 'init' \| 'refresh') => ...` | - | 同步或异步返回令牌字符串或 `{ accessToken, expiresAt? }`（仅 `authMode: 'token'` 调用） |
| `onReady` | `() => void` | - | 收到子页 `READY` 并发送完 `INIT` 后回调 |
| `onCapabilities` | `(capabilities: EmbedCapabilities) => void` | - | 控制台完成 `/bootstrap` 并透出运行时能力位（`{ logSearch, celExpression }`）或能力变更时回调，便于 `sidebar: 'hidden'` 宿主动态显隐「日志检索」等菜单 |
| `onRouteChange` | `(path: string, search: string) => void` | - | 子页路由变化时回调，方便宿主高亮自身菜单激活态 |
| `onAuthRefreshError` | `(error: unknown) => void` | - | `getAccessToken` 抛错时回调（SDK 不下发空 Token，由控制台 5s 超时兜底提示） |

## 4. `EmbedBridgeHandle` 全部 8 项句柄成员

| 成员 | 签名 | 说明 |
| :--- | :--- | :--- |
| `iframe` | `readonly HTMLIFrameElement` | 当前受管 `iframe` DOM 引用 |
| `getCapabilities` | `() => EmbedCapabilities \| null` | 返回最近一次收到的运行时能力位只读副本（`{ logSearch, celExpression }`）；尚未收到前返回 `null` |
| `setToken` | `(accessToken: string, expiresAt?: number, tenantId?: string) => void` | 主动推送新内存态令牌；**传入第 3 参数 `tenantId` 可在单条消息内原子切换令牌与租户，彻底消除跨租户切账号瞬态 403** |
| `setTheme` | `(options: { theme?, primaryColor?, density?, sidebar? }) => void` | 实时联动更新主题、品牌主色、密度与侧栏模式 |
| `setSidebar` | `(mode: 'expanded' \| 'collapsed' \| 'hidden') => void` | 快捷切换控制台左侧栏三态 |
| `setTenant` | `(tenantId: string) => void` | 动态切换当前租户域并刷新数据 |
| `navigate` | `(path: string) => void` | 宿主菜单驱动控制台切换子视图（同步更新地址栏 Query） |
| `destroy` | `() => void` | 移除 `message` 与 `popstate` 事件监听，组件卸载时务必调用 |

## 5. 多前端框架接入范例

### React 18 / 19 宿主接入（npm `@atengk/job-embed`）

```tsx
import { useEffect, useRef } from 'react';
import { mount, type EmbedBridgeHandle } from '@atengk/job-embed';

export function JobConsoleView({
  theme,
  tenantId,
  activeRoute,
  fetchToken,
}: {
  theme: 'light' | 'dark';
  tenantId: string;
  activeRoute: string;
  fetchToken: (reason: 'init' | 'refresh') => Promise<{ accessToken: string; expiresAt: number }>;
}) {
  const containerRef = useRef<HTMLDivElement>(null);
  const bridgeRef = useRef<EmbedBridgeHandle | null>(null);

  useEffect(() => {
    if (!containerRef.current) return;
    const bridge = mount({
      container: containerRef.current,
      consoleUrl: 'https://jobs.example.com/ateng-job/',
      theme,
      primaryColor: '#0369a1',
      density: 'compact',
      sidebar: 'hidden',
      tenantId,
      initialPath: activeRoute,
      getAccessToken: fetchToken,
      onCapabilities: (caps) => {
        // 按后端运行时装配情况动态显隐宿主侧「日志检索」菜单
        setShowLogSearchMenu(caps.logSearch);
      },
    });
    bridgeRef.current = bridge;
    return () => {
      bridge.destroy();
      bridgeRef.current = null;
    };
  }, []);

  useEffect(() => {
    bridgeRef.current?.setTheme({ theme });
  }, [theme]);

  useEffect(() => {
    bridgeRef.current?.navigate(activeRoute);
  }, [activeRoute]);

  return <div ref={containerRef} style={{ width: '100%', height: '100%' }} />;
}
```

### Vue 3 `<script setup>` 宿主接入（npm `@atengk/job-embed`）

```vue
<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { mount, type EmbedBridgeHandle } from '@atengk/job-embed';

const props = defineProps<{ theme: 'light' | 'dark'; routePath: string }>();
const containerRef = ref<HTMLElement | null>(null);
let bridge: EmbedBridgeHandle | null = null;

onMounted(() => {
  if (!containerRef.value) return;
  bridge = mount({
    container: containerRef.value,
    consoleUrl: 'https://jobs.example.com/ateng-job/',
    theme: props.theme,
    sidebar: 'hidden',
    initialPath: props.routePath,
    getAccessToken: async () => ({
      accessToken: 'YOUR_ACCESS_TOKEN',
      expiresAt: Date.now() + 120_000,
    }),
  });
});

watch(() => props.theme, (next) => bridge?.setTheme({ theme: next }));
watch(() => props.routePath, (next) => bridge?.navigate(next));
onBeforeUnmount(() => bridge?.destroy());
</script>

<template>
  <div ref="containerRef" class="h-full w-full" />
</template>
```

### Sa-Token 与企业多租户网关自定义请求头范例

> **场景痛点**：企业微服务网关使用 Sa-Token 自定义头（如 `satoken-admin` 裸令牌）且对 `X-Tenant-Id` 执行严格数字 ID 校验，控制台默认 `Authorization: Bearer` 与 `X-Tenant-Id: global` 会被网关前置拦截。

```ts
import { mount } from '@atengk/job-embed';

const bridge = mount({
  container: document.getElementById('job-console')!,
  consoleUrl: '/bff/ateng-job/',
  authHeaderName: 'satoken-admin',
  authHeaderPrefix: '',
  tenantHeaderName: 'X-Ateng-Job-Tenant',
  tenantId: '10086',
  sidebar: 'hidden',
  getAccessToken: async () => 'YOUR_SA_TOKEN',
});
```

- 预期形态：`/bootstrap`、全部业务 REST 与原生 `fetch` SSE 日志流均精确发送 `satoken-admin: YOUR_SA_TOKEN` 与 `X-Ateng-Job-Tenant: 10086`，不再发出 `Authorization` 与 `X-Tenant-Id`；
- 嵌入式应用直挂网关（无 BFF 改写层）时，后端同步配置 `ateng.job.console.tenant-header: X-Ateng-Job-Tenant`（服务端自动注入 `<meta name="ateng-job-tenant-header">`，独立访问态同样生效）。

### 原生 HTML / 同源 Cookie 模式（零安装 IIFE）

```html
<div id="job-console" style="height: 100vh;"></div>
<script src="/ateng-job/embed-sdk.js"></script>
<script>
  // 同源宿主可直接复用既有 HttpOnly Session Cookie，免去 Token 续期回调
  const bridge = window.AtengJobEmbed.mount({
    container: document.getElementById('job-console'),
    consoleUrl: '/ateng-job/',
    authMode: 'cookie',
    theme: 'light',
    sidebar: 'hidden',
  });
</script>
```

## 6. URL 直传参数与 9 消息协议契约

挂载时 SDK 会自动在 `iframe.src` 上附加首屏防闪烁参数：`?embed=1&auth=cookie&theme=dark&primaryColor=%230369a1&density=compact&sidebar=hidden&parentOrigin=https%3A%2F%2Fportal.example.com#/definitions`。

全部 9 条 `postMessage` 封套统一格式为 `{ namespace: 'ateng-job', version: 1, type, payload }`（保持 `version: 1` 向下兼容），双端起源校验优先特性检测浏览器 `Origin.from(event)` 并回退 `new URL(event.origin)` 精确比对 `(scheme, host, port)`，严拒通配符 `*`、不透明 `"null"` 起源与前缀欺骗：

| 方向 | 消息 `type` | 核心载荷字段 |
| :--- | :--- | :--- |
| 控制台 → 宿主 | `READY` | `{ version, currentPath, authMode }` |
| 控制台 → 宿主 | `CAPABILITIES` | `{ logSearch: boolean, celExpression: boolean }`（`/bootstrap` 完成后按值变化去重推送） |
| 控制台 → 宿主 | `AUTH_REFRESH_REQUEST` | `{ reason: 'expiring' \| 'unauthorized' \| 'manual', requestId? }` |
| 控制台 → 宿主 | `ROUTE_CHANGE` | `{ path, search? }` |
| 宿主 → 控制台 | `INIT` | `{ accessToken?, expiresAt?, authHeaderName?, authHeaderPrefix?, tenantHeaderName?, tenantId?, theme?, primaryColor?, density?, sidebar?, initialPath? }` |
| 宿主 → 控制台 | `AUTH_TOKEN` | `{ accessToken, expiresAt?, tenantId?, requestId? }` |
| 宿主 → 控制台 | `THEME_CHANGE` | `{ theme?, primaryColor?, density?, sidebar? }` |
| 宿主 → 控制台 | `TENANT_CHANGE` | `{ tenantId }` |
| 宿主 → 控制台 | `NAVIGATE` | `{ path }` |

## 7. 企业模拟宿主门户实景体验

运行仓库内置的 [`samples/sample-host-integration`](https://github.com/atengk/ateng-job/tree/main/samples/sample-host-integration)（默认端口 `8081`）并访问 `http://localhost:8081/host/index.html`，即可完整体验：
- 模拟企业门户统一左侧导航（控制台默认 `sidebar: 'hidden'`，消除双侧栏冗余）与沉浸全屏切换；
- 顶部一键切换 `platform-admin` / `orders-operator` / `billing-viewer` 三类账号（原子下发令牌与租户切换权限裁剪）；
- 外观同步弹出层实时调节亮暗主题、品牌主色、布局密度与侧栏三态；
- 非阻塞集成联调面板演练 Token 吊销、401 静默续期与实时 `postMessage` 协议日志。

<DocShot
  src="/images/screenshots/host-iframe-embed.png"
  alt="sample-host-integration 企业门户免登 iframe 实景"
  caption="图 1：企业模拟门户免登嵌入实景——宿主统一左侧导航接管路由（控制台 sidebar=hidden）、账号权限矩阵与外观同步弹出层实时联动"
/>
