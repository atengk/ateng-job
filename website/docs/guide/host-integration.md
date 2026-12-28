# 宿主权限、独立鉴权与免登 `iframe`

> **场景痛点**：将调度台嵌入企业已有管理后台时，既不想另建一套用户/RBAC 表造成双重维护，也不能用第三方 Cookie 或将 Token 存入 `localStorage` 留下泄露风险；而单独部署 `ateng-job-server` 时，团队同样关心无自建账号表下的登录认证、细粒度权限管控与企业 SSO 网关对接方式。

## 1. 独立部署 vs 嵌入式：认证与权限接入全景图

AtengJob 全形态坚守**零自建账号表与零自建 RBAC 表**原则，所有认证来源最终都在后端 `AdminContextResolver` 统一收敛为标准 `JobPrincipal`（6 项权限原子 + 可选 `allowedWorkerGroups` 数据域）与 `TenantScope`：

```mermaid
flowchart LR
    subgraph Standalone["独立部署 ateng-job-server"]
        S1["浏览器 / API 调用方"] --> S2{"ATENG_JOB_SERVER_AUTH_MODE"}
        S2 -->|"STATIC_TOKEN"| S3["Bearer 令牌恒定时间比对<br/>(控制台 401 内存令牌解锁)"]
        S2 -->|"TRUSTED_HEADER"| S4["Nginx / OAuth2 Proxy / Envoy<br/>X-Forwarded-* + 共享密钥校验"]
        S2 -->|"NONE (仅本地评估)"| S5["开放评估模式<br/>(启动安全告警横幅)"]
    end

    subgraph Embedded["嵌入式 Spring Boot 宿主"]
        E1["宿主管理后台 / 浏览器"] -->|"单 Jar SPA 或 embed-sdk.js<br/>(?embed=1 内存态 postMessage)"| E2{"宿主鉴权接入方式"}
        E2 -->|"零代码软桥接"| E3["Spring Security<br/>authority-mappings +<br/>ateng-job:group: 前缀"]
        E2 -->|"自定义 SPI"| E4["AtengJobAuthProvider +<br/>TenantScopeResolver<br/>(Sa-Token / Shiro / 自研 JWT)"]
    end

    S3 --> Core["AdminContextResolver<br/>6 项固定语义权限原子 +<br/>allowedWorkerGroups + TenantScope"]
    S4 --> Core
    S5 --> Core
    E3 --> Core
    E4 --> Core
    Core --> API["控制面 REST / SSE (24 端点)<br/>越权返回 RFC 9457 401 / 403"]
```

### 两种部署形态的认证与权限对照

| 关注点 | 独立部署（`ateng-job-server`） | 嵌入式接入业务系统（`ateng-job-spring-boot-starter`） |
| :--- | :--- | :--- |
| **认证由谁完成** | `STATIC_TOKEN`（令牌比对）或前置 SSO 网关（`TRUSTED_HEADER`） | 直接复用宿主业务既有登录态（JWT / Session / Cookie / Sa-Token / Spring Security） |
| **细粒度接口权限怎么接** | `TRUSTED_HEADER` 由网关下发 `X-Forwarded-Permissions` 与 `X-Forwarded-Worker-Groups` | Spring Security 零代码 `authority-mappings` 配置，或实现 `AtengJobAuthProvider` 返回 `JobPrincipal` |
| **浏览器控制台怎么登录** | `STATIC_TOKEN` 自动弹出 401 **独立控制台令牌解锁页**（默认仅存内存闭包，可选 `sessionStorage`）；`TRUSTED_HEADER` 由前置 SSO 网关拦截登录 | 直接复用宿主登录页；跨源门户嵌入使用 `embed-sdk.js` 通过 `postMessage` 在内存中静默注入与续期 Token |
| **是否需要新建账号/角色表** | **否**（零账号表） | **否**（零账号表，100% 委派宿主 RBAC） |

> 独立部署的 `Nginx + OAuth2 Proxy` 完整生产配置、共享密钥防绕过规则与 `curl` 验证命令，详见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)。

## 2. 零表 6 项固定语义权限原子

后端控制面统一强制校验以下 6 项权限原子（并通过 `GET /ateng-job/api/v1/bootstrap` 下发至前端驱动按钮显隐）：

| 权限原子 | 授权范围 |
| :--- | :--- |
| `ateng-job:read` | 查看任务定义、执行历史、处理器、节点与运行大盘 |
| `ateng-job:log:read` | 查询执行结构化日志与订阅 SSE 实时日志流 |
| `ateng-job:definition:write` | 新建、乐观锁编辑、启停、批量启停与删除 `JobDefinition` |
| `ateng-job:execution:trigger` | 手动触发与人工重跑派生新 `JobExecution` |
| `ateng-job:execution:cancel` | 取消 `PENDING` / `RUNNING` 活跃执行实例（含按 `bizKey` 取消） |
| `ateng-job:tenant:admin` | 跨租户切换与管理平台级 `global` 定义域 |

叠加 `JobPrincipal.allowedWorkerGroups` 即可实现**零额外表结构的多部门/业务线数据域隔离**（越权访问返回 `403 WORKER_GROUP_FORBIDDEN`）。

## 3. 嵌入式接入方式 A：Spring Security 零代码软桥接

无需编写任何认证适配器代码，只需在业务应用的 `application.yml` 中将现有角色/权限码映射为上述 6 项权限原子：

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

## 4. 嵌入式接入方式 B：Sa-Token / 自定义 RBAC SPI 委派

非 Spring Security 宿主（Sa-Token、Apache Shiro 或自研拦截器/JWT 体系）只需注册一个 `AtengJobAuthProvider` 与可选的 `TenantScopeResolver` Bean，即可将控制面所有接口的鉴权与租户域解析 100% 委派给业务系统（完整双模式可运行代码见 [samples/sample-host-integration](https://github.com/atengk/ateng-job/tree/main/samples/sample-host-integration)）：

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

## 5. 独立部署前置网关速览（Nginx / OAuth2 Proxy）

独立运行 `ateng-job-server` 并接入公司 SSO 时，开启 `ATENG_JOB_SERVER_AUTH_MODE=TRUSTED_HEADER` 并在前置 Nginx / OAuth2 Proxy 覆写以下请求头（同时开启共享密钥防绕过与 `proxy_buffering off` 护航 SSE）：

```nginx
proxy_set_header X-Forwarded-User $auth_user;
proxy_set_header X-Forwarded-User-Name $auth_email;
proxy_set_header X-Forwarded-Permissions "ateng-job:read,ateng-job:log:read,ateng-job:execution:trigger";
proxy_set_header X-Forwarded-Worker-Groups "orders,billing";
proxy_set_header X-Forwarded-Tenant "default";
proxy_set_header X-Ateng-Job-Proxy-Secret "YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS";
proxy_buffering off;
proxy_read_timeout 3600s;
```

完整配置范例与校验命令请参见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)。

## 6. 免登 `iframe` 桥接 SDK 与 8 消息安全握手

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
    participant Frame as AtengJob 控制台 (?embed=1)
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

## 7. 模拟宿主门户实景效果

运行 `sample-host-integration` 示例（默认端口 `8081`）并打开 `http://localhost:8081/host/index.html` 即可切换 `platform-admin` / `orders-operator` / `billing-viewer`、多租户域与暗黑/主色主题：

<DocShot
  src="/images/screenshots/host-iframe-embed.png"
  alt="sample-host-integration 免登 iframe 宿主门户"
  caption="图 1：免登 iframe 嵌入门户实景——顶部宿主控制栏动态切换账号、主题、主色、密度、租户与 Token 吊销续期，下方嵌入式控制台按权限实时裁剪"
/>
