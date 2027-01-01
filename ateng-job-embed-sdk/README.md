# `@atengk/job-embed`

AtengJob 可视化任务调度控制台免登 `iframe` 桥接 SDK：零运行时依赖、严格 `(scheme, host, port)` 起源校验、内存态令牌静默续期、亮暗/主色/密度/侧栏三态实时联动与宿主地址栏深链同步。

> 本包与 `ateng-job-ui` 单 Jar 内置导出的 `/ateng-job/embed-sdk.js` 共用同一份 TypeScript 源码真源；现代前端工程（Vite / React / Vue / Angular）可直接通过 npm 安装获得完整 TypeScript 类型提示，传统页面亦可零安装直接引入 `/ateng-job/embed-sdk.js`。

## 安装

```bash
pnpm add @atengk/job-embed
# 或 npm install @atengk/job-embed
```

## 快速上手（ESM / TypeScript）

```ts
import { mount } from '@atengk/job-embed';

const bridge = mount({
  container: document.getElementById('job-console')!,
  consoleUrl: 'https://jobs.example.com/ateng-job/',
  theme: 'light',
  primaryColor: '#0369a1',
  density: 'compact',
  sidebar: 'hidden', // expanded | collapsed | hidden（由宿主导航接管时推荐 hidden）
  tenantId: 'tenant-alpha',
  initialPath: '/overview',
  getAccessToken: async (reason) => ({
    accessToken: reason === 'refresh' ? 'YOUR_REFRESHED_TOKEN' : 'YOUR_ACCESS_TOKEN',
    expiresAt: Date.now() + 120_000,
  }),
  onReady: () => console.log('AtengJob 控制台已完成安全握手'),
  onCapabilities: (caps) => console.log('运行时扩展能力位:', caps), // 如动态显隐「日志检索」菜单
  onRouteChange: (path, search) => console.log('子路由变更:', path, search),
});

// 读取最新能力位快照或动态联动外观、侧栏三态、租户与导航
console.log(bridge.getCapabilities());
bridge.setTheme({ theme: 'dark', primaryColor: '#10b981', density: 'default' });
bridge.setSidebar('collapsed');
bridge.setToken('YOUR_NEW_TOKEN', Date.now() + 120_000, 'tenant-beta'); // 令牌与租户原子切换
bridge.navigate('/executions');

// 组件卸载时释放监听
bridge.destroy();
```

## 适配 Sa-Token 与企业多租户网关（自定义请求头）

当宿主网关采用非 Bearer 认证头（如 Sa-Token 的 `satoken-admin`）或对默认 `X-Tenant-Id` 实施严格数字校验导致与 `"default"` / `"global"` 冲突时，可按需覆盖请求头名与前缀：

```ts
const bridge = mount({
  container: document.getElementById('job-console')!,
  consoleUrl: '/bff/ateng-job/',
  authHeaderName: 'satoken-admin',
  authHeaderPrefix: '', // 传空字符串直接发送裸令牌值（无前导空格）
  tenantHeaderName: 'X-Ateng-Job-Tenant',
  tenantId: '10086',
  getAccessToken: async () => 'YOUR_SA_TOKEN',
});
```

> 嵌入式直挂网关（无 BFF 改写层）时，可在后端同步配置 `ateng.job.console.tenant-header: X-Ateng-Job-Tenant`（独立服务端对应 `ATENG_JOB_CONSOLE_TENANT_HEADER`）。

## 浏览器脚本零安装用法（IIFE）

```html
<div id="job-console" style="height: 100vh;"></div>
<script src="https://jobs.example.com/ateng-job/embed-sdk.js"></script>
<script>
  const bridge = window.AtengJobEmbed.mount({
    container: document.getElementById('job-console'),
    consoleUrl: 'https://jobs.example.com/ateng-job/',
    sidebar: 'hidden',
    getAccessToken: async () => 'YOUR_ACCESS_TOKEN',
  });
</script>
```

## 安全契约

- 仅允许精确 HTTP(S) 起源，严禁通配符 `*`、不透明 `"null"` 起源或非 HTTP(S) 协议；
- 控制台端须在后端通过 `ateng.job.console.frame-ancestors` 配置精确的宿主起源白名单；
- 令牌仅驻留页面内存闭包，绝不写入 `localStorage`、`sessionStorage` 或 Cookie。

完整文档与后端接入指南见：[AtengJob 官方文档站](https://atengk.github.io/ateng-job/guide/embed-sdk.html)。

## License

[Apache-2.0](./LICENSE)
