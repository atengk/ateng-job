# 宿主权限映射、多租户与免登 `iframe` 嵌入

> **场景痛点**：将调度台嵌入企业已有管理后台时，既不想另建一套用户/RBAC 表造成双重维护，也不能用第三方 Cookie 或将 Token 存入 `localStorage` 留下泄露风险，还需要防止跨源 `postMessage` 伪造、Safari 暗黑闪白及刷新丢失子路由。

## 1. 零表 6 项固定语义权限原子

`ateng-job` 坚守零自建账号/权限表原则，后端控制面统一强制校验以下 6 项权限原子（并通过 `/bootstrap` 下发至前端驱动按钮显隐）：

| 权限原子 | 授权范围 |
| :--- | :--- |
| `ateng-job:read` | 查看任务定义、执行历史、处理器、节点与运行大盘 |
| `ateng-job:log:read` | 查询执行结构化日志与订阅 SSE 实时日志流 |
| `ateng-job:definition:write` | 新建、乐观锁编辑、启停与删除 `JobDefinition` |
| `ateng-job:execution:trigger` | 手动触发与人工重跑派生新 `JobExecution` |
| `ateng-job:execution:cancel` | 取消 `PENDING` / `RUNNING` 活跃执行实例 |
| `ateng-job:tenant:admin` | 跨租户切换与管理平台级 `global` 定义域 |

叠加 `JobPrincipal.allowedWorkerGroups` 即可实现**零额外表结构的多部门/业务线数据域隔离**（越权访问返回 `403 WORKER_GROUP_FORBIDDEN`）。

## 2. Spring Security 零代码软桥接

```yaml
ateng:
  job:
    console:
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com" # 精确 (scheme, host, port) 白名单，严禁 * 或 null
      auth:
        spring-security:
          enabled: true
          worker-group-authority-prefix: "ateng-job:group:"
          authority-mappings:
            ROLE_JOB_ADMIN:
              - "*"
            ROLE_JOB_OPS:
              - ateng-job:read
              - ateng-job:log:read
              - ateng-job:execution:trigger
              - ateng-job:execution:cancel
            ROLE_JOB_VIEWER:
              - ateng-job:read
```

::: warning 重要避坑：禁用 Spring Security 默认 X-Frame-Options
Spring Security 默认输出 `X-Frame-Options: DENY`，会拦截一切合法 `iframe` 嵌入。请在宿主 `SecurityFilterChain` 中显式禁用，交由 `AtengJobConsoleSecurityFilter` 输出的 `Content-Security-Policy: frame-ancestors` 精确白名单统一管控：

```java
http.headers(headers -> headers.frameOptions(frame -> frame.disable()));
```
:::

## 3. Sa-Token / 自定义 RBAC SPI 委派

非 Spring Security 宿主只需注册一个 `AtengJobAuthProvider` 与可选的 `TenantScopeResolver` Bean，即可完整委派鉴权与租户域解析（完整双模式可运行代码见 [samples/sample-host-integration](https://github.com/atengk/ateng-job/tree/main/samples/sample-host-integration)）：

```java
@Bean
AtengJobAuthProvider saTokenAuthProvider(HostUserService users) {
    return request -> {
        String userId = StpUtil.getLoginIdAsString();
        return Optional.of(new JobPrincipal(
            userId,
            users.findDisplayName(userId),
            users.resolveJobPermissions(userId),      // Set<JobPermission>
            users.resolveAllowedWorkerGroups(userId)  // 可选数据域，空集合表示不限
        ));
    };
}
```

## 4. 免登 `iframe` 桥接 SDK 与 8 消息安全握手

`embed-sdk.js` 随单 Jar 产物自动导出至 `${contextPath}/ateng-job/embed-sdk.js`（核心逻辑 `<150` 行 TS、零第三方依赖）。无论宿主采用 Vue、React、Angular 还是传统服务端渲染，均可零依赖冲突嵌入：

```html
<div id="job-console" style="height: 100vh;"></div>
<script src="https://jobs.example.com/ateng-job/embed-sdk.js"></script>
<script>
  const bridge = window.AtengJobEmbed.mount({
    container: document.getElementById('job-console'),
    consoleUrl: 'https://jobs.example.com/ateng-job/',
    theme: 'light',
    primaryColor: '#0369a1',
    density: 'compact',
    tenantId: 'tenant-alpha',
    getAccessToken: async (reason) => ({
      accessToken: reason === 'refresh' ? 'YOUR_REFRESHED_TOKEN' : 'YOUR_ACCESS_TOKEN',
      expiresAt: Date.now() + 120_000,
    }),
  });
</script>
```

### 8 消息安全握手与内存态静默续期时序

```mermaid
sequenceDiagram
    participant Host as 宿主门户 (embed-sdk.js)
    participant Frame as ateng-job 控制台 (?embed=1)
    participant API as 控制面 REST / SSE

    Note over Frame: 挂起全部业务请求，防首屏 401 风暴（超时 5s 提示诊断信息）
    Frame->>Host: 1. READY（namespace=ateng-job, version=1）
    Host->>Frame: 2. INIT（accessToken、expiresAt、theme、primaryColor、tenantId、initialPath）
    Note over Frame: 仅驻留内存闭包（绝不写入 localStorage / sessionStorage / Cookie）
    Frame->>API: 3. 携 Authorization Bearer + X-Tenant-Id 发起请求
    API-->>Frame: 4. 返回 200 渲染视图（后续切换路由回传 ROUTE_CHANGE）
    Frame->>Host: 5. ROUTE_CHANGE（宿主同步地址栏 ?jobPath=）
    Note over Frame: 令牌临期或收到 401 时触发单飞续期
    Frame->>Host: 6. AUTH_REFRESH_REQUEST
    Host->>Frame: 7. AUTH_TOKEN（注入新内存态令牌，自动原样重放 REST/SSE）
    Host->>Frame: 8. THEME_CHANGE / TENANT_CHANGE / NAVIGATE（动态联动）
```

> 起源校验优先特性检测 `Origin.from(event)` 并回退 `new URL(event.origin)` 精确比对 `(scheme, host, port)`，严拒不透明 `"null"` 起源与通配符 `*`。同源宿主也可通过 `?embed=1&auth=cookie` 复用既有 Cookie。

## 5. 模拟宿主门户实景效果

运行 `sample-host-integration` 示例（默认端口 `8081`）并打开 `http://localhost:8081/host/index.html` 即可切换 `platform-admin` / `orders-operator` / `billing-viewer`、多租户域与暗黑/主色主题：

<DocShot
  src="/images/screenshots/host-iframe-embed.png"
  alt="sample-host-integration 免登 iframe 宿主门户"
  caption="图 1：免登 iframe 嵌入门户实景——顶部宿主控制栏动态切换账号、主题、主色、密度、租户与 Token 吊销续期，下方嵌入式控制台按权限实时裁剪"
/>
